package com.mclauncher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * 版本隔离（1.8.1）：每个实例一个 0 字节标记文件 {@code versions/<id>/.gbl-isolated}。
 *
 * <p>为什么用目录内标记文件而不是配置里的 id 列表：标记跟着实例目录走——{@link GameScanner} 的
 * 改名会跟着改名、整目录复制会一起复制（副本继承隔离）、删目录即自动消失，不需要跟任何列表同步，
 * 也不用升配置 schema。每个实例多一个 0 字节文件无副作用（扫描只列目录、认 jar 只认 {@code .jar}）。
 *
 * <p><b>存量实例不迁移</b>：没有标记就是未隔离，行为与 1.8 完全一致（共用 {@code .minecraft}）。
 * 把 1.8 老实例一刀切成隔离＝让用户「打开游戏看不到自己的存档」，产品文案也只承诺「新安装的实例」。
 *
 * <p><b>线程约束</b>：{@link #active()} 是给无参旧签名（{@code ModStore} / {@code ContentStore}）桥接的
 * 全局状态，只允许 FX 线程（ShellView）写；后台任务一律显式传 id（{@link #gameDir(String)} 等带参重载）。
 */
public final class InstanceIsolation {

    /** 隔离标记文件名（实现在实例目录里，0 字节）。 */
    public static final String MARKER = ".gbl-isolated";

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

    /**
     * 新实例落地时按当前策略决定要不要打标记（只在这时调，别拿去改存量实例）。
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
        } catch (IOException | RuntimeException ignored) {
            // 读不到本地 json 就走文本判据兜底
        }
        String fam = ModValidator.detectGameLoader(id);
        return "fabric".equals(fam) || "forge".equals(fam);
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
