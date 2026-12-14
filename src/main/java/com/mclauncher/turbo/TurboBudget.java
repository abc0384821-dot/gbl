package com.mclauncher.turbo;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 跨链路共享的并发配额（1.6：从「估算」改成<b>真计数</b>）。
 *
 * <p><b>为什么需要它：</b>一次「装好并启动」同时有几条链路在抢同一个出口——
 * 客户端 jar（分段续传）、依赖库、资源对象、整合包文件、Java 安装包。每条各自都「合理」，
 * 加起来却能把家用路由器的 NAT 会话表、运营商的小包处理、CDN 的每 IP 限速任何一个顶爆，
 * 然后大家一起变慢，而每一路都以为是对方的问题。
 *
 * <p><b>1.6 的做法：</b>{@link TurboScheduler#acquire} 每拿一个名额都要先在这里
 * {@link #reserve(TurboScheduler.Lane)} 记一笔，还的时候 {@link #release(TurboScheduler.Lane)} 销账。
 * 于是 {@code jarActive()}/{@code libActive()} 这些「折算出来的估计值」全部变成真数，
 * 不再需要读 {@code GameDownloader.MAX_ACTIVE × SEGMENTS} 猜在途——
 * 猜不准的时候（分段是边算边发的）配额会算错，算错就会把资源链路压死或者放开到限流。
 *
 * <p><b>为什么要按车道记账：</b>总量是一个数（32），但「谁在用这 32 条」必须能分开看：
 * jar 一开跑就该看到 JAR 车道的数字涨、ASSET 的数字被压下去。否则下一次现场问题
 * 又只能靠猜「大概是整合包那批把带宽吃了」。
 *
 * <p><b>配额怎么折算（{@link #resourceCeiling(int, int)}）：</b>权重给出<b>保底份额</b>
 * （JAR 4 / LIB 2 / MOD 2 / WORLD 2 / JAVA 1 / ASSET 1，合计 12），空闲时允许<b>借用</b>
 * 别人没用完的那部分。也就是说：只有资源在跑时它能用满 32（这是 1.5.x 实测的吞吐平台），
 * 而 jar 与资源同时跑时，资源至少还能拿到自己那 1/12，绝不会被饿死。
 */
public final class TurboBudget {

    /**
     * 全局在途连接上限的<b>基线</b>（所有车道之和）：32 是限速链路的实测吞吐平台，
     * 也是单出口的默认收敛点。
     *
     * <p>1.6 T3 起它不是死的：直连链路上单连接还有余量时，{@link AdaptiveLimiter} 会把
     * 「上限」乘 1.5 上探（≤96），{@link TurboScheduler} 每一拍把这里的天花板同步过去
     * （{@link #setCap(int)}）。所以常量只表示「起点」，实际值看 {@link #cap()}。
     */
    public static final int TOTAL_CONNECTION_CAP = 32;

    /** 动态天花板（TOTAL_CONNECTION_CAP 起，上探到 ≤96）。 */
    private static final java.util.concurrent.atomic.AtomicInteger CAP =
            new java.util.concurrent.atomic.AtomicInteger(TOTAL_CONNECTION_CAP);

    /** 所有车道权重之和（用于把总量按权重折成保底份额）。 */
    private static final int TOTAL_WEIGHT = totalWeight();

    /** 每条车道的真在途数。 */
    private static final Map<TurboScheduler.Lane, AtomicInteger> LANES =
            new EnumMap<>(TurboScheduler.Lane.class);

    static {
        for (TurboScheduler.Lane lane : TurboScheduler.Lane.values()) {
            LANES.put(lane, new AtomicInteger());
        }
    }

    /** 全局在途总数（各车道之和，写入路径只用 CAS 增减这一份，读路径直接 get）。 */
    private static final AtomicInteger TOTAL = new AtomicInteger();

    /**
     * 补库阶段的外部提示（旧 API 兼容）：调用方<b>还没</b>逐个持票时，用它先告诉预算
     * 「库这条链路会占多少条」。1.6 起 {@link #libActive()} 优先用真计数，这个值只作兜底。
     */
    private static final AtomicInteger LIB_HINT = new AtomicInteger();

    private TurboBudget() {
        // 静态工具类
    }

    private static int totalWeight() {
        int sum = 0;
        for (TurboScheduler.Lane lane : TurboScheduler.Lane.values()) {
            sum += lane.weight();
        }
        return Math.max(1, sum);
    }

    // ------------------------------------------------------------------ 真计数

    /** 当前全局天花板（默认 {@link #TOTAL_CONNECTION_CAP}，吞吐有余量时上探）。 */
    public static int cap() {
        return Math.max(1, CAP.get());
    }

    /**
     * 同步全局天花板（由 {@link TurboScheduler} 的采样线程按 AIMD 上限写）。
     *
     * <p>钳在 [4, 192]：4 是「连 jar 都要能往前挪」的底线，192 是单出口再加只会加尾延迟的上限（1.5.9 用 180 条在快链路跑满）。
     */
    public static void setCap(int ceiling) {
        CAP.set(Math.max(4, Math.min(192, ceiling)));
    }

    /** 某条车道当前的真实在途数。 */
    public static int inFlight(TurboScheduler.Lane lane) {
        if (lane == null) {
            return 0;
        }
        AtomicInteger counter = LANES.get(lane);
        return counter == null ? 0 : Math.max(0, counter.get());
    }

    /** 全部车道加起来的真实在途数。 */
    public static int totalInFlight() {
        return Math.max(0, TOTAL.get());
    }

    /**
     * 占一个名额。
     *
     * @return 成功时返回该车道占完之后的在途数（≥1）；总量已到
     *         {@link #TOTAL_CONNECTION_CAP} 时返回 <b>-1</b>（调用方等一拍再来）。
     */
    public static int reserve(TurboScheduler.Lane lane) {
        if (lane == null) {
            return -1;
        }
        for (;;) {
            int total = TOTAL.get();
            if (total >= cap()) {
                return -1;
            }
            if (TOTAL.compareAndSet(total, total + 1)) {
                return LANES.get(lane).incrementAndGet();
            }
        }
    }

    /** 还一个名额（与 {@link #reserve} 严格配对；车道计数不会掉到 0 以下）。 */
    public static void release(TurboScheduler.Lane lane) {
        if (lane == null) {
            return;
        }
        AtomicInteger counter = LANES.get(lane);
        if (counter != null && counter.get() > 0) {
            counter.decrementAndGet();
        }
        for (;;) {
            int total = TOTAL.get();
            if (total <= 0) {
                return;
            }
            if (TOTAL.compareAndSet(total, total - 1)) {
                return;
            }
        }
    }

    /** 这条车道按权重该分到的保底份额（至少 1）。 */
    public static int shareOf(TurboScheduler.Lane lane) {
        if (lane == null) {
            return 1;
        }
        return Math.max(1, (int) Math.round(
                cap() * (double) lane.weight() / TOTAL_WEIGHT));
    }

    /**
     * 这条车道此刻允许的在途上界：{@code min(aimdUpper, max(保底份额, 借来的空位))}。
     *
     * <p>「借来的空位」= 总量上限减去<b>其它</b>车道已占的名额。所以独占时能用满 32，
     * 与 jar 同时跑时至少保住自己的份额，两边都不会被饿死。
     *
     * @param weight    车道权重（{@link TurboScheduler.Lane#weight()}）
     * @param aimdUpper AIMD 自己算出的上界（通常就是 {@link AdaptiveLimiter#aimdLimit()}）
     */
    public static int resourceCeiling(int weight, int aimdUpper) {
        int mine = byWeight(weight);
        int others = Math.max(0, totalInFlight() - mine);
        int share = Math.max(1, (int) Math.round(cap() * (double) Math.max(1, weight) / TOTAL_WEIGHT));
        int borrowed = cap() - others;
        int ceiling = Math.min(Math.max(1, aimdUpper), Math.max(share, borrowed));
        return Math.max(1, ceiling);
    }

    /**
     * 资源链路此刻允许的在途上界（老口径：jar + 库在跑时给资源让路）。
     *
     * <p>保留这个重载是因为 {@link AdaptiveLimiter#effectiveLimit()} 与
     * {@link TurboMetrics} 的快照都按「资源视角」读它；底层已换成真计数，
     * 公式与 1.5.x 一致：{@code min(上界, 总量 - jar - 库)}，下限 4 防止资源彻底停摆。
     */
    public static int resourceCeiling(int aimdUpper) {
        int jar = inFlight(TurboScheduler.Lane.JAR);
        int lib = Math.max(inFlight(TurboScheduler.Lane.LIB), LIB_HINT.get());
        int remaining = cap() - jar - lib;
        // 底线 4：jar + lib 顶满时资源仍然慢慢往前挪，而不是彻底饿死
        return Math.max(1, Math.min(Math.max(1, aimdUpper), Math.max(4, remaining)));
    }

    /** 资源链路此刻允许的在途上界（用默认 AIMD 上界）。 */
    public static int resourceCeiling() {
        return resourceCeiling(TurboConfig.IN_FLIGHT_CEIL);
    }

    // ------------------------------------------------------------------ 旧 API（保留语义）

    /** 进入补库阶段：告知库链路大约会占多少条并发（真计数还没起来时的兜底）。 */
    public static void setLibActive(int active) {
        LIB_HINT.set(Math.max(0, active));
    }

    /** 补库阶段结束，把提示值清零。 */
    public static void clearLibActive() {
        LIB_HINT.set(0);
    }

    /** 库链路当前占用的在途数（真计数优先，其次是提示值）。 */
    public static int libActive() {
        return Math.max(inFlight(TurboScheduler.Lane.LIB), LIB_HINT.get());
    }

    /** jar 链路当前占用的在途请求数（1.6 起是真计数，不再是估算）。 */
    public static int jarActive() {
        return inFlight(TurboScheduler.Lane.JAR);
    }

    /** 最近一次折算出的 jar 在途数（指标快照用；1.6 起就是真数，不再有「没算过」的 -1）。 */
    public static int lastJarActive() {
        return jarActive();
    }

    /** 按权重汇总在途数（同权重的车道算在一起：JAVA 与 ASSET 都是 1）。 */
    private static int byWeight(int weight) {
        int sum = 0;
        for (TurboScheduler.Lane lane : TurboScheduler.Lane.values()) {
            if (lane.weight() == weight) {
                sum += inFlight(lane);
            }
        }
        return sum;
    }
}
