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
 * 版本隔离（1.8.3 起为<b>实时策略</b>，照 HMCL {@code HMCLGameRepository#computeRunDirectory} 的口径）：
 * 「隔离」不是实例上的粘性状态，而是「当前设置 + 实例本身」每次实时算出来的运行根——
 * <ul>
 *   <li>{@code ALL}（隔离所有实例）：合法实例一律隔离 → 运行根 {@code versions/<id>}。</li>
 *   <li>{@code MODDED}（隔离模组实例）：只有 {@link #moddable(String)} 为真的实例隔离，
 *       其余走公共 {@code .minecraft}。</li>
 *   <li>{@code NONE}（不隔离实例）：全部走公共 {@code .minecraft}。</li>
 * </ul>
 * 切换下拉立即写设置，下一次启动 / 下一次界面读取就按新策略算 {@link #gameDir(String)}。
 * 1.8.2 的「已隔离保持不变（粘性）」在 1.8.3 废弃：那会让三档在游戏里表现完全一样。
 *
 * <p><b>旧数据迁移（每个实例只做一次）</b>：实例第一次「变成隔离」时，先把全局 {@code .minecraft}
 * 下的运行数据白名单（存档 / 模组 / 配置 / 选项等）<b>复制</b>一份进实例目录——只复制、绝不移动、
 * 目标已有同名项绝不覆盖；核心项全部成功才写封口标记 {@link #ADOPTED}。封口标记是「这台实例已经搬过
 * 一次」的一次性凭据，<b>不是「是否隔离」的依据</b>：迁移没成功就不写封口，下次重算 /
 * 下次启动自动重试。新装实例由 {@link #applyPolicyForNewInstance(String)} 直接封口，不继承全局旧数据。
 *
 * <p><b>兼容标记</b> {@link #MARKER}（{@code .gbl-isolated}）：1.8.1/1.8.2 的隔离标记，1.8.3 起
 * <b>不再参与判定</b>，只在「确实应当隔离」时补写一份（跟着实例目录走：改名跟着改名、复制跟着复制，
 * 留给旧版本 / 探针 / 回退识别）；不隔离时不删旧标记——{@link #isIsolated(String)} 已经不读它，留着无害。
 *
 * <p><b>线程约束</b>：{@link #isIsolated(String)} / {@link #gameDir(String)} 只读
 * {@link SettingsStore#get()} 的 volatile 快照 + 本地文件，<b>任意线程可调</b>、绝不抛。
 * {@link #reconcileAll(SettingsStore.InstanceIsolation)} 与 {@link #ensureAdopted(String)} 在
 * {@link #RECONCILE_LOCK} 内串行化复制（幂等、绝不抛）；数据量大的复制请放后台线程。
 */
public final class InstanceIsolation {

    /** 兼容隔离标记文件名（实现在实例目录里，0 字节）；1.8.3 起不参与判定，只作为旧版本 / 探针的兼容标记。 */
    public static final String MARKER = ".gbl-isolated";

    /**
     * 旧数据迁移封口标记文件名（实例目录内，0 字节）：表示该实例已经过「公共目录数据迁移」这一步，
     * 不再重复复制。1.8.3 的判定只看它（不看 {@link #MARKER}）。
     */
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

    /**
     * 一次 {@link #reconcileAll(SettingsStore.InstanceIsolation)} 的结果摘要（不抛，供界面提示与自测断言）。
     *
     * @param scanned       本次扫到的实例数
     * @param marked        本次新写兼容标记 {@link #MARKER} 的实例数
     * @param alreadyIsolated 扫描时已封口（旧数据已迁移过）的实例数（1.8.3 口径：不再表示「已隔离」）
     * @param adopted       本次新封口（刚完成旧数据迁移）的实例数
     * @param failed        本次迁移 / 打标失败的实例数
     */
    public record ReconcileResult(int scanned, int marked, int alreadyIsolated, int adopted, int failed,
                                  List<String> markedIds, List<String> adoptedIds, List<String> failedIds) {
    }

    /** 「界面上正在看 / 操作的实例」；null 表示没设过，回落到设置里的 currentGame。 */
    private static volatile String activeId;

    private InstanceIsolation() {
    }

    /** 当前设置里的隔离策略（纯 volatile 快照读，任意线程可调；读不到按 MODDED，绝不抛）。 */
    private static SettingsStore.InstanceIsolation currentPolicy() {
        try {
            SettingsStore st = SettingsStore.get();
            SettingsStore.InstanceIsolation p = st == null ? null : st.instanceIsolation();
            return p == null ? SettingsStore.InstanceIsolation.MODDED : p;
        } catch (Throwable ex) {
            return SettingsStore.InstanceIsolation.MODDED;
        }
    }

    /**
     * 1.8.3 实时策略：按给定策略算这个实例「该不该隔离」（＝运行根用不用 {@code versions/<id>}）。
     *
     * <ul>
     *   <li>{@code NONE} → 恒 false（不隔离实例：全部走公共 {@code .minecraft}）。</li>
     *   <li>{@code ALL} → id 合法（非空、能拼出 {@code versions/<id>}：不含非法字符 / {@code .} 不会
     *       解析到 {@code versions/} 根）即 true。</li>
     *   <li>{@code MODDED} → {@link #moddable(String)}（可装模组才隔离）。</li>
     *   <li>{@code policy == null} → 用 {@link SettingsStore#get()} 里的当前策略。</li>
     * </ul>
     *
     * <p>只读设置与本地文件，<b>绝不抛</b>：空 id / 非法 id / 任何异常一律 false（当未隔离）。
     */
    public static boolean shouldIsolate(SettingsStore.InstanceIsolation policy, String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        SettingsStore.InstanceIsolation use = policy == null ? currentPolicy() : policy;
        if (use == SettingsStore.InstanceIsolation.NONE) {
            return false;
        }
        boolean legal;
        try {
            // 复用 GameScanner 的 id 合法性判定（非法字符 / "." / ".." / 路径不可用 → 不隔离）
            GameScanner.gameDirFor(id);
            legal = true;
        } catch (IOException | RuntimeException ex) {
            legal = false;
        }
        if (!legal) {
            return false;
        }
        if (use == SettingsStore.InstanceIsolation.ALL) {
            return true;
        }
        return moddable(id);
    }

    /**
     * 该实例<b>当前</b>是否隔离（1.8.3：由当前设置 + 实例本身实时算出，不再看标记文件）。
     *
     * <p>等价于 {@code shouldIsolate(SettingsStore.get().instanceIsolation(), id)}。
     * 任何异常 / 非法 id → false（当未隔离，绝不阻断启动）。
     */
    public static boolean isIsolated(String id) {
        return shouldIsolate(currentPolicy(), id);
    }

    /** 兼容标记 {@link #MARKER} 是否已存在（只读；非法 id / 异常 → false）。 */
    private static boolean hasMarker(String id) {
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
     * 隔离（见 {@link #isIsolated(String)}，1.8.3 实时按设置算）→ {@code versions/<id>}；
     * 否则 → {@link Platform#minecraftDir()}（公共 {@code .minecraft}，同 1.8 / HMCL）。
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

    /** 按当前设置里的策略重算全部已扫描实例（见 {@link #reconcileAll(SettingsStore.InstanceIsolation)}）。 */
    public static ReconcileResult reconcileAll() {
        return reconcileAll(currentPolicy());
    }

    /**
     * 按给定策略重算全部已扫描实例（1.8.3 实时策略口径）：同步、幂等、绝不抛，任意线程可调（后台优先）。
     *
     * <p>只对「按策略应当隔离」的实例做一次性旧数据迁移（复制）与兼容标记；「不隔离」的实例什么都不做
     * （不复制、不删旧标记——{@link #isIsolated(String)} 已经不读 {@link #MARKER}，留着无害）：
     * <ul>
     *   <li>{@code shouldIsolate(policy, id) == false} → 跳过。</li>
     *   <li>应当隔离、尚未封口（无 {@link #ADOPTED}）→ {@link #adoptLegacyData(String)}；
     *       成功才写封口并计入 {@code adoptedIds}，失败计入 {@code failedIds}、<b>不写任何标记</b>
     *       并跳过本实例（下次重算 / 下次启动重试）。</li>
     *   <li>应当隔离且已封口（或本次刚封口）→ 补写兼容标记 {@link #MARKER}（本来就有的不重复计数）。</li>
     * </ul>
     *
     * <p>单实例异常只计入失败清单并继续；{@code policy == null} 按当前设置里的策略处理。
     *
     * @return 本次扫描 / 新写兼容标记 / 扫描时已封口 / 新封口 / 失败的计数与 id 清单（清单不可变）
     */
    public static ReconcileResult reconcileAll(SettingsStore.InstanceIsolation policy) {
        SettingsStore.InstanceIsolation use = policy == null ? currentPolicy() : policy;
        synchronized (RECONCILE_LOCK) {
            int scanned = 0;
            int marked = 0;
            int alreadyAdopted = 0;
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
                    // 按当前策略不隔离：不动数据、不打标（旧标记留着，判定不再看它）
                    if (!shouldIsolate(use, id)) {
                        continue;
                    }
                    if (isAdopted(id)) {
                        alreadyAdopted++;
                    } else {
                        boolean copied;
                        try {
                            copied = adoptLegacyData(id);
                        } catch (Throwable ex) {
                            System.err.println("[isolation] 旧数据迁移异常: " + id + " -> " + ex);
                            copied = false;
                        }
                        if (!copied) {
                            // 核心数据没迁成功：不写任何标记（隔离状态由策略实时决定，不受影响）
                            failed++;
                            failedIds.add(id);
                            continue;
                        }
                        markAdopted(id);
                        adopted++;
                        adoptedIds.add(id);
                    }
                    // 兼容标记：新写成功才算 marked（界面用它提示「已为 N 个已有实例开启隔离」）
                    boolean hadMarker = hasMarker(id);
                    mark(id);
                    if (!hadMarker && hasMarker(id)) {
                        marked++;
                        markedIds.add(id);
                    }
                } catch (Throwable ex) {
                    System.err.println("[isolation] 重算实例隔离失败: " + id + " -> " + ex);
                    failed++;
                    failedIds.add(id);
                }
            }
            return new ReconcileResult(scanned, marked, alreadyAdopted, adopted, failed,
                    List.copyOf(markedIds), List.copyOf(adoptedIds), List.copyOf(failedIds));
        }
    }

    /**
     * 启动路径用的封口补课（1.8.3）：当前策略下该实例<b>应当隔离</b>但还没封口时（典型场景：用户刚把
     * 下拉切到「隔离所有」就立刻点启动，后台 reconcile 还没跑完），在这里<b>同步</b>完成一次旧数据复制，
     * 成功写封口标记并返回 true；不抛异常。
     *
     * <p>不满足条件（不需要隔离 / 已封口 / id 非法）→ 无动作：前者返回 false，已封口返回 true。
     * 复制失败 → 返回 false 且<b>不写任何标记</b>（下次重算或下次启动重试）。
     * 与 {@link #reconcileAll(SettingsStore.InstanceIsolation)} 共用 {@link #RECONCILE_LOCK}，
     * 并在锁内二次检查，避免和后台重算同时给同一实例复制。
     */
    public static boolean ensureAdopted(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        try {
            if (!isIsolated(id)) {
                return false;
            }
            if (isAdopted(id)) {
                return true;
            }
            synchronized (RECONCILE_LOCK) {
                if (!isIsolated(id)) {
                    return false;
                }
                if (isAdopted(id)) {
                    return true;
                }
                boolean copied;
                try {
                    copied = adoptLegacyData(id);
                } catch (Throwable ex) {
                    System.err.println("[isolation] 启动前旧数据迁移异常: " + id + " -> " + ex);
                    copied = false;
                }
                if (!copied) {
                    return false;
                }
                markAdopted(id);
                mark(id);   // 兼容标记：与 reconcile 保持一致（不影响实时判定）
                return true;
            }
        } catch (Throwable ex) {
            System.err.println("[isolation] 启动前旧数据迁移失败: " + id + " -> " + ex);
            return false;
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
     * 新实例落地时按当前策略决定要不要封口（1.8.3）：<b>新装实例不继承全局旧数据</b>。
     *
     * <p>{@code shouldIsolate(当前策略, id)} 为真 → 直接写封口标记 {@link #ADOPTED}（以后即使切策略
     * 也不会再给它迁移公共数据）＋兼容标记 {@link #MARKER}；否则什么都不做——在 {@code NONE} /
     * 不可装模组的分支下新实例本来就走公共目录，之后真的切到隔离时再按需迁移一次公共数据即可。
     * 读 {@link SettingsStore#get()}（纯 volatile 读，不在 FX 线程也没问题）；绝不抛。
     */
    public static void applyPolicyForNewInstance(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        try {
            if (!shouldIsolate(currentPolicy(), id)) {
                return;
            }
            markAdopted(id);
            mark(id);
        } catch (Throwable ex) {
            System.err.println("[isolation] 新实例隔离标记失败: " + id + " -> " + ex);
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
