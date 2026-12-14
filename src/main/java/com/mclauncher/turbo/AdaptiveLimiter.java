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

    /** 判「这是被限速的链路」的吞吐门槛（MB/s）。与 TurboConfig 的限速免疫区同一口径。 */
    private static final double LIMITED_MBPS = 10.0;
    /** 限速链路下的在途上限。p95 ≤32 这条硬门禁的直接依据。 */
    private static final int LIMITED_TARGET = 32;

    /**
     * 判限速的<b>并发前提</b>：只有并发真的铺开过（≥96 条）才谈得上「链路被限速」。
     *
     * <p>实测（bench-165，真二进制）：直连 32 条只有 5.2MB/s、190 条有 12.7MB/s；
     * 限速桶 9.7MB/s 则 190 条也只有 8.4MB/s。所以「吞吐低」本身不是证据——
     * 32 条的低吞吐在直连上也会出现（按吞吐判会把它误压到 32，实测全量慢 2.27 倍）；
     * 「并发铺开了仍然上不去」才是链路特征。
     */
    private static final int LIMITED_PROBE_CONCURRENCY = 96;

    /** 压到 32 之后的整窗复核间隔：不许把闸门永久焊死在 32。 */
    private static final long AUDIT_NANOS = 60_000_000_000L;
    /** 首次复核的宽限：短任务（十几秒）不该白等一分钟才拿到结论。 */
    private static final long AUDIT_GRACE_NANOS = 20_000_000_000L;

    /**
     * 起跑期不判链路的时间地板：跑够这么久才承认「低吞吐 + 高并发」是链路证据。
     *
     * <p>fast 期一拍只有 500ms、前 6s 每拍都决策，所以「连续两窗」在起跑期只等于 1s；
     * 而实测 0.3~1.3s 的窗吞吐只有 0.0~1.3MB/s（TLS / 首字节还没回来）、并发已经是 192 ——
     * 「低吞吐 + 高并发」在起跑期恒成立，直连会被误压到 32（实测慢 1.354 倍）。
     */
    private static final long LIMITED_EVIDENCE_NANOS = 6_000_000_000L;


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

    /** 上限的来由（诊断用）：baseline / probe-up / limited / plateau / throttle-down。 */
    private String ceilingSource = "baseline";


    /** 上探冷却截止时刻（nanoTime）；0 = 没在冷却。 */
    private long cooldownUntil;

    /** 下一次整窗复核的时刻（nanoTime）；0 = 没有排期。 */
    private long auditAt;

    /** 复核窗口是否已经放开（下一拍用它的吞吐结算）。 */
    private boolean auditLifted;

    /** 是否已经复核过一次（首次用 {@link #AUDIT_GRACE_NANOS}，之后用 {@link #AUDIT_NANOS}）。 */
    private boolean auditDone;

    /** 连续「并发铺开但吞吐不达标」的窗数：单窗不算链路证据（起跑第一窗必然偏低）。 */
    private int lowRun;

    /** 第一次真正进决策的 {@code onWindow} 时刻（{@code mbps<=0} 的早退不算）；0 = 还没开始。 */
    private long firstWindowAt;

    /**
     * 曾被限速判定压到 32 档（「限速链路」这个结论还没被复核推翻）。
     *
     * <p>作用是挡住平台 / 回落两条下降分支：32 已经是限速链路的收敛点，再按 ×0.7 砍到 22 只会更慢，
     * 而 p95 收益为零（32 本身已满足门禁），且砍下去就再也回不来。上探分支不受影响。
     */
    private boolean limitedPinned;

    /** 取时刻：生产用 {@link System#nanoTime()}，单测替换成可控时钟（不许为测试塞 sleep）。 */
    private java.util.function.LongSupplier clock = System::nanoTime;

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
        long now = clock.getAsLong();
        if (firstWindowAt == 0L) {
            firstWindowAt = now;
        }

        // ── 复核结算：上一拍把闸门整档放开过，看这一窗跑出了什么 ────────────────
        // 判据只有一条：并发铺开时还能不能跑到 LIMITED_MBPS。跨过去就是「限速已解除」。
        if (auditLifted) {
            auditLifted = false;
            auditDone = true;
            if (concurrency < LIMITED_PROBE_CONCURRENCY) {
                // 收尾期只剩个位数连接（实测 iff=4~6、goodput 0.3），这一窗证明不了任何事：
                // 保持原档位、不压回 32，60s 后再复核，避免「任务刚下完就被判成限速」。
                auditAt = now + AUDIT_NANOS;
                lastGoodput = goodput;
                peakGoodput = Math.max(peakGoodput, goodput);
                return;
            }
            if (goodput >= LIMITED_MBPS) {
                // 链路已经不是限速态：解除压档，交回常规 AIMD
                limitedPinned = false;
                auditAt = 0L;
                ceiling = Math.min(HARD_MAX, Math.max(ceiling, concurrency + 8));
                ceilingSource = "audit-up";
                limit = ceiling;
                successRun = 0;
            } else {
                // 还是上不去：继续压 32，下一轮 60s 后再复核
                ceiling = LIMITED_TARGET;
                ceilingSource = "limited";
                limitedPinned = true;
                if (limit > ceiling) {
                    limit = ceiling;
                    successRun = 0;
                }
                auditAt = now + AUDIT_NANOS;
            }
            lastGoodput = goodput;
            peakGoodput = Math.max(peakGoodput, goodput);
            return;
        }

        // ── 到点复核：把闸门整档放开一个窗口，直接看链路还行不行 ──────────────────
        // 不用「3 秒一探」的爬坡：9.7MB/s 的桶上试探恒判「还能涨」，下一拍又被限速分支撤销，
        // 结果是 32↔162 的锯齿，p95 门禁直接被锯齿顶穿。
        if (auditAt > 0L && now >= auditAt) {
            auditLifted = true;
            auditAt = 0L;
            ceiling = Math.min(HARD_MAX, Math.max(HARD_MAX / 2, (int) Math.round(ceiling * 4)));
            ceilingSource = "audit";
            limit = ceiling;
            successRun = 0;
            lastGoodput = goodput;
            peakGoodput = Math.max(peakGoodput, goodput);
            return;
        }

        // ── 限速判定先于「顶到上限」：链路特征是链路属性，与自身吃没吃满无关 ──────
        // essentials 只有 173 个对象、并发峰值 167 < cap*0.9，放在 atCeiling 之后就会被提前
        // return 挡掉，一次都不收敛（1.6.5 首版 essentials p95 168 就是这么来的）。
        if (goodput < LIMITED_MBPS && concurrency >= LIMITED_PROBE_CONCURRENCY) {
            // 起跑期不判链路：fast 期一拍只有 500ms、前 6s 每拍都决策，两窗=1s，
            // 那时 TLS/首字节还没回来（实测 0.3~1.3s 的窗只有 0.0~1.3MB/s、并发已 192），
            // 「低吞吐 + 高并发」在起跑期恒成立 —— 直连会被误压到 32（实测慢 1.354 倍）。
            if (now - firstWindowAt < LIMITED_EVIDENCE_NANOS) {
                lowRun = 0;
                lastGoodput = goodput;
                peakGoodput = Math.max(peakGoodput, goodput);
                return;
            }
            // 单窗不算证据：起跑第一窗吞吐必然偏低（连接刚铺开、桶刚起转），直连实测会因此
            // 被误压到 32；而 32 档直连只有 9.3MB/s < 10，自证不了恢复，只能干等 20s 复核
            // （实测白丢 21.6s，整轮慢 1.70 倍）。连续两窗才判链路。
            if (++lowRun < 2) {
                lastGoodput = goodput;
                peakGoodput = Math.max(peakGoodput, goodput);
                return;
            }
            riseRun = 0;
            plateauHits = 0;
            if (ceiling != LIMITED_TARGET) {
                // 一步收敛到 32，不做 ×0.7 阶梯：限速桶 9.x MB/s 就是硬上限
                ceiling = LIMITED_TARGET;
                ceilingSource = "limited";
                if (limit > ceiling) {
                    limit = ceiling;
                    successRun = 0;
                }
                auditAt = now + (auditDone ? AUDIT_NANOS : AUDIT_GRACE_NANOS);
            }
            limitedPinned = true;
            lastGoodput = goodput;
            peakGoodput = Math.max(peakGoodput, goodput);
            return;
        } else {
            lowRun = 0;
        }

        boolean atCeiling = concurrency >= Math.ceil(effectiveLimit() * 0.9);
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
        } else if (!limitedPinned && ratio >= GOODPUT_FLAT) {
            riseRun = 0;
            // 涨不动了：连着 3 拍没涨就是平台，锁 60 秒再做一次探测，避免锯齿。
            if (++plateauHits >= PLATEAU_HITS) {
                ceilingSource = "plateau";
                cooldownUntil = now + PLATEAU_COOLDOWN_NANOS;
            }
        } else if (!limitedPinned && ratio < GOODPUT_DROP && goodput < peakGoodput * PEAK_FLOOR) {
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

    /** 当前上限的来由：baseline / probe-up / limited / audit / audit-up / plateau / throttle-down。 */
    public synchronized String ceilingSource() {
        return ceilingSource;
    }

    /** 下一次整窗复核的时刻（nanoTime，0=无排期；单测用来核对 20s/60s 的排期差）。 */
    public synchronized long auditAtNanos() {
        return auditAt;
    }

    /**
     * 单测用：替换取时刻来源，让「3 秒后试探」可以被虚拟推进。
     *
     * <p>生产路径不使用它（默认 {@link System#nanoTime()}）；有了它，单测不必 sleep 3 秒。
     */
    public synchronized void setClockForTests(java.util.function.LongSupplier supplier) {
        if (supplier != null) {
            clock = supplier;
        }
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
