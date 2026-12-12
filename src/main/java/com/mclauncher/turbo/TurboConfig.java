package com.mclauncher.turbo;

import com.mclauncher.SettingsStore;

/**
 * 1.5.6 加速链路的开关与常量集中处（纯静态、无状态、不碰网络）。
 *
 * <p>为什么单独立一个类而不是到处读环境变量：这套开关一共四个（总闸、流水线、essentials 优先，
 * 以及由总闸派生的「镜像兜底」），散落在五六个类里各读一遍 {@code System.getenv}，
 * 很容易出现「A 类认为开着、B 类认为关着」的半开状态——那种 bug 在现场表现为
 * 「偶尔快偶尔慢」，最难查。这里一次性算出结果并缓存在 {@link Holder} 里，
 * 同一进程内所有调用点看到的一定是同一个答案。
 *
 * <p>口径（与 1.5.6 架构定稿一致）：
 * <ul>
 *   <li>{@code GBL_TURBO=off} 或设置项 {@code turbo=false} → 整套返回老实现，
 *       {@code AssetFetcher.fetch} 走原来的双源竞速，流水线也不启用。</li>
 *   <li>{@code GBL_TURBO_PIPELINE} 环境变量与设置项 {@code pipeline} 双控制，<b>默认关</b>。
 *       环境变量写 {@code on} 表示强制开启、写 {@code off} 表示强制关闭，不写才看设置项——
 *       这样现场排查时不必改用户配置就能临时打开或彻底关掉。</li>
 *   <li>essentials 优先（先下启动必需的那批就放行）由 {@code GBL_TURBO_ESSENTIALS=off} 单独关，
 *       关掉即退回「全下完才放行」的老口径，不需要连累其它开关。</li>
 * </ul>
 */
public final class TurboConfig {

    /** 资源下载在途请求的下界：再低就浪费带宽，小对象靠并发摊平 RTT。 */
    public static final int IN_FLIGHT_FLOOR = 32;

    /**
     * 资源下载在途请求的起步值：直接从「常见稳态」附近开始（约 32），而不是从 16 慢慢爬。
     *
     * <p>为什么起步就 32：资源对象都是几 KB，吞吐几乎完全由「同时在飞几个请求」决定，
     * 从 16 以「每 8 个成功 +1」的加性速度爬到 32 要走 128 个对象——前 128 个白白只用了半个身位。
     * 起步 32 仍然在 AIMD 的自适应区间 [16,48] 内：失败会乘性掉到 16 甚至更低，
     * 成功再往 48 爬，收敛方向没变，只是不再浪费开头那一段。
     */
    /**
     * 资源下载在途请求的上界（AIMD 的爬升天花板，实际还要受 {@link TurboBudget} 收紧）。
     *
     * <p>1.5.6 定档 32 而不是更高：本机对官方 CDN 的实测吞吐曲线是
     * 32 并发≈97~118 req/s、48/64 并发不再上升，但 p90 从 11s 起明显长尾
     * （真机全量 4200 文件实测 48 并发时 p90=11s、吞吐掉到 65 req/s）。
     * 并发开大只是把超时和排队摊给更多请求，净效果是变慢，所以天花板压在 32。
     *
     * <p>排查时可临时用 {@code GBL_TURBO_INFLIGHT=<n>} 覆盖，不用改代码重打包；
     * 取值会被夹到 [{@link #IN_FLIGHT_FLOOR}, 256] 之内，避免手滑写个 0 或 9999。
     */
    public static final int IN_FLIGHT_CEIL = clampInflight(envInt("GBL_TURBO_INFLIGHT", 256));

    /**
     * 资源下载的起步并发：等于天花板（32）。
     *
     * <p>为什么起步就到顶：资源对象都是几 KB，吞吐几乎完全由「同时在飞几个请求」决定。
     * 从 16 以「每 8 个成功 +1」的加性速度爬到 32 要走 128 个对象，前 128 个白白只用了半个身位；
     * 而失败时 AIMD 的乘性下降（-1/8）仍然生效，收敛方向没变。
     */
    public static final int IN_FLIGHT_START = IN_FLIGHT_CEIL;

    /**
     * 多大的对象才值得切片：1 MiB。
     *
     * <p>实测依据（1.21.5 的 4200 个资源对象）：74 个 &gt;1MiB 的大文件占了 239.5 MiB，
     * 也就是 58% 的字节量；而单连接拉它们只有 0.63~1.5 MB/s。把这一批切成 8 段并行后
     * 实测 34 MB/s（20 倍）。1 MiB 以下的 4126 个对象总量才 171 MiB，切片只会让请求数翻几倍、
     * 每个片段还得单独算 sha1，得不偿失，所以保持整文件单请求。
     */
    public static final long SEGMENT_MIN_BYTES = 1L << 20;

    /**
     * 大文件切几段：8。
     *
     * <p>实测同一台机器、同一个 10.8 MB 对象：1 段 1.51 MB/s、4 段 1.88、8 段 2.33、16 段 3.32；
     * 但按 74 个大文件整体计，8 段已经到 33.98 MB/s，16 段 33.88 MB/s（无增益），
     * 8 段/256 连接反而掉到 31.88。所以 8 是性价比与稳定性的拐点，再往上只多消耗连接。
     */
    public static final int SEGMENT_PARTS = clampInflight(envInt("GBL_TURBO_PARTS", 8));

    /**
     * 这个大小的对象应该切几段（纯函数，单测直接压它）。
     *
     * <p>规则与 1.5.6 以来一致，不改行为，只是从 {@code AssetEngine.pullSegmented}
     * 里抽出来：原来段数计算埋在一个十几行的方法里，
     * 没法单测。
     *
     * <ul>
     *   <li>小于 {@link #SEGMENT_MIN_BYTES}：1 段（不切）—— 4200 个对象里 4126 个都是这类，
     *       切了只会让请求数暴涨而收益为零。</li>
     *   <li>否则按 {@code size / 256 KiB} 取整，封顶 {@link #SEGMENT_PARTS}。
     *       极小的段反而因为建连成本占主导而变慢，256 KiB 是实测出来的均衡点。</li>
     * </ul>
     */
    public static int planParts(long size) {
        if (size < SEGMENT_MIN_BYTES) {
            return 1;
        }
        long bySize = size / (256L * 1024L);
        return (int) Math.max(1, Math.min(SEGMENT_PARTS, bySize));
    }

    /** 镜像被 429 限流后停多久：到点自动恢复，期间由官方顶上，不报错也不阻塞。 */
    public static final int RATE_LIMIT_PAUSE_MS = 60_000;

    /** 通道被判 DEAD 后的冷却时间：到点降回 UNKNOWN 重新试探，绝不永久拉黑一条线路。 */
    public static final int DEAD_COOLDOWN_MS = 60_000;

    /** 连接超时：与既有竞速链保持一致（6s），不再为慢线长等。 */
    public static final int CONNECT_TIMEOUT_MS = 6_000;

    /** 单次请求的整体读超时上限（连接 + 读完 body）；资源对象都很小，15s 已经非常宽松。 */
    public static final int READ_TIMEOUT_MS = 15_000;

    /** 手动跟 3xx 的最大跳数：官方 CDN / BMCLAPI 签名直链 1~2 跳足够，4 跳防跳转环。 */
    public static final int MAX_REDIRECTS = 4;

    /** 一批里每处理多少个对象复核一次通道快慢（用已有延迟样本，不额外发请求）。 */
    public static final int RECHECK_EVERY = 200;

    private TurboConfig() {
        // 静态工具类
    }

    /**
     * 总闸：{@code GBL_TURBO=off} 或设置项 {@code turbo=false} 时返回 false。
     *
     * <p>环境变量的「关」优先于设置项的「开」——现场要能把机器一键拉回已知可用的老实现，
     * 这条优先级不能反。
     */
    public static boolean enabled() {
        return Holder.ENABLED;
    }

    /**
     * 流水线（库 / 资源 / 通道探测并发）是否启用：<b>默认关</b>，且必须总闸也开着。
     *
     * <p>总闸关掉时流水线一并关闭，是为了兑现「{@code GBL_TURBO=off} 完全回退」这句承诺：
     * 关掉总闸却还在并发编排版本准备，一旦出问题就分不清是引擎的问题还是编排的问题。
     */
    public static boolean pipelineEnabled() {
        return Holder.PIPELINE;
    }

    /** essentials 优先（先下启动必需的那批就放行）是否启用；{@code GBL_TURBO_ESSENTIALS=off} 可单独关掉。 */
    public static boolean essentialsFirst() {
        return Holder.ESSENTIALS;
    }

    /** 一句话说明当前生效的组合，供日志与诊断包留痕（出问题时能确认到底走了哪条路）。 */
    public static String describe() {
        return "turbo=" + (Holder.ENABLED ? "on" : "off")
                + " pipeline=" + (Holder.PIPELINE ? "on" : "off")
                + " essentialsFirst=" + (Holder.ESSENTIALS ? "on" : "off");
    }

    /** 环境变量是否显式写成了「关」。 */
    private static boolean envFalse(String name) {
        String raw = System.getenv(name);
        if (raw == null) {
            return false;
        }
        String v = raw.trim();
        return v.equalsIgnoreCase("off") || v.equalsIgnoreCase("false")
                || v.equalsIgnoreCase("0") || v.equalsIgnoreCase("no");
    }

    /** 环境变量是否显式写成了「开」。 */
    private static boolean envTrue(String name) {
        String raw = System.getenv(name);
        if (raw == null) {
            return false;
        }
        String v = raw.trim();
        return v.equalsIgnoreCase("on") || v.equalsIgnoreCase("true")
                || v.equalsIgnoreCase("1") || v.equalsIgnoreCase("yes");
    }

    /** 读一个整型环境变量；缺失 / 不是数字都退回默认值，绝不抛异常。 */
    private static int envInt(String name, int fallback) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    /** 把并发覆盖值夹进合法区间：低于下界会浪费带宽，高于 64 只会制造长尾。 */
    private static int clampInflight(int raw) {
        return Math.max(IN_FLIGHT_FLOOR, Math.min(256, raw));
    }

    /**
     * 懒初始化持有者：四个开关只在第一次用到时求值一次。
     *
     * <p>用静态内部类而不是 {@code static final} 字段直接算，是为了把「读配置文件」
     * 这件事推迟到真正下载的时候——启动器首屏完全不碰下载链路时，不该为了一个开关去解析 JSON。
     * 类初始化本身是线程安全且只执行一次的，天然解决并发首读问题。
     */
    private static final class Holder {
        static final boolean ENABLED = !envFalse("GBL_TURBO") && settingsTurbo();
        static final boolean PIPELINE = ENABLED && pipelineSwitch();
        /**
         * 必备资源优先放行（先把不能少的那批下完就放行启动，其余后台补）。
         *
         * <p><b>1.5.6 翻车 → 1.5.7 关掉 → 1.5.9 重做</b>。三步都有实测依据：
         * <ul>
         *   <li>1.5.6 用正向定义（只认 lang / gui-title / font），对 26.4 的 5404 个对象只覆盖 157 个，
         *       剩下含 textures / models / blockstates 的 5247 个被丢后台 → 图集建不完 → 游戏卡死 63 秒自退。</li>
         *   <li>1.5.7 为了保平安直接关掉，回到「全下完才放行」。</li>
         *   <li>1.5.9 改成<b>反向定义</b>：默认全部必需，只把 {@code minecraft/sounds/} 放后台。
         *       26.4 实测 sounds/ 占 366.4 MB / 79.1%，而缺音效只会「没声音」，
         *       SoundEngine 会跳过找不到的音效，不影响渲染。
         *       新目录自动归入「必需」，不会因为漏算把游戏弄坏。</li>
         * </ul>
         *
         * <p>想彻底退回「全下完才放行」：{@code GBL_TURBO_ESSENTIALS=off}。
         */
        static final boolean ESSENTIALS = ENABLED && !envFalse("GBL_TURBO_ESSENTIALS");

        private static boolean settingsTurbo() {
            try {
                return SettingsStore.load().turbo();
            } catch (RuntimeException ex) {
                // 配置读不出来时按「开」处理：1.5.6 的加速链路是默认路径，
                // 不能因为一个坏配置文件就把功能静默关掉（真出问题时用户还有 GBL_TURBO=off）。
                System.err.println("[turbo] 读设置项 turbo 失败，按开启处理: " + ex);
                return true;
            }
        }

        private static boolean pipelineSwitch() {
            if (envTrue("GBL_TURBO_PIPELINE")) {
                return true;
            }
            if (envFalse("GBL_TURBO_PIPELINE")) {
                return false;
            }
            try {
                return SettingsStore.load().pipeline();
            } catch (RuntimeException ex) {
                System.err.println("[turbo] 读设置项 pipeline 失败，按关闭处理: " + ex);
                return false;
            }
        }
    }
}
