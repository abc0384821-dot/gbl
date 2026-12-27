package com.mclauncher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 版本隔离：每个实例一个 0 字节标记文件 {@code versions/<id>/.gbl-isolated}（1.8.1 引入，1.8.2 起对已有实例立即生效）。
 *
 * <p>为什么用目录内标记文件而不是配置里的 id 列表：标记跟着实例目录走——{@link GameScanner} 的
 * 改名会跟着改名、整目录复制会一起复制（副本继承隔离）、删目录即自动消失，不需要跟任何列表同步，
 * 也不用升配置 schema。每个实例多一个 0 字节文件无副作用（扫描只列目录、认 jar 只认 {@code .jar}）。
 *
 * <p><b>1.8.2 存量实例立即生效</b>：{@link #reconcileAll(SettingsStore.InstanceIsolation)} 按策略对
 * 已扫描到的实例补打标记（ALL 全标；MODDED 只标可装模组的；NONE 跳过——已隔离的保持不变，不删标记）。
 * 未隔离 → 隔离前先把全局 {@code .minecraft} 下的运行数据白名单（存档 / 模组 / 配置 / 选项等）
 * <b>复制</b>一份进实例目录（不是移动，源数据一字不动；目标已有同名项绝不覆盖、不合并）；
 * 核心项全部复制成功才写封口标记 {@link #ADOPTED}，再写 {@link #MARKER}；任一项失败则什么都不标、
 * 实例仍走全局，下次重算自动重试。
 *
 * <p>封口标记 {@link #ADOPTED}（每个实例只迁移一次）：已有隔离标记的实例只补封口、不复制；
 * 新装实例由 {@link #applyPolicyForNewInstance(String)} 直接写封口，不继承全局旧数据；
 * 即使之后隔离标记被手动删掉，再次开启也只补标记、不重复复制。白名单之外的共享资源 /
 * 启动器缓存 / 账号文件一律不复制。
 *
 * <p><b>线程约束</b>：{@link #active()} 是给无参旧签名（{@code ModStore} / {@code ContentStore}）桥接的
 * 全局状态，只允许 FX 线程（ShellView）写；后台任务一律显式传 id（{@link #gameDir(String)} 等带参重载）。
 * {@link #reconcileAll(SettingsStore.InstanceIsolation)} 可在任意线程调用（内部串行化、绝不抛、幂等）；
 * 数据量大的复制请放在后台线程。
 */
public final class InstanceIsolation {

    /** 隔离标记文件名（实现在实例目录里，0 字节）。 */
    public static final String MARKER = ".gbl-isolated";

    /** 1.8.2 迁移封口标记文件名（实例目录内，0 字节）：表示该实例已处理过旧全局数据，不再重复复制。 */
    public static final String ADOPTED = ".gbl-adopted";

    /** 核心目录白名单（1.8.2 迁移）：任一项复制失败 → 本次迁移失败、不写任何标记，下次重试。 */
    private static final String[] CORE_DIRS = {"saves", "mods", "config", "resourcepacks", "shaderpacks"};

    /** 宽松目录白名单：失败只记日志，不阻断封口。 */
    private static final String[] OPTIONAL_DIRS = {
            "logs", "crash-reports", "screenshots", "schematics", "server-resource-packs"};

    /** 核心文件白名单（1.8.2 迁移）：任一项复制失败 → 本次迁移失败、不写任何标记。 */
    private static final String[] CORE_FILES = {
            "options.txt", "optionsof.txt", "optionsshaders.txt", "servers.dat"};

    /** 宽松文件白名单：失败只记日志，不阻断封口。 */
    private static final String[] OPTIONAL_FILES = {
            "servers.dat_old", "realms_persistence.json", "usercache.json", "usernamecache.json",
            "command_history.txt"};

    /** 并发重算串行化：避免启动重算与设置页点击重算同时给同一实例复制 / 写标记。 */
    private static final Object RECONCILE_LOCK = new Object();

    /** 一次 {@link #reconcileAll(SettingsStore.InstanceIsolation)} 的结果摘要（不抛，供界面提示与自测断言）。 */
    public record ReconcileResult(int scanned, int marked, int alreadyIsolated, int adopted, int failed,
                                  List<String> markedIds, List<String> adoptedIds, List<String> failedIds) {
    }

    /** 「界面上正在看 / 操作的实例」；null 表示没设过，回落到设置里的 currentGame。 */
    private static volatile String activeId;

    private InstanceIsolation() {
    }

    /** 该实例是否隔离；任何异常 / 非法 id → false（当未隔离，绝不阻断启动）。 */
    public static boolean isIsolated(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        try {
            return Files.isRegularFile(GameScanner.gameDirFor(id).resolve(MARKER));
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * 实例的运行根目录（cwd / {@code game_directory} / 存档与配置的落点）：
     * 隔离 → {@code versions/<id>}；否则 → {@link Platform#minecraftDir()}（全局，同 1.8）。
     *
     * <p>不抛异常：id 非法 / 版本目录读不到一律回落到全局目录。
     */
    public static Path gameDir(String id) {
        if (id == null || id.isBlank() || !isIsolated(id)) {
            return Platform.minecraftDir();
        }
        try {
            return GameScanner.gameDirFor(id);
        } catch (IOException | RuntimeException ex) {
            return Platform.minecraftDir();
        }
    }

    /**
     * 标记文件路径（不保证存在）。
     *
     * <p>id 非法 / 版本目录不可用时回落到 {@code .minecraft/versions/<id>/.gbl-isolated}——
     * 只用于显示与诊断；真正写标记走 {@link #mark(String)}，那条路对非法 id 直接放弃。
     */
    public static Path marker(String id) {
        try {
            return GameScanner.gameDirFor(id).resolve(MARKER);
        } catch (IOException | RuntimeException ex) {
            // 只用于显示 / 诊断：把 id 压成单段名，别让 "../x" 这类字符串把路径带出 versions 目录
            return Platform.minecraftDir().resolve("versions")
                    .resolve(safeSegment(id)).resolve(MARKER);
        }
    }

    /** 把任意字符串压成一个安全的单段目录名（不抛、不含路径分隔符与 ".."）。 */
    private static String safeSegment(String id) {
        if (id == null || id.isBlank()) {
            return "unknown";
        }
        String s = id.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
        while (s.contains("..")) {
            s = s.replace("..", "__");
        }
        return s.isEmpty() || ".".equals(s) ? "unknown" : s;
    }

    /** 写标记（幂等，0 字节文件）。失败只打日志，绝不抛。 */
    public static void mark(String id) {
        Path file;
        try {
            file = GameScanner.gameDirFor(id).resolve(MARKER);
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 写隔离标记失败（id 非法或版本目录不可用）: " + id + " -> " + ex);
            return;
        }
        try {
            Files.write(file, new byte[0]);
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 写隔离标记失败: " + id + " -> " + ex);
        }
    }

    /** 该实例是否已写过迁移封口标记 {@link #ADOPTED}；只读，非法 id / 异常 → false。 */
    public static boolean isAdopted(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        try {
            return Files.isRegularFile(GameScanner.gameDirFor(id).resolve(ADOPTED));
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /** 写封口标记（幂等，0 字节文件）。失败只打日志，绝不抛。 */
    public static void markAdopted(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        Path file;
        try {
            file = GameScanner.gameDirFor(id).resolve(ADOPTED);
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 写封口标记失败（id 非法或版本目录不可用）: " + id + " -> " + ex);
            return;
        }
        try {
            Files.write(file, new byte[0]);
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 写封口标记失败: " + id + " -> " + ex);
        }
    }

    /** 按当前设置里的策略重算全部已扫描实例的隔离状态（见 {@link #reconcileAll(SettingsStore.InstanceIsolation)}）。 */
    public static ReconcileResult reconcileAll() {
        return reconcileAll(SettingsStore.get().instanceIsolation());
    }

    /**
     * 按给定策略重算全部已扫描实例的隔离状态（1.8.2）：同步、幂等、绝不抛，任意线程可调（后台优先）。
     *
     * <p>规则（只加标记、不删标记）：
     * <ul>
     *   <li>已隔离：保持；缺 {@link #ADOPTED} 时只补封口，<b>不复制</b>数据。</li>
     *   <li>未隔离且策略为 {@code NONE}：跳过。</li>
     *   <li>未隔离且策略为 {@code MODDED}、实例不可装模组：跳过。</li>
     *   <li>其余：未封口则先 {@link #adoptLegacyData(String)} 复制旧全局数据，成功才写封口；
     *       失败计入 {@code failedIds}、不写任何标记并继续下一实例；随后写隔离标记。</li>
     * </ul>
     *
     * <p>单实例异常只计入失败清单并继续；{@code policy == null} 按当前设置里的策略处理。
     *
     * @return 本次扫描 / 标记 / 已隔离 / 封口 / 失败的计数与 id 清单（清单不可变）
     */
    public static ReconcileResult reconcileAll(SettingsStore.InstanceIsolation policy) {
        SettingsStore.InstanceIsolation use = policy == null
                ? SettingsStore.get().instanceIsolation() : policy;
        synchronized (RECONCILE_LOCK) {
            int scanned = 0;
            int marked = 0;
            int alreadyIsolated = 0;
            int adopted = 0;
            int failed = 0;
            List<String> markedIds = new ArrayList<>();
            List<String> adoptedIds = new ArrayList<>();
            List<String> failedIds = new ArrayList<>();
            List<GameEntry> games;
            try {
                games = GameScanner.scan();
            } catch (Throwable ex) {
                System.err.println("[isolation] 重算实例隔离：扫描实例列表失败，本次跳过: " + ex);
                return new ReconcileResult(0, 0, 0, 0, 0, List.of(), List.of(), List.of());
            }
            for (GameEntry game : games) {
                String id = game == null ? null : game.id();
                if (id == null || id.isBlank()) {
                    continue;
                }
                scanned++;
                try {
                    if (isIsolated(id)) {
                        alreadyIsolated++;
                        if (!isAdopted(id)) {
                            markAdopted(id);
                            adopted++;
                            adoptedIds.add(id);
                        }
                        continue;
                    }
                    if (use == SettingsStore.InstanceIsolation.NONE) {
                        continue;
                    }
                    if (use == SettingsStore.InstanceIsolation.MODDED && !moddable(id)) {
                        continue;
                    }
                    if (!isAdopted(id)) {
                        boolean copied;
                        try {
                            copied = adoptLegacyData(id);
                        } catch (Throwable ex) {
                            System.err.println("[isolation] 旧数据迁移异常: " + id + " -> " + ex);
                            copied = false;
                        }
                        if (!copied) {
                            // 核心数据没迁成功：不写任何标记，实例仍走全局目录，下次重算重试
                            failed++;
                            failedIds.add(id);
                            continue;
                        }
                        markAdopted(id);
                        adopted++;
                        adoptedIds.add(id);
                    }
                    mark(id);
                    marked++;
                    markedIds.add(id);
                } catch (Throwable ex) {
                    System.err.println("[isolation] 重算实例隔离失败: " + id + " -> " + ex);
                    failed++;
                    failedIds.add(id);
                }
            }
            return new ReconcileResult(scanned, marked, alreadyIsolated, adopted, failed,
                    List.copyOf(markedIds), List.copyOf(adoptedIds), List.copyOf(failedIds));
        }
    }

    /**
     * 把全局 {@code .minecraft} 根下的运行数据白名单复制进实例目录（只复制、不移动、不覆盖；1.8.2）。
     *
     * <p>核心项（存档 / 模组 / 配置 / 资源包 / 光影 + options*.txt / servers.dat）任一失败 → 返回 false；
     * 宽松项（日志 / 崩溃报告 / 截图 / 蓝图 / 服务器缓存等）失败只记日志，不影响返回值。
     * 源数据一字不动；目标目录里已有同名项整项跳过；每个条目先复制到同目录临时名再原子改名。
     * 绝不抛异常。
     *
     * @return 核心项全部成功（或源目录与目标目录相同）→ true；否则 false（已成功的条目保留供重试跳过）
     */
    private static boolean adoptLegacyData(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        Path src;
        Path dst;
        try {
            src = Platform.minecraftDir().toAbsolutePath().normalize();
            dst = GameScanner.gameDirFor(id).toAbsolutePath().normalize();
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 旧数据迁移：解析源 / 目标目录失败: " + id + " -> " + ex);
            return false;
        }
        if (src.equals(dst)) {
            return true;
        }
        try {
            Files.createDirectories(dst);
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 旧数据迁移：建实例目录失败: " + id + " -> " + ex);
            return false;
        }
        boolean ok = true;
        for (String name : CORE_DIRS) {
            boolean one;
            try {
                one = copyWhitelistDir(src, dst, name);
            } catch (Throwable ex) {
                System.err.println("[isolation] 旧数据迁移：核心目录 " + name + " 复制异常: " + id + " -> " + ex);
                one = false;
            }
            if (!one) {
                System.err.println("[isolation] 旧数据迁移：核心目录 " + name + " 复制失败: " + id);
                ok = false;
            }
        }
        for (String name : CORE_FILES) {
            boolean one;
            try {
                if ("options.txt".equals(name)) {
                    one = copyOptionsTxt(src.resolve(name), dst.resolve(name));
                } else {
                    one = copyFileIfAbsent(src.resolve(name), dst.resolve(name));
                }
            } catch (Throwable ex) {
                System.err.println("[isolation] 旧数据迁移：核心文件 " + name + " 复制异常: " + id + " -> " + ex);
                one = false;
            }
            if (!one) {
                System.err.println("[isolation] 旧数据迁移：核心文件 " + name + " 复制失败: " + id);
                ok = false;
            }
        }
        for (String name : OPTIONAL_DIRS) {
            try {
                if (!copyWhitelistDir(src, dst, name)) {
                    System.err.println("[isolation] 旧数据迁移：宽松目录 " + name + " 未完整复制（忽略）: " + id);
                }
            } catch (Throwable ex) {
                System.err.println("[isolation] 旧数据迁移：宽松目录 " + name + " 复制异常（忽略）: " + id + " -> " + ex);
            }
        }
        for (String name : OPTIONAL_FILES) {
            try {
                if (!copyFileIfAbsent(src.resolve(name), dst.resolve(name))) {
                    System.err.println("[isolation] 旧数据迁移：宽松文件 " + name + " 未复制（忽略）: " + id);
                }
            } catch (Throwable ex) {
                System.err.println("[isolation] 旧数据迁移：宽松文件 " + name + " 复制异常（忽略）: " + id + " -> " + ex);
            }
        }
        return ok;
    }

    /**
     * 复制白名单顶层目录：目标目录不存在先建空；逐直接子项处理——目标同名已存在则整项跳过（不覆盖、
     * 不合并），否则递归复制到同目录临时名后原子改名。源不存在 → 无事可做（true）。
     *
     * @return 该目录下所有待复制子项都成功（或无需复制）→ true；有子项失败 / 目标同名不是目录 → false
     */
    private static boolean copyWhitelistDir(Path srcRoot, Path dstRoot, String name) {
        Path src = srcRoot.resolve(name);
        if (!Files.exists(src)) {
            return true;
        }
        if (!Files.isDirectory(src)) {
            System.err.println("[isolation] 旧数据迁移：源 " + name + " 不是目录，跳过");
            return true;
        }
        Path dst = dstRoot.resolve(name);
        try {
            if (Files.exists(dst)) {
                if (!Files.isDirectory(dst)) {
                    System.err.println("[isolation] 旧数据迁移：目标 " + dst + " 已存在但不是目录，按复制失败处理");
                    return false;
                }
            } else {
                Files.createDirectories(dst);
            }
            List<Path> children;
            try (var stream = Files.list(src)) {
                children = stream.toList();
            }
            boolean ok = true;
            for (Path child : children) {
                Path fileName = child.getFileName();
                String childName = fileName == null ? "" : fileName.toString();
                if (isSkippedName(childName)) {
                    continue;
                }
                if (Files.exists(dst.resolve(childName))) {
                    // 目标已有同名子项：整项跳过，绝不覆盖（同名世界 / 模组不合并）
                    continue;
                }
                if (!copyTreeAtomically(child, dst, childName)) {
                    ok = false;
                }
            }
            return ok;
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 旧数据迁移：复制目录 " + name + " 失败: " + ex);
            return false;
        }
    }

    /** 把源条目（文件或整棵目录树）复制到目标目录下的临时名，完成后原子改名到最终名；失败清掉临时项。 */
    private static boolean copyTreeAtomically(Path source, Path targetDir, String finalName) {
        Path tmp = null;
        try {
            tmp = freshTemp(targetDir);
            copyTree(source, tmp);
            Files.move(tmp, targetDir.resolve(finalName));
            return true;
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 旧数据迁移：复制 " + source.getFileName() + " 失败: " + ex);
            cleanupTemp(tmp);
            return false;
        }
    }

    /** 递归复制一棵树；任一层跳过锁文件 / .gbl-* 临时项 / *.part 半成品。 */
    private static void copyTree(Path source, Path target) throws IOException {
        if (Files.isDirectory(source)) {
            Files.createDirectories(target);
            List<Path> children;
            try (var stream = Files.list(source)) {
                children = stream.toList();
            }
            for (Path child : children) {
                Path fileName = child.getFileName();
                String childName = fileName == null ? "" : fileName.toString();
                if (isSkippedName(childName)) {
                    continue;
                }
                copyTree(child, target.resolve(childName));
            }
            return;
        }
        Files.copy(source, target);
    }

    /** 白名单顶层文件：目标不存在才复制（临时名 + 原子改名）；源不存在 / 目标已存在 → 无事可做。 */
    private static boolean copyFileIfAbsent(Path src, Path dst) {
        try {
            if (!Files.isRegularFile(src)) {
                return true;
            }
            if (Files.exists(dst)) {
                return true;
            }
            Path dir = dst.getParent();
            if (dir == null) {
                return false;
            }
            Files.createDirectories(dir);
            Path tmp = freshTemp(dir);
            try {
                Files.copy(src, tmp);
                if (Files.exists(dst)) {
                    cleanupTemp(tmp);
                    return true;
                }
                Files.move(tmp, dst);
            } catch (IOException | RuntimeException ex) {
                cleanupTemp(tmp);
                System.err.println("[isolation] 旧数据迁移：复制文件 " + dst.getFileName() + " 失败: " + ex);
                return false;
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 旧数据迁移：复制文件 " + dst.getFileName() + " 失败: " + ex);
            return false;
        }
    }

    /**
     * {@code options.txt} 特例（1.8.2）：目标不存在 → 直接复制全局那份；目标已有且含以 {@code version:}
     * 开头的行（完整 options）→ 保留目标不覆盖；目标已有但只是 GBL 旧钉盘残留（没有 {@code version:} 行）→
     * 先把目标备份为 {@code options.txt.gbl-pin-bak}（备份已存在则覆盖备份），再把全局 options.txt 复制过去。
     */
    private static boolean copyOptionsTxt(Path src, Path dst) {
        try {
            if (!Files.exists(dst)) {
                return copyFileIfAbsent(src, dst);
            }
            if (!Files.isRegularFile(dst)) {
                System.err.println("[isolation] 旧数据迁移：目标 options.txt 不是普通文件，保留不动");
                return false;
            }
            String content = Files.readString(dst, StandardCharsets.ISO_8859_1);
            if (hasVersionLine(content)) {
                return true;
            }
            Path backup = dst.resolveSibling("options.txt.gbl-pin-bak");
            Files.move(dst, backup, StandardCopyOption.REPLACE_EXISTING);
            if (!Files.isRegularFile(src)) {
                return true;
            }
            Path dir = dst.getParent();
            if (dir == null) {
                return false;
            }
            Path tmp = freshTemp(dir);
            try {
                Files.copy(src, tmp);
                Files.move(tmp, dst);
            } catch (IOException | RuntimeException ex) {
                cleanupTemp(tmp);
                System.err.println("[isolation] 旧数据迁移：复制 options.txt 失败: " + ex);
                return false;
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 旧数据迁移：处理 options.txt 失败: " + ex);
            return false;
        }
    }

    /** 内容里是否有以 {@code version:} 开头的行（正常 MC 写出的 options 第一行就是它）。 */
    private static boolean hasVersionLine(String content) {
        if (content == null || content.isEmpty()) {
            return false;
        }
        for (String line : content.split("\\R")) {
            if (line.startsWith("version:")) {
                return true;
            }
        }
        return false;
    }

    /** 复制时跳过的名字：世界锁文件、GBL 标记 / 临时项、下载半成品。 */
    private static boolean isSkippedName(String name) {
        return name.isEmpty()
                || "session.lock".equals(name)
                || name.startsWith(".gbl-")
                || name.endsWith(".part");
    }

    /** 在目标目录里找一个未被占用的临时名（{@code .gbl-part-<n>}）。 */
    private static Path freshTemp(Path dir) throws IOException {
        for (int n = 0; n < 10000; n++) {
            Path candidate = dir.resolve(".gbl-part-" + n);
            if (!Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("找不到可用的临时文件名: " + dir);
    }

    /** 清掉复制失败留下的临时项（文件或整棵目录树）；失败只记日志。 */
    private static void cleanupTemp(Path tmp) {
        if (tmp == null) {
            return;
        }
        try {
            if (Files.isDirectory(tmp)) {
                try (var stream = Files.walk(tmp)) {
                    for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
                        p.toFile().delete();
                    }
                }
            } else {
                tmp.toFile().delete();
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("[isolation] 清理临时项失败: " + tmp + " -> " + ex);
        }
    }

    /**
     * 新实例落地时按当前策略决定要不要打标记（1.8.2：命中时同时写封口标记，新装实例不复制全局旧数据）。
     *
     * <p>ALL → 一律标记；MODDED → 仅 {@link #moddable(String)} 为真；NONE → 不标记。
     * 读 {@link SettingsStore#get()}（纯 volatile 读，不在 FX 线程也没问题）。
     */
    public static void applyPolicyForNewInstance(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        SettingsStore.InstanceIsolation policy = SettingsStore.get().instanceIsolation();
        if (policy == SettingsStore.InstanceIsolation.ALL
                || (policy == SettingsStore.InstanceIsolation.MODDED && moddable(id))) {
            markAdopted(id);
            mark(id);
        }
    }

    /**
     * 该版本是否「可安装模组」：先看版本目录里的 {@code gblLoader} 标记（GBL 装的
     * Fabric / Quilt / LegacyFabric / Forge / NeoForge 都写这个），没有就回落到
     * {@link ModValidator#detectGameLoader(String)} 的文本判据（外部启动器装的实例靠它认）。
     *
     * <p>只读本地，不触网；两路都认不出 → 不可装模组（保守＝不标记，保持现状）。
     */
    public static boolean moddable(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        try {
            Map<String, Object> local = VersionJson.local(id);
            if (local != null && local.get("gblLoader") instanceof Map<?, ?> m) {
                String type = String.valueOf(m.get("type")).toLowerCase(Locale.ROOT);
                // OptiFine 只是画质补丁，不算模组加载器；其余加载器都算
                return !"optifine".equals(type);
            }
        } catch (Throwable ignored) {
            // 读不到本地 json 就走文本判据兜底（含非法 id 导致的路径异常，绝不外抛）
        }
        try {
            String fam = ModValidator.detectGameLoader(id);
            return "fabric".equals(fam) || "forge".equals(fam);
        } catch (Throwable ignored) {
            // 非法 id（如 Windows 非法字符）在拼路径时可能抛异常：按不可装模组处理
            return false;
        }
    }

    /** 「界面上正在看 / 操作的实例」：给无参旧签名（ModStore / ContentStore）桥接用。 */
    public static String active() {
        String id = activeId;
        return id != null ? id : SettingsStore.get().currentGame();
    }

    /** 换活动实例（仅界面层调：ShellView 的 currentGameId / modCenterGameId 落定处）。 */
    public static void setActive(String id) {
        activeId = (id == null || id.isBlank()) ? null : id;
    }
}
