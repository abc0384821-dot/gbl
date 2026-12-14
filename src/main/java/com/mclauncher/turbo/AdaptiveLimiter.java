package com.mclauncher.turbo;

/**
 * AIMD 并发闸门：成功就慢慢加、失败就立刻缩，并且每次都经 {@link TurboBudget} 收紧。
 *
 * <p>为什么不用 {@code Semaphore}：{@code Semaphore} 的许可数是固定的，改并发要重新创建；
 * 而这里要的是「正在跑的 ≤ 动态上限」，上限每成功几次就 +1、每失败一次就砍一截，
 * 还有一条外部约束（jar / 库正在占用的配额）随时会把它压下去。
 * 用一小段 wait/notify 实现更直白，也不会有许可泄漏的问题。
 *
 * <p><b>1.5.9 从 {@code AssetEngine} 的内部类提出来独立成类</b>：一是为了能单测
 * （{@link com.mclauncher.TurboUnitTest} 要直接压它），二是因为它是整个 turbo 包
 * 唯一有并发状态的东西，独立出来更容易看清「谁能改它」。
 *
 * <p><b>1.5.7 的教训写在字段注释里</b>：这个闸门必须是**单层**的。
 * 1.5.6 是「对象级一个闸门 + 分段各自一个独立线程池」，两层互不知情，
 * 峰值冲到理论 2048 条连接，把 CDN 打到限流（p90 16~25 秒）。
 * 现在整文件与每个分段都从这里取号，{@code peak} 严格 ≤ 上限。
 */
public final class AdaptiveLimiter {
    /** 连续成功多少次才允许 +1（加性增的步长）。 */
    private static final int SUCCESS_PER_STEP = 2;

    /**
     * 上探判据：<b>总吞吐环比</b>，不是单连接速率。
     *
     * <p>实测教训：32 条时总吞吐 24MB/s ⇒ 单连接 750KB/s，看着「没余量」；可 180 条能到 28.8MB/s，
     * 链路明明还有 20%。perConn 在这条链路上没有区分力（32 条 750、180 条 160），
     * 只有「总吞吐随并发还在涨」才说明并发仍是瓶颈。perConn 降级为只观测（见 describe）。
     */
    private static final double GOODPUT_UP = 0.05;

    /**
     * 低于这个总吞吐（MB/s）一律不上探。
     *
     * <p>实测：限速桶在头两拍也会从 0 爬到 9.4，环比同样是「+几百%」，光看比值会把限速链路
     * 误判成「还能开」，结果 p95 冲到 43、把硬门禁顶穿。加一条绝对门槛——总吞吐还没到
     * 20MB/s（限速桶连 10 都到不了）就老实待在基线，不参与上探。
     */
    private static final double FAST_LINK_MBPS = 20.0;

    /** 环比落在 ±5% 里算「没涨」，累计到 3 拍就是平台。 */
    private static final double GOODPUT_FLAT = -0.05;

    /** 环比跌过 15% 且低于历史峰值 85% 才算真回落。 */
    private static final double GOODPUT_DROP = -0.15;
    private static final double PEAK_FLOOR = 0.85;

    /** 连续几拍没涨算平台。 */
    private static final int PLATEAU_HITS = 3;

    /** 平台/回落后的再探测冷却。 */
    private static final long PLATEAU_COOLDOWN_NANOS = 60L * 1_000_000_000L;

    /** 上探倍数与回落倍数。 */
    private static final double UP_FACTOR = 1.5;
    private static final double DOWN_FACTOR = 0.7;

    /**
     * 上限的硬边界：低于 8 会让资源链路退化成串行；高于 192 对单个出口只是加尾延迟。
     *
     * <p>192 不是拍的：1.5.9 用 180 条连接在直连链路跑到 28.8MB/s，而 32 条只有 24MB/s ——
     * 说明「多少条够用」是链路属性，得让它自己爬到 180 量级，限速时再自动收回 32。
     */
    private static final int HARD_MAX = 192;
    private static final int HARD_MIN = 8;


    /**
     * 判为「受限」后的上探冷却（60s）。
     *
     * <p>限速链路上 perConn 会围着 300KB/s 抖：跌下去 → 收回 → 单连接变快 → 又想上探，
     * 上限就会锯齿。既然「这条链路受限」是链路属性，记 60 秒比反复试探诚实。
     */

    private final int floor;
    private final int baseline;
    private int limit;
    private int active;
    private int successRun;

    /**
     * 动态上限：<b>32 只是限速链路的收敛点，不是全链路常数</b>。
     *
     * <p>1.6 T3 的直连实测暴露了硬顶 32 的问题：单连接 1.5MB/s、32 条只有 30MB/s，
     * 而出口能给 45MB/s —— 上限是被我们自己卡住的。所以这里让上限跟着实测吞吐走：
     * 已达上限且单连接还有余量就乘 1.5 上探（≤96），单连接掉到 300KB/s 以下就乘 0.7 回落（≥8）。
     * 空闲时绝不膨胀：上探的前提是「在途已达当前上限」，没活的时候一个窗口都不会触发。
     */
    private int ceiling;

    /** 上限的来由（诊断用）：baseline / probe-up / throttle-down。 */
    private String ceilingSource = "baseline";


    /** 上探冷却截止时刻（nanoTime）；0 = 没在冷却。 */
    private long cooldownUntil;

    /** 上一拍的窗口吞吐（MB/s），环比基数。 */
    private double lastGoodput;

    /** 本次运行历史最高窗口吞吐（MB/s），回落判据用。 */
    private double peakGoodput;

    /** 连续「没涨」的拍数。 */
    private int plateauHits;

    /** 连续「在涨」的拍数（单拍突发不算，限速桶头一拍也会假涨）。 */
    private int riseRun;

    /**
     * 是否允许「爬到平台」的上探。
     *
     * <p>默认<b>关</b>：在这条 CDN 上把并发从 32 开到 48，实测 3.97s → 5.57s（更慢），
     * 说明 32 条并不是瓶颈；而上探一旦误判，会顶穿 p95 ≤32 这条硬门禁（实测 43~47）。
     * 机制保留、单测覆盖，可用 {@code GBL_TURBO_PROBE=1} 打开做现场验证。
     */
    private final boolean probeEnabled;


    /** 最近 8 个窗口的「单连接 KB/s → 上限」轨迹，诊断用（看归因时不用再猜）。 */
    private final java.util.ArrayDeque<String> trace = new java.util.ArrayDeque<>();

    /**
     * @param floor    乘性减的下限：再糟也不低于它，否则一次网络抖动就能把并发打到 1，整批变串行
     * @param start    起步值（约等于常见稳态，别从最低点往上爬）
     * @param baseline 基线天花板（= 限速链路的收敛点，1.6 起可由吞吐上探/回落改写）
     */
    public AdaptiveLimiter(int floor, int start, int baseline) {
        this(floor, start, baseline, !"0".equals(System.getenv("GBL_TURBO_PROBE")));
    }

    /** 测试用：显式指定是否允许上探（默认制品走环境变量）。 */
    public AdaptiveLimiter(int floor, int start, int baseline, boolean probeEnabled) {
        this.probeEnabled = probeEnabled;
        this.floor = Math.max(1, floor);
        this.baseline = Math.max(this.floor, Math.max(1, baseline));
        this.ceiling = this.baseline;
        this.limit = Math.max(this.floor, Math.min(start, this.ceiling));
    }

    /**
     * 拿一个许可；中断时返回 true（调用方据此把当前对象按失败算）。
     *
     * <p>等待条件是 {@code active >= 有效上限}，而有效上限每次都重新按
     * {@link TurboBudget#resourceCeiling(int)} 计算——jar 一开始下载，这里会立刻收紧，
     * 新任务自动排队，已经在跑的不受影响（<b>绝不取消已发出的 GET</b>）。
     */
    public synchronized boolean acquireInterruptibly() {
        while (active >= effectiveLimit()) {
            try {
                wait(200L);   // 定期醒来重算上限：外部配额可能在这期间变化
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return true;
            }
        }
        active++;
        return false;
    }

    public synchronized void release() {
        active--;
        notifyAll();
    }

    /**
     * 一次成功：累积 {@value #SUCCESS_PER_STEP} 次后 +1（加性增）。
     *
     * <p>1.5.6 把步长从 8 收到 2：实测一次性失败（连接超时）会把并发砍掉 1/8，
     * 按原来 8 次/步 要再成功 40 多次才爬回原值，4200 个对象里这种「刚降完就开始爬」的
     * 时段占比很高，整体墙钟被拖慢 10% 以上。资源对象又小又快，成功样本足够密，
     * 收快步长不会造成震荡（失败仍然立刻乘性下降）。
     */
    public synchronized void onSuccess() {
        if (++successRun >= SUCCESS_PER_STEP && limit < ceiling) {
            limit = Math.min(ceiling, limit + 1);
            successRun = 0;
        }
    }

    /** 一次失败：立刻乘性减（砍 1/8，至少砍 1），并清零成功计数。 */
    public synchronized void onFailure() {
        successRun = 0;
        int cut = Math.max(1, limit / 8);
        limit = Math.max(floor, limit - cut);
    }

    /** 当前有效上限（诊断 / 单测用）。 */
    public synchronized int effectiveLimit() {
        return Math.max(1, Math.min(limit, TurboBudget.resourceCeiling(ceiling)));
    }

    /**
     * 用一个「窗口」的实测结果喂一次 AIMD：某一小段时间里 {@code concurrency} 条连接跑出了
     * {@code mbps} 的吞吐。
     *
     * <p>判据只有一条：<b>每连接 300 KB/s</b>。低于它说明当前并发对这个出口已经过量
     * （多出来的连接只是把带宽切碎），按一次失败做乘性减；否则按一次成功做加性增。
     * 这里不另立状态，直接委托 {@link #onSuccess()} / {@link #onFailure()}，
     * 保证「窗口喂进来的调整」与「单请求成功失败喂进来的调整」走的是同一套 AIMD——
     * 两套状态机并存，一定会出现一个往上爬、一个往下砍的拉锯。
     *
     * <p>为什么是 300 KB/s：1.5.x 实测单连接在正常线路上是 0.6~2 MB/s，被切碎后掉到
     * 100~200 KB/s。300 KB/s 正好落在两者之间，既不会把正常抖动当失败，也不会放过真正的过载。
     *
     * @param concurrency 这个窗口里同时在飞的连接数（≤0 时忽略，没样本就不该改闸门）
     * @param mbps        这个窗口的实测吞吐（MB/s，≤0 视为完全没进展，按失败算）
     */
    public synchronized void onWindow(int concurrency, double mbps) {
        if (concurrency <= 0) {
            return;
        }
        noteTrace(mbps);
        // 零字节拍不决策：安静（握手、任务没铺开）不是过载，也不是平台。
        if (mbps <= 0.0) {
            return;
        }
        double goodput = mbps;
        boolean atCeiling = concurrency >= Math.max(1, (int) Math.ceil(ceiling * 0.9));
        if (!atCeiling) {
            // 没顶到上限就谈不上「要不要上限更高」，但环比基数要跟上，否则下一拍比值是假的。
            lastGoodput = goodput;
            peakGoodput = Math.max(peakGoodput, goodput);
            return;
        }
        if (lastGoodput <= 0.0) {
            lastGoodput = goodput;
            peakGoodput = Math.max(peakGoodput, goodput);
            return;
        }
        double ratio = goodput / lastGoodput - 1.0;
        long now = System.nanoTime();
        boolean rising = probeEnabled && ratio >= GOODPUT_UP && goodput >= FAST_LINK_MBPS
                && now >= cooldownUntil;
        if (rising) {
            plateauHits = 0;
            // 连续两拍都在涨才算证据：限速桶头一拍也会「假涨」（窗口只有 200ms 时尤其明显）。
            if (++riseRun >= 2) {
                riseRun = 0;
                if (ceiling < HARD_MAX) {
                    ceiling = Math.min(HARD_MAX,
                            Math.max(ceiling + 1, (int) Math.round(ceiling * UP_FACTOR)));
                    ceilingSource = "probe-up";
                    limit = ceiling;      // 让调度面真的放开这一档
                    successRun = 0;
                }
            }
        } else if (ratio >= GOODPUT_FLAT) {
            riseRun = 0;
            // 涨不动了：连着 3 拍没涨就是平台，锁 60 秒再做一次探测，避免锯齿。
            if (++plateauHits >= PLATEAU_HITS) {
                ceilingSource = "plateau";
                cooldownUntil = now + PLATEAU_COOLDOWN_NANOS;
            }
        } else if (ratio < GOODPUT_DROP && goodput < peakGoodput * PEAK_FLOOR) {
            // 掉得比平台低 15% 以上才是真回落。
            riseRun = 0;
            onFailure();
            int next = (int) Math.round(ceiling * DOWN_FACTOR);
            next = Math.max(Math.max(HARD_MIN, floor), next);
            if (next < ceiling) {
                ceiling = next;
                ceilingSource = "throttle-down";
                cooldownUntil = now + PLATEAU_COOLDOWN_NANOS;
                if (limit > ceiling) {
                    limit = ceiling;
                    successRun = 0;
                }
            }
            plateauHits = 0;
        }
        lastGoodput = goodput;
        peakGoodput = Math.max(peakGoodput, goodput);
    }

    /** AIMD 自己算出的上限（不经预算收紧；单测看加性增 / 乘性减用）。 */
    public synchronized int aimdLimit() {
        return limit;
    }

    /** 当前动态上限（吞吐驱动，8~96）。 */
    public synchronized int ceiling() {
        return ceiling;
    }

    /** 当前上限的来由：baseline / probe-up / throttle-down。 */
    public synchronized String ceilingSource() {
        return ceilingSource;
    }

    /** 最近几个窗口的「单连接 KB/s→上限」轨迹（诊断串里用）。 */
    public synchronized String trace() {
        return String.join(" ", trace);
    }

    /** 记一格轨迹（最多 8 格，够了；再多日志里也看不出来）。 */
    private void noteTrace(double mbps) {
        trace.addLast(String.format(java.util.Locale.ROOT, "%.1f>%d", mbps, ceiling));
        while (trace.size() > 8) {
            trace.removeFirst();
        }
    }

    /** 构造时给的基线天花板（诊断用，便于看出「探了几倍」）。 */
    public int baselineCeiling() {
        return baseline;
    }

    /** 当前在途数（诊断用）。 */
    public synchronized int active() {
        return active;
    }
}
