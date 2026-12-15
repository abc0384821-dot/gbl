package com.mclauncher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/**
 * 游戏管理页「拖拽导入」服务层（1.6.7）。
 *
 * <p>把从资源管理器拖进来的压缩包 / 文件夹装进对应目录，覆盖五类内容：
 * <ul>
 *   <li>模组：{@code .jar / .zip / .litemod} 文件，或装着模组文件的文件夹 → {@link ModStore#modsDir()}；</li>
 *   <li>资源包 / 光影：{@code .zip} 或文件夹 → {@link ContentStore#dir(Kind)}；</li>
 *   <li>世界：存档 {@code .zip} 或带 {@code level.dat} 的文件夹 → {@code saves/}（同名世界拒绝覆盖）；</li>
 *   <li>整合包：由 UI 走 {@link ModpackImporter}（{@link #readModpack(Path)} 只做读取校验）。</li>
 * </ul>
 *
 * <p>纯服务层、不碰 UI：所有落盘先写同目录临时文件 / 临时目录再原子改名，
 * 失败清理临时物，不在目标目录里留半成品。列表类判断（{@link #isAccepted(Path, Target)}、
 * {@link #detect(Path)}）只做轻量读，不抛异常——坏输入返回 false / null 由 UI 给提示。
 */
public final class DropImporter {

    /** 拖放目标类型。 */
    public enum Target { MOD, MODPACK, RESOURCEPACK, SHADER, WORLD }

    /** 一次拖放安装的结果：成功装了几个 + 每个失败项的中文原因。 */
    public record Outcome(int installed, List<String> errors) {
        public boolean allOk() {
            return errors.isEmpty();
        }
    }

    /** 世界临时目录 / 文件前缀：世界扫描会跳过以它开头的目录（复用 ContentStore 同款前缀）。 */
    private static final String TEMP_PREFIX = ".gbl-world-";
    /** 拖放写盘用的临时文件 / 目录前缀（建在同目录，move 是原子改名）。 */
    private static final String DROP_TMP = ".gbl-drop-";
    /** 模组文件夹最多往下找 3 层（根 + 子目录 + 孙目录），避免误扫超大目录。 */
    private static final int MOD_SCAN_DEPTH = 3;

    private DropImporter() {
        // 静态工具类，别让人 new 出来
    }

    // ------------------------------------------------------------------ 轻量判定（拖入时用）

    /**
     * 这个路径拖到该目标页能不能处理。只看名字 / 是否目录，不做 zip 解包（拖入悬停时高频调用）。
     * 真正合不合法在 {@link #install} 里逐项校验并给出中文原因。
     */
    public static boolean isAccepted(Path path, Target target) {
        if (path == null || target == null) {
            return false;
        }
        try {
            boolean dir = Files.isDirectory(path);
            boolean file = Files.isRegularFile(path);
            String lower = path.getFileName() == null
                    ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
            return switch (target) {
                case MOD -> dir || (file && ModStore.isModFile(path));
                case MODPACK -> file && (lower.endsWith(".mrpack") || lower.endsWith(".zip"));
                case RESOURCEPACK, SHADER -> dir || (file && lower.endsWith(".zip"));
                case WORLD -> dir || (file && lower.endsWith(".zip"));
            };
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 自动识别一个路径属于哪类内容（游戏管理首页拖放用）。认不出返回 null。
     * 只有真正松手落盘后才调用，可以做 zip 条目读取。
     */
    public static Target detect(Path path) {
        if (path == null) {
            return null;
        }
        try {
            if (Files.isDirectory(path)) {
                if (Files.isRegularFile(path.resolve("level.dat"))) {
                    return Target.WORLD;
                }
                if (Files.isRegularFile(path.resolve("pack.mcmeta"))) {
                    boolean shaders = Files.isDirectory(path.resolve("shaders"));
                    boolean assets = Files.isDirectory(path.resolve("assets"));
                    return shaders && !assets ? Target.SHADER : Target.RESOURCEPACK;
                }
                if (Files.isDirectory(path.resolve("shaders"))) {
                    return Target.SHADER;
                }
                if (hasModFileInside(path)) {
                    return Target.MOD;
                }
                String lower = path.getFileName() == null
                        ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".mrpack")) {
                    return Target.MODPACK;
                }
                return null;
            }
            if (!Files.isRegularFile(path)) {
                return null;
            }
            String lower = path.getFileName().toString().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".jar") || lower.endsWith(".litemod")) {
                return Target.MOD;
            }
            if (lower.endsWith(".mrpack")) {
                return Target.MODPACK;
            }
            if (!lower.endsWith(".zip")) {
                return null;
            }
            try (ZipFile zip = new ZipFile(path.toFile())) {
                if (zip.getEntry("modrinth.index.json") != null) {
                    return Target.MODPACK;
                }
                if (zipLooksLikeWorld(zip)) {
                    return Target.WORLD;
                }
                if (zip.getEntry("pack.mcmeta") != null) {
                    boolean shaders = hasEntryPrefix(zip, "shaders/");
                    boolean assets = hasEntryPrefix(zip, "assets/");
                    return shaders && !assets ? Target.SHADER : Target.RESOURCEPACK;
                }
                if (hasEntryPrefix(zip, "shaders/")) {
                    return Target.SHADER;
                }
                if (zip.getEntry("fabric.mod.json") != null
                        || zip.getEntry("quilt.mod.json") != null
                        || zip.getEntry("mcmod.info") != null
                        || zip.getEntry("META-INF/mods.toml") != null
                        || zip.getEntry("litemod.json") != null) {
                    return Target.MOD;
                }
            }
            return null;
        } catch (IOException | RuntimeException ex) {
            System.err.println("[drop] 识别 " + displayName(path) + " 失败: " + ex);
            return null;
        }
    }

    /** 整合包读取校验：转交 {@link ModpackImporter#read(Path)}，错误消息保持原样中文。 */
    public static ModpackImporter.Manifest readModpack(Path pack) throws IOException {
        return ModpackImporter.read(pack);
    }

    // ------------------------------------------------------------------ 安装

    /**
     * 把 paths 逐个装进 target。单个失败不影响其它项，失败原因进 {@link Outcome#errors()}。
     * 调用方在后台线程跑（可能复制很大的文件夹 / 解压世界包），回 FX 线程再刷新界面。
     */
    public static Outcome install(Target target, List<Path> paths) {
        if (target == null) {
            throw new IllegalArgumentException("缺少拖放目标类型");
        }
        if (target == Target.MODPACK) {
            throw new IllegalArgumentException("整合包请走 ModpackImporter 导入");
        }
        List<String> errors = new ArrayList<>();
        int installed = 0;
        if (paths == null) {
            return new Outcome(0, errors);
        }
        for (Path src : paths) {
            if (src == null) {
                continue;
            }
            try {
                installed += installOne(target, src);
            } catch (Exception ex) {
                String msg = ex.getMessage();
                String friendly = (msg == null || msg.isBlank())
                        ? "没装上（" + ex.getClass().getSimpleName() + "）" : msg;
                errors.add("「" + displayName(src) + "」" + friendly);
            }
        }
        return new Outcome(installed, errors);
    }

    /** 装一个路径，返回装进去的项数（模组文件夹可能多个文件，其余 1）。 */
    private static int installOne(Target target, Path src) throws IOException {
        if (!Files.exists(src)) {
            throw new IOException("找不到这个文件或文件夹（可能已被移走）");
        }
        return switch (target) {
            case MOD -> installMods(src);
            case RESOURCEPACK -> installContent(ContentStore.Kind.RESOURCEPACK, src);
            case SHADER -> installContent(ContentStore.Kind.SHADER, src);
            case WORLD -> installWorld(src);
            case MODPACK -> throw new IOException("整合包请走整合包管理页导入");
        };
    }

    private static int installMods(Path src) throws IOException {
        if (Files.isDirectory(src)) {
            List<Path> files = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(src, MOD_SCAN_DEPTH)) {
                for (Path p : (Iterable<Path>) walk::iterator) {
                    if (!Files.isRegularFile(p)) {
                        continue;
                    }
                    String name = p.getFileName().toString();
                    if (name.startsWith(".")) {
                        continue;
                    }
                    if (ModStore.isModFile(p)) {
                        files.add(p);
                    }
                }
            }
            if (files.isEmpty()) {
                throw new IOException("文件夹里没找到模组文件（.jar / .zip / .litemod）");
            }
            files.sort(Comparator.comparing(p -> p.getFileName().toString()));
            int n = 0;
            for (Path f : files) {
                installModFile(f);
                n++;
            }
            return n;
        }
        if (!Files.isRegularFile(src)) {
            throw new IOException("只支持模组文件或装着模组的文件夹");
        }
        if (!ModStore.isModFile(src)) {
            throw new IOException("只支持模组文件（.jar / .zip / .litemod）或装着模组的文件夹");
        }
        installModFile(src);
        return 1;
    }

    private static void installModFile(Path src) throws IOException {
        String rawName = src.getFileName().toString();
        // 拖进来的如果是禁用态（.disabled），装进去就是启用态
        String base = ModStore.stripDisabled(rawName);
        String name = safeName(base);
        Path root = ModStore.modsDir().toAbsolutePath().normalize();
        Files.createDirectories(root);
        Path target = root.resolve(name).normalize();
        if (!target.startsWith(root)) {
            throw new IOException("文件名越出了 mods 目录");
        }
        copyFileAtomic(src, root, target);
    }

    private static int installContent(ContentStore.Kind kind, Path src) throws IOException {
        Path root = ContentStore.dir(kind).toAbsolutePath().normalize();
        Files.createDirectories(root);
        String rawName = src.getFileName() == null ? "" : src.getFileName().toString();
        if (Files.isDirectory(src)) {
            String name = safeName(ModStore.stripDisabled(rawName));
            Path target = root.resolve(name).normalize();
            if (!target.startsWith(root)) {
                throw new IOException("文件夹名越出了目标目录");
            }
            Path disabled = root.resolve(name + ".disabled");
            if (Files.exists(target) || Files.exists(disabled)) {
                throw new IOException("已存在同名文件夹「" + name + "」，先卸载或改名再拖进来");
            }
            copyDirAtomic(src, root, target);
            return 1;
        }
        if (!Files.isRegularFile(src)) {
            throw new IOException("只支持压缩包（.zip）或文件夹");
        }
        if (!rawName.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw new IOException("只支持压缩包（.zip）或文件夹");
        }
        String name = safeName(rawName);
        Path target = root.resolve(name).normalize();
        if (!target.startsWith(root)) {
            throw new IOException("文件名越出了目标目录");
        }
        // 同名压缩包直接替换（更新版材质包 / 光影包常见用法）
        copyFileAtomic(src, root, target);
        return 1;
    }

    private static int installWorld(Path src) throws IOException {
        Path saves = ContentStore.dir(ContentStore.Kind.WORLD).toAbsolutePath().normalize();
        Files.createDirectories(saves);
        if (Files.isDirectory(src)) {
            if (!Files.isRegularFile(src.resolve("level.dat"))) {
                throw new IOException("不像世界存档（文件夹里没有 level.dat）");
            }
            String name = safeName(src.getFileName().toString());
            Path target = saves.resolve(name).normalize();
            if (!target.startsWith(saves)) {
                throw new IOException("世界名非法");
            }
            if (Files.exists(target)) {
                throw new IOException("世界「" + name + "」已存在，请先卸载再导入");
            }
            Path temp = Files.createTempDirectory(saves, TEMP_PREFIX);
            try {
                Path content = temp.resolve("content");
                copyTree(src, content);
                Files.move(content, target);
            } finally {
                deleteTempTree(temp);
            }
            return 1;
        }
        if (!Files.isRegularFile(src)) {
            throw new IOException("只支持存档压缩包（.zip）或文件夹");
        }
        String rawName = src.getFileName().toString();
        if (!rawName.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw new IOException("只支持存档压缩包（.zip）或文件夹");
        }
        if (!zipLooksLikeWorld(src)) {
            throw new IOException("不像世界存档（压缩包里没有 level.dat）");
        }
        String worldName = stripZipExt(rawName);
        if (worldName.isBlank()) {
            worldName = "world";
        }
        byte[] bytes = Files.readAllBytes(src);
        ContentStore.installWorld(worldName, bytes);
        return 1;
    }

    // ------------------------------------------------------------------ 原子落盘 / 目录复制

    /** 文件复制到同目录临时文件再原子改名覆盖目标；失败清掉临时文件。 */
    private static void copyFileAtomic(Path src, Path root, Path target) throws IOException {
        if (Files.isRegularFile(src) && Files.isRegularFile(target) && Files.isSameFile(src, target)) {
            return;   // 拖进来的就是目标本身（已是想要的状态），不必自己覆盖自己
        }
        Path part = Files.createTempFile(root, DROP_TMP, ".part");
        try {
            Files.copy(src, part, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** 目录复制到同目录临时目录、再把内容目录改名成目标；失败清掉临时目录。 */
    private static void copyDirAtomic(Path src, Path root, Path target) throws IOException {
        Path temp = Files.createTempDirectory(root, DROP_TMP);
        try {
            Path content = temp.resolve("content");
            copyTree(src, content);
            Files.move(content, target);
        } finally {
            deleteTempTree(temp);
        }
    }

    /** 递归复制目录树（不追符号链接目录）；相对路径归一化后必须仍在目标目录内。 */
    private static void copyTree(Path src, Path dest) throws IOException {
        Path srcRoot = src.toAbsolutePath().normalize();
        Path destRoot = dest.toAbsolutePath().normalize();
        Files.createDirectories(destRoot);
        try (Stream<Path> walk = Files.walk(srcRoot)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path rel = srcRoot.relativize(p);
                Path out = destRoot.resolve(rel.toString()).normalize();
                if (!out.startsWith(destRoot)) {
                    throw new IOException("目录结构越界: " + rel);
                }
                if (Files.isDirectory(p)) {
                    Files.createDirectories(out);
                } else if (Files.isRegularFile(p)) {
                    if (out.getParent() != null) {
                        Files.createDirectories(out.getParent());
                    }
                    Files.copy(p, out, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** 只清理本类在目标目录里建的临时目录（不碰用户文件）。 */
    private static void deleteTempTree(Path temp) {
        if (temp == null || !Files.exists(temp)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(temp)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响安装结果
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }

    // ------------------------------------------------------------------ 小工具

    /** 文件名净化：去路径分隔符与 Windows 非法字符，拒绝空 / . / ..，过长则截断主名保留扩展名。 */
    static String safeName(String raw) throws IOException {
        if (raw == null) {
            throw new IOException("名字为空");
        }
        String s = raw.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_").trim();
        while (s.endsWith(".") || s.endsWith(" ")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty() || s.equals(".") || s.equals("..")) {
            throw new IOException("名字不合法");
        }
        if (s.length() > 180) {
            int dot = s.lastIndexOf('.');
            String ext = dot > 0 && s.length() - dot <= 16 ? s.substring(dot) : "";
            s = s.substring(0, 180 - ext.length()) + ext;
        }
        return s;
    }

    private static String stripZipExt(String name) {
        if (name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            return name.substring(0, name.length() - 4);
        }
        return name;
    }

    /** 文件名（不含父目录）；空路径返回空串。UI 报错时用。 */
    public static String displayName(Path p) {
        if (p == null) {
            return "";
        }
        Path fn = p.getFileName();
        return fn == null ? p.toString() : fn.toString();
    }

    private static boolean hasModFileInside(Path dir) {
        try (Stream<Path> walk = Files.walk(dir, MOD_SCAN_DEPTH)) {
            return walk.anyMatch(p -> Files.isRegularFile(p) && ModStore.isModFile(p));
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    private static boolean hasEntryPrefix(ZipFile zip, String prefix) {
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            String name = entries.nextElement().getName().replace('\\', '/');
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** zip 里在根或单个顶层目录下有 level.dat 就算世界包（与 ContentStore.installWorld 的提升口径一致）。 */
    private static boolean zipLooksLikeWorld(ZipFile zip) {
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            String name = entries.nextElement().getName().replace('\\', '/');
            String[] seg = name.split("/");
            if (seg.length >= 1 && seg.length <= 2 && seg[seg.length - 1].equals("level.dat")) {
                return true;
            }
        }
        return false;
    }

    private static boolean zipLooksLikeWorld(Path zipPath) {
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            return zipLooksLikeWorld(zip);
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }
}
