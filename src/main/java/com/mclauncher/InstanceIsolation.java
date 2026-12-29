package com.mclauncher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 版本隔离（1.8.5 起<b>三档全局唯一真源</b>，照 HMCL {@code HMCLGameRepository#computeRunDirectory} 的口径）：
 * 「隔离」不是实例上的粘性状态，也不是每实例文件里的覆盖项，而是「当前设置 + 实例本身」每次实时算出来的
 * 运行根——
 * <ul>
 *   <li>{@code ALL}（隔离所有实例）：合法实例一律隔离 → 运行根 {@code versions/<id>}。</li>
 *   <li>{@code MODDED}（隔离模组实例）：只有 {@link #moddable(String)} 为真的实例隔离，
 *       其余走公共 {@code .minecraft}。</li>
 *   <li>{@code NONE}（不隔离实例）：全部走公共 {@code .minecraft}。</li>
 * </ul>
 * 切换下拉立即写设置，下一次启动 / 下一次界面读取就按新策略算 {@link #gameDir(String)}。
 *
 * <p><b>1.8.5 不再有每实例覆盖文件</b>：1.8.4 的 {@code versions/<id>/.gbl/instance-settings.json}
 * 不再读、不再写；历史上已经落盘的旧文件一律忽略、<b>不删</b>（零删除）。设置页三档就是唯一入口。
 *
 * <p><b>1.8.5 不再自动搬运公共数据</b>：照 HMCL，版本隔离只换运行目录，不把公共 {@code .minecraft}
 * 下的存档 / 模组 / 配置复制进实例（1.8.2~1.8.4 的「首次隔离自动复制」已删除）。
 *
 * <p><b>兼容标记</b> {@link #MARKER}（{@code .gbl-isolated}）：1.8.1/1.8.2 的隔离标记，1.8.3 起
 * <b>不再参与判定</b>，只在「确实应当隔离」时补写一份（留给旧版本 / 探针 / 回退识别）；不隔离时不删旧标记。
 * 封口标记 {@link #ADOPTED}（{@code .gbl-adopted}）只保留读写 API 给旧测试调用，业务流程不再写它。
 *
 * <p><b>线程约束</b>：{@link #isIsolated(String)} / {@link #gameDir(String)} 只读
 * {@link SettingsStore#get()} 的 volatile 快照 + 本地文件，<b>任意线程可调</b>、绝不抛。
 * {@link #reconcileAll(SettingsStore.InstanceIsolation)} 在 {@link #RECONCILE_LOCK} 内串行化（幂等、绝不抛）。
 */
public final class InstanceIsolation {

    /** 1.8.4 指纹：版本隔离每实例覆盖项（照 HMCL 的 runningDirectory 口径）。构建门禁按字节扫，勿改。 */
    public static final String FP_1_8_4_ISO = "GBL 1.8.4 版本隔离每实例覆盖照HMCL";
    static {
        System.err.println("[isolation] " + FP_1_8_4_ISO);
    }

    /** 1.8.5 指纹：三档全局唯一真源（不落每实例文件、不自动复制）。构建门禁按字节扫，勿改。 */
    public static final String FP_1_8_5_ISO = "GBL 1.8.5 版本隔离三档唯一真源不落每实例文件不自动复制";
    static {
        System.err.println("[isolation] " + FP_1_8_5_ISO);
    }

    /** 兼容隔离标记文件名（写在实例目录里，0 字节）；1.8.3 起不参与判定，只作为旧版本 / 探针的兼容标记。 */
    public static final String MARKER = ".gbl-isolated";

    /**
     * 旧数据迁移封口标记文件名（实例目录内，0 字节）：1.8.5 起流程不再写它，只保留
     * {@link #isAdopted(String)} / {@link #markAdopted(String)} 给旧测试调用。
     */
    public static final String ADOPTED = ".gbl-adopted";

    /** 并发重算串行化：避免启动重算与设置页点击重算同时写标记。 */
    private static final Object RECONCILE_LOCK = new Object();

    /**
     * 一次 {@link #reconcileAll(SettingsStore.InstanceIsolation)} 的结果摘要（不抛，供界面提示与自测断言）。
     *
     * @param scanned         本次扫到的实例数
     * @param marked          本次新写兼容标记 {@link #MARKER} 的实例数
     * @param alreadyIsolated 扫描时已带兼容标记（已隔离）的实例数
     * @param adopted         1.8.5 起恒为 0（不再自动搬运公共数据）
     * @param failed          1.8.5 起恒为 0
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
     * 实时策略：按给定策略算这个实例「该不该隔离」（＝运行根用不用 {@code versions/<id>}）。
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
        // 复用 GameScanner 的 id 合法性判定（非法字符 / "." / ".." / 路径不可用 → 不隔离）
        if (!legalId(id)) {
            return false;
        }
        if (use == SettingsStore.InstanceIsolation.ALL) {
            return true;
        }
        return moddable(id);
    }

    /**
     * id 是否合法（能拼出 {@code versions/<id>}；复用 {@link GameScanner#gameDirFor(String)} 的校验）。
     * 只读、绝不抛：非法字符 / {@code "."} / {@code ".."} / 路径不可用 → false。
     */
    private static boolean legalId(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        try {
            GameScanner.gameDirFor(id);
            return true;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * 该实例<b>当前</b>是否隔离（1.8.5：三档全局唯一真源，实时算）。
     *
     * <p>等价于 {@code shouldIsolate(currentPolicy(), id)}：不读也不写每实例文件；
     * 空 / 非法 id → false（当未隔离，绝不阻断启动）。只读 volatile 设置快照与本地版本目录，任意线程可调。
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
     * 隔离（见 {@link #isIsolated(String)}，按设置实时算）→ {@code versions/<id>}；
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

    /** 该实例是否已写过迁移封口标记 {@link #ADOPTED}；只读，非法 id / 异常 → false（仅旧测试使用）。 */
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

    /** 写封口标记（幂等，0 字节文件）。失败只打日志，绝不抛（仅旧测试使用，业务流程不再调用）。 */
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
     * 按给定策略重算全部已扫描实例（1.8.5 口径）：同步、幂等、绝不抛，任意线程可调（后台优先）。
     *
     * <p>判据是 {@code shouldIsolate(policy, id)}（三档全局唯一真源实时算）：
     * <ul>
     *   <li>不应当隔离 → 跳过（不复制、不删旧标记）。</li>
     *   <li>应当隔离且已带兼容标记 {@link #MARKER} → 计入 {@code alreadyIsolated}。</li>
     *   <li>应当隔离且还没标记 → 补写 0 字节 {@link #MARKER}，新写成才计入 {@code marked}。</li>
     * </ul>
     * <b>不复制任何数据</b>（不再自动搬运公共目录）、不写 {@link #ADOPTED}、不删任何旧标记
     * （{@code adopted=0}、{@code failed=0}、{@code failedIds=[]}）。
     *
     * @return 本次扫描 / 新写兼容标记 / 扫描时已隔离 / 恒 0 / 恒 0 的计数与 id 清单（清单不可变）
     */
    public static ReconcileResult reconcileAll(SettingsStore.InstanceIsolation policy) {
        synchronized (RECONCILE_LOCK) {
            int scanned = 0;
            int marked = 0;
            int alreadyIsolated = 0;
            List<String> markedIds = new ArrayList<>();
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
                    if (!shouldIsolate(policy, id)) {
                        continue;   // 不隔离：不动数据、不打标（旧标记留着，判定不看它）
                    }
                    if (hasMarker(id)) {
                        alreadyIsolated++;
                        continue;
                    }
                    mark(id);
                    if (hasMarker(id)) {
                        marked++;
                        markedIds.add(id);
                    }
                } catch (Throwable ex) {
                    System.err.println("[isolation] 重算实例隔离失败: " + id + " -> " + ex);
                }
            }
            return new ReconcileResult(scanned, marked, alreadyIsolated, 0, 0,
                    List.copyOf(markedIds), List.of(), List.of());
        }
    }

    /**
     * 启动路径用的隔离判定（1.8.5：不再搬运数据、不写任何文件）：直接 {@code return isIsolated(id);}。
     *
     * <p>保留方法只为不改 {@code GameLauncher.prepare()} 的调用点；不再复制公共目录数据、不写任何标记。
     */
    public static boolean ensureAdopted(String id) {
        return isIsolated(id);
    }

    /**
     * 新实例落地时按当前策略补兼容标记（1.8.5）：隔离则 {@link #mark(String)}，不隔离什么也不做。
     *
     * <p>不再写每实例覆盖文件（1.8.4 的 {@code instance-settings.json} 已删除），也不写封口标记；
     * 读 {@link SettingsStore#get()}（纯 volatile 读，不在 FX 线程也没问题）；绝不抛。
     */
    public static void applyPolicyForNewInstance(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        try {
            if (shouldIsolate(currentPolicy(), id)) {
                mark(id);
            }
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
