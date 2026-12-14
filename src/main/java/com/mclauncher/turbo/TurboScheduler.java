package com.mclauncher.turbo;

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 1.6 全仓<b>唯一</b>的下载执行面：一个进程一个池、一个闸门、一份在途计数。
 *
 * <p><b>为什么全仓只能有一个池（P0-5）：</b>1.5.x 落地的是「每条链路一个池」——jar 一个
 * （{@code MAX_ACTIVE × SEGMENTS}）、库一个（12）、资源两个（对象池 + 分段池）、内容下载一个（8）、
 * 元数据竞速一个（8）、整合包文件一个（32，出海降 6），再加 {@code HttpClient} 自建的线程池。
 * 这些池各自都「合理」，但<b>没有任何一处能看到全仓真在途连接数</b>：
 * 每条链路都以为自己是唯一的用户，于是 NAT 会话表、CDN 每 IP 限速、运营商小包处理
 * 谁先到瓶颈就把所有人一起拖慢，而每一路都指着别人的日志说「不是我」。
 * 多池结构下「全仓在途 p95 ≤ 32」这条 P0 承诺<b>无法归口验证</b>——你永远不知道峰值是
 * 各池之和的哪一刻。所以这里并成一个：{@link #inFlight()} / {@link #p95InFlight()} 就是这个
 * 进程真实同时在飞的下载任务数，一个数说了算。
 *
 * <p><b>车道：</b>{@link Lane} 只表达两件事——<b>排队优先级</b>（权重大的先出队：jar 4 &gt;
 * 库/整合包/世界 2 &gt; java/资源 1，同权重按入队序，不会饿死后进的车道）与
 * <b>配额折算时的权重</b>（{@link TurboBudget#resourceCeiling(int, int)}）。
 *
 * <p><b>线程数为什么是 8~160：</b>8 是常态并发（够把在途的短任务铺开），上限由闸门给（基线 32，
 * 直连有余量时上探到 ≤192），线程数取 256 是为了「192 个名额 + 嵌套父任务」都有人干活。
 * 注意 {@link PriorityBlockingQueue}
 * 是无界的，{@code ThreadPoolExecutor} 在这种队列下<b>永不越过 corePoolSize</b>，
 * 所以这里用 {@link GrowQueue} 在「有活可干且线程还没满」时显式拒绝入队，
 * 逼 TPE 走 {@code addWorker} 把线程扩上去；扩容失败时由 {@link ForceQueue} 兜底入队，绝不丢任务。
 *
 * <p><b>闸门是单层的：</b>{@link #acquire(Lane)} 先向 {@link TurboBudget} 占一个**真计数**名额
 * （总量 ≤ {@link TurboBudget#TOTAL_CONNECTION_CAP}），再向<b>单例</b>
 * {@link AdaptiveLimiter} 取许可；上限每次都会重算为
 * {@code TurboBudget.resourceCeiling(weight, limiter.aimdLimit())}，所以 jar 一开跑，
 * 小对象的并发立刻被压下来，绝不放行到无上限（1.5.6 峰值 2048 条连接的教训）。
 *
 * <p><b>goodput 只统计「已上报的字节」：</b>由调用方在落盘后调 {@link #noteBytes(long)}，
 * 每 {@value #TICK_MS}ms 采一次算 EWMA。宁可少报，也不拿「请求数 × 猜测大小」编一个漂亮数字。
 */
public final class TurboScheduler {

    /** 车道：权重只用于排队优先级与配额折算，不代表固定线程数。 */
    public enum Lane {
        /** 游戏资源对象（几 KB 的小文件，数量最多、单个最便宜）。 */
        ASSET(1),
        /** 依赖库（Maven 构件，1~23MB）。 */
        LIB(2),
        /** 客户端 jar（分段续传，最贵，优先级最高）。 */
        JAR(4),
        /** JRE 安装包与探测（只在补 Java 时出现）。 */
        JAVA(1),
        /** 整合包 / 内容文件（走 FileFetch 的那批）。 */
        MOD(2),
        /** 世界存档（少量、单体大）。 */
        WORLD(2);

        private final int weight;

        Lane(int weight) {
            this.weight = weight;
        }

        /** 权重：越大越先出队，也越多分到配额。 */
        public int weight() {
            return weight;
        }
    }

    /** 常态线程数：队列里有活就先把这一层铺满。 */
    private static final int CORE_THREADS = 8;

    /**
     * 线程上限：<b>不是</b>在途上限。
     *
     * <p>线程与连接必须分开数：一个「父任务」等自己的分段子任务时会<b>占着一条线程干等</b>
     * （{@code latch.await} / {@code future.get}，这部分逻辑本批不允许改），
     * 如果线程数等于在途名额，父任务就能把名额和线程一起锁死。所以线程给到
     * {@value #MAX_THREADS}（= 上限 192 + 嵌套父任务的余量），真正限制「同时在飞的连接」的
     * 是 {@link AdaptiveLimiter#ceiling()} 折出来的名额（基线 32，直连有余量时上探到 ≤96）。
     * 线程数必须大于上限，否则上探到 96 时会卡在「有 96 个名额却没有线程干活」。
     */
    private static final int MAX_THREADS = 256;

    private static final long KEEP_ALIVE_SECONDS = 60L;

    /** 吞吐采样周期（起搏周期；稳态下每 4 拍评估一次 = 2s）。 */
    private static final long TICK_MS = 500L;

    /** 稳态评估间隔 = 4 拍。 */
    private static final int STEADY_TICKS = 4;

    /** 快速探测期长度：进程启动后这段时间用 500ms 窗口（短任务也来得及爬档）。 */
    private static final long FAST_PROBE_NANOS = 6L * 1_000_000_000L;

    /** 快速探测期的窗口长度。 */
    private static final long FAST_WINDOW_NANOS = 500L * 1_000_000L;

    /** 稳态窗口长度（2s）。 */
    private static final long STEADY_WINDOW_NANOS = 2_000L * 1_000_000L;

    /** p95 环形样本容量。 */
    private static final int P95_WINDOW = 256;

    /** 预算满时的重试间隔：不忙等，也不让人等超过一拍。 */
    private static final long RETRY_MS = 25L;

    /** 入队序号：同权重按 FCFS，避免后进车道的任务永远排不上。 */
    private static final AtomicLong SEQ = new AtomicLong();

    /** 真实在途任务数（acquire 成功 +1，Ticket 关闭 -1）。 */
    private static final AtomicInteger IN_FLIGHT = new AtomicInteger();

    /** p95 环形样本（只存 >0 的样本，写满后覆盖最老的）。 */
    private static final int[] SAMPLES = new int[P95_WINDOW];
    private static final AtomicInteger SAMPLE_NEXT = new AtomicInteger();
    private static final AtomicInteger SAMPLE_SIZE = new AtomicInteger();

    /** 已上报的完成字节数（goodput 分子）。 */
    private static final AtomicLong BYTES = new AtomicLong();

    /** 进程内起搏起点与拍数（快速探测期的判据）。 */
    private static volatile long BOOT_NANOS = System.nanoTime();
    private static final AtomicInteger TICKS = new AtomicInteger();

    /** 上一次 tick 采到的字节数与时刻。 */
    private static final AtomicLong LAST_BYTES = new AtomicLong();
    private static final AtomicLong LAST_TICK_NANOS = new AtomicLong();

    /** 当前吞吐（MB/s，EWMA 平滑；volatile 供只读快照）。 */
    private static volatile double goodputMBps;

    /** 阶段标记：jar 阶段在跑时，{@link #describe()} 与配额折算都能看到。 */
    private static final AtomicInteger JAR_PHASE = new AtomicInteger();

    /** 单例闸门（AIMD + 外部配额收紧）。 */
    private static final AdaptiveLimiter LIMITER = new AdaptiveLimiter(
            TurboConfig.IN_FLIGHT_FLOOR, TurboConfig.IN_FLIGHT_START, TurboConfig.IN_FLIGHT_CEIL);

    private static final GrowQueue QUEUE = new GrowQueue();

    private static final ThreadPoolExecutor POOL;

    /** 吞吐采样线程：只算数，绝不参与调度决策。 */
    private static final ScheduledExecutorService TICK;

    static {
        POOL = new ThreadPoolExecutor(CORE_THREADS, MAX_THREADS, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                QUEUE, runnable -> {
                    Thread thread = new Thread(runnable, "gbl-turbo-work");
                    thread.setDaemon(true);   // 下载线程绝不能拦住 JVM 退出
                    return thread;
                }, new ForceQueue());
        QUEUE.bind(POOL);
        POOL.prestartAllCoreThreads();

        LAST_TICK_NANOS.set(System.nanoTime());
        BOOT_NANOS = System.nanoTime();
        TICK = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "gbl-turbo-tick");
            thread.setDaemon(true);
            return thread;
        });
        // 固定 500ms 起搏：前 6 秒按 500ms 窗口评估（快速探测期），之后每 4 拍（2s）评估一次。
        // 为什么不能整段都用 2s：一个 4s 的资源任务只够两拍，按「连续 2 个窗口」要 4s 才爬第一档，
        // 短任务永远爬不上去（实测 essentials 直连 -19% 就是卡在这）。
        TICK.scheduleAtFixedRate(TurboScheduler::tick, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    private TurboScheduler() {
        // 静态工具类
    }

    // ------------------------------------------------------------------ 提交

    /** 把一个任务丢进某条车道（不关心结果；异常打日志，绝不静默吞）。 */
    public static void execute(Lane lane, Runnable task) {
        if (task == null) {
            return;
        }
        submit(lane, () -> {
            try {
                task.run();
            } catch (RuntimeException | Error ex) {
                System.err.println("[turbo] " + lane + " 车道任务异常: " + ex);
                throw ex;
            }
            return null;
        });
    }

    /**
     * 提交一个可返回值的任务：出队顺序按车道权重，执行本身<b>不占名额</b>。
     *
     * <p><b>为什么不在这里占名额（1.6 的关键取舍）：</b>「分段下载」是嵌套的——
     * 一个文件任务（父）会提交 N 个分段任务（子）再等它们。如果父任务自己攥着一个名额，
     * 那么当 32 个父任务同时进入分段（整合包批量导入时非常容易发生）就会死锁：
     * 名额全在父任务手里，子任务一个都拿不到。所以名额只发给<b>真正发请求的那段代码</b>
     * （{@code FileFetch.fetchSegment} / {@code LibFetcher.copyInto} /
     * {@code GameDownloader.copyInto}），父任务只借线程、不占名额。
     *
     * <p>提交永远只入队、不阻塞：调用方常常握着 {@code DownloadCenter} /
     * {@code GameDownloader} 的实例锁（{@code pump()} 是 synchronized），在锁里阻塞必死。
     */
    public static <T> Future<T> submit(Lane lane, Callable<T> task) {
        if (task == null) {
            throw new IllegalArgumentException("task 不能为 null");
        }
        Lane target = lane == null ? Lane.ASSET : lane;
        PrioTask<T> prio = new PrioTask<>(task, target.weight(), target);
        POOL.execute(prio);
        return prio;
    }

    /**
     * 只借线程、<b>不占名额</b>：给 {@code HttpClient} 的异步回调这类「不算一条下载连接」的活。
     *
     * <p>为什么必须不占名额：竞速 / 分段的完成回调如果也要取许可，就会出现
     * 「32 个任务各占一个名额、全员等回调，回调又排队等名额」的死锁。
     * 包内可见——只有 {@link TurboNet#executor()} 用它，不对外暴露。
     */
    static void dispatch(Runnable task) {
        execute(Lane.ASSET, task);
    }

    /** 提交并等到完成；失败抛运行时异常（中断先复位再抛）。 */
    public static void runBlocking(Lane lane, Runnable task) {
        Future<?> future = submit(lane, () -> {
            task.run();
            return null;
        });
        try {
            future.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new CancellationException("等待 " + lane + " 车道任务时被中断");
        } catch (java.util.concurrent.ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause.toString(), cause);
        }
    }

    // ------------------------------------------------------------------ 闸门

    /** 一个在途名额。{@link #close()} 幂等：重复关闭不会多还一个名额。 */
    public static final class Ticket implements AutoCloseable {
        private final Lane lane;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Ticket(Lane lane) {
            this.lane = lane;
        }

        /** 这个名额属于哪条车道。 */
        public Lane lane() {
            return lane;
        }

        /** 名额是否已经还回去了（重复 close 是空操作）。 */
        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public void close() {
            release(this);
        }

        @Override
        public String toString() {
            return "Ticket(" + lane + (closed.get() ? ",closed" : ",open") + ")";
        }
    }

    /**
     * 取一个在途名额：可阻塞、可中断。
     *
     * <p>两道门都要过：先向 {@link TurboBudget} 占一个真计数名额（总量 ≤32，按车道记账），
     * 再向单例 {@link AdaptiveLimiter} 取许可（AIMD + 大文件让路）。任一道没过就等
     * {@value #RETRY_MS}ms 重试——不忙等，也绝不放行超额。
     *
     * <p>中断时还掉已占的名额、复位中断位，抛 {@link CancellationException}（签名不带
     * {@code throws}，调用方按「任务被取消」处理即可，绝不当成功）。
     */
    public static Ticket acquire(Lane lane) {
        Lane target = lane == null ? Lane.ASSET : lane;
        for (;;) {
            int aimd = LIMITER.aimdLimit();
            int ceiling = TurboBudget.resourceCeiling(target.weight(), aimd);
            if (TurboBudget.inFlight(target) < ceiling && TurboBudget.reserve(target) >= 0) {
                if (LIMITER.acquireInterruptibly()) {
                    // 被中断：把刚占的名额还回去，保持账平
                    TurboBudget.release(target);
                    Thread.currentThread().interrupt();
                    throw new CancellationException("等待 " + target + " 车道许可时被中断");
                }
                int now = IN_FLIGHT.incrementAndGet();
                noteSample(now);
                return new Ticket(target);
            }
            try {
                Thread.sleep(RETRY_MS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CancellationException("等待 " + target + " 车道名额时被中断");
            }
        }
    }

    /** 还一个名额。与 {@link Ticket#close()} 是同一条路：谁先到谁还，后到的空操作（幂等）。 */
    public static void release(Ticket ticket) {
        if (ticket == null || !ticket.closed.compareAndSet(false, true)) {
            return;
        }
        int now = IN_FLIGHT.decrementAndGet();
        noteSample(Math.max(0, now));
        TurboBudget.release(ticket.lane);
        LIMITER.release();
    }

    /** 当前真实在途任务数（诊断 / 单测）。 */
    public static int inFlight() {
        return Math.max(0, IN_FLIGHT.get());
    }

    /** 最近 {@value #P95_WINDOW} 个在途样本的 P95（样本不足时按已有样本算，空样本给 0）。 */
    public static int p95InFlight() {
        int size = Math.min(SAMPLE_SIZE.get(), P95_WINDOW);
        if (size <= 0) {
            return 0;
        }
        int[] copy = new int[size];
        int next = SAMPLE_NEXT.get();
        for (int i = 0; i < size; i++) {
            copy[i] = SAMPLES[(next - size + i + P95_WINDOW * 2) % P95_WINDOW];
        }
        java.util.Arrays.sort(copy);
        int idx = (int) Math.ceil(0.95 * size) - 1;
        return copy[Math.max(0, Math.min(size - 1, idx))];
    }

    /** 当前吞吐（MB/s，2 秒一采的 EWMA；没上报字节时诚实返回 0）。 */
    public static double goodputMBps() {
        return goodputMBps;
    }

    /** 上报「已落盘的字节数」：只给吞吐估算用，不影响任何决策。 */
    public static void noteBytes(long bytes) {
        if (bytes > 0) {
            BYTES.addAndGet(bytes);
        }
    }

    /**
     * 上报一次请求的结果（成功读完 / 失败），转给单例 {@link AdaptiveLimiter}。
     *
     * <p>1.6 起「并发该多大」主要由<b>实测吞吐</b>决定（{@link ThroughputMeter} 喂
     * {@link AdaptiveLimiter#onWindow(int, double)}）；这条按请求成败计的反馈保留，
     * 用来在**失败**（超时 / 5xx / sha1 不符）时立刻收窄——那是吞吐窗口看不到的信号：
     * 请求都还在飞、窗口里一个字节都没完成，恰恰是最该退的时候。
     */
    public static void noteOutcome(boolean ok) {
        if (ok) {
            LIMITER.onSuccess();
        } else {
            LIMITER.onFailure();
        }
    }

    /** 当前 AIMD 上限（诊断 / 基准用）。 */
    public static int aimdLimit() {
        return LIMITER.aimdLimit();
    }

    /** 进入 jar 阶段（大文件优先、配额折算要把资源压下去）。 */
    public static void begin(Lane lane) {
        if (lane == Lane.JAR) {
            JAR_PHASE.incrementAndGet();
        }
    }

    /** 退出 jar 阶段。 */
    public static void end() {
        if (JAR_PHASE.get() > 0) {
            JAR_PHASE.decrementAndGet();
        }
    }

    /**
     * 一句话快照：车道在途 / 在途 p95 / 吞吐 / 天花板，诊断包与日志都用它。
     *
     * <p>{@code ceil} 是<b>此刻生效</b>的动态天花板（不是构造时常量），{@code ceilSrc} 说明它是
     * 怎么来的：{@code baseline}（32 起点）/ {@code probe-up}（单连接有余量，乘 1.5 上探）/
     * {@code throttle-down}（单连接 &lt;300KB/s，乘 0.7 回落）。看日志就能归因「这次为什么开到 48」。
     */
    public static String describe() {
        double mbps = goodputMBps;
        return String.format(java.util.Locale.ROOT,
                "turbo lane=%s ceil=%d ceilSrc=%s base=%d inFlight=%d p95=%d "
                        + "goodput=%.2fMB/s perConn=%.0fKB/s aimd=%d jarPhase=%s trace=[%s]",
                laneSummary(), LIMITER.ceiling(), LIMITER.ceilingSource(),
                LIMITER.baselineCeiling(), inFlight(), p95InFlight(), mbps,
                ThroughputMeter.perConnKBps(), LIMITER.aimdLimit(),
                JAR_PHASE.get() > 0 ? "on" : "off", LIMITER.trace());
    }

    // ------------------------------------------------------------------ 内部

    /** 每条车道的在途数，形如 {@code ASSET=0,LIB=0,JAR=0,...}。 */
    private static String laneSummary() {
        StringBuilder sb = new StringBuilder();
        for (Lane lane : Lane.values()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(lane.name()).append('=').append(TurboBudget.inFlight(lane));
        }
        return sb.toString();
    }

    /** 记一个在途样本：定长环，写满覆盖最老。 */
    private static void noteSample(int value) {
        int slot = SAMPLE_NEXT.getAndIncrement() % P95_WINDOW;
        SAMPLES[slot] = Math.max(0, value);
        if (SAMPLE_SIZE.get() < P95_WINDOW) {
            SAMPLE_SIZE.incrementAndGet();
        }
    }

    /**
     * 每 2 秒一拍，做三件事（顺序固定）：
     * <ol>
     *   <li>刷新 p95 环：把「这一刻的在途数」也记一个样本，窗口才不会只在任务进出时更新；</li>
     *   <li>把最近 2 秒的实测吞吐并进 {@link ThroughputMeter} 的 EWMA；</li>
     *   <li>用「在途数 + 实测吞吐」喂一次 AIMD（{@link AdaptiveLimiter#onWindow}）——
     *       1.6 的并发决策就发生在这里，而不是靠单个请求的成败。</li>
     * </ol>
     */
    private static void tick() {
        try {
            int now = inFlight();
            noteSample(now);

            long nowNanos = System.nanoTime();
            boolean fast = nowNanos - BOOT_NANOS < FAST_PROBE_NANOS;
            int nth = TICKS.incrementAndGet();
            if (!fast && nth % STEADY_TICKS != 0) {
                return;   // 稳态：只采在途样本，每 4 拍（2s）才做一次决策
            }

            ThroughputMeter.sample();
            long bytes = BYTES.get();
            long lastBytes = LAST_BYTES.getAndSet(bytes);
            long lastAt = LAST_TICK_NANOS.getAndSet(nowNanos);
            long elapsedNs = nowNanos - lastAt;
            if (elapsedNs > 0L && bytes >= lastBytes) {
                double mbps = (bytes - lastBytes) / (elapsedNs / 1_000_000_000.0) / (1024.0 * 1024.0);
                double prev = goodputMBps;
                goodputMBps = prev <= 0.0 ? mbps : prev * 0.5 + mbps * 0.5;
            }
            // 快速探测期用 500ms 窗口：4 秒的任务只有 8 拍，用 2s 窗口根本爬不上第二档。
            LIMITER.onWindow(Math.max(1, now),
                    ThroughputMeter.windowMBps(fast ? FAST_WINDOW_NANOS : STEADY_WINDOW_NANOS));
            // 上限是吞吐驱动的动态值：把这一拍算出来的天花板同步给预算，新取号才用得上。
            // 已发出的请求不受影响（绝不取消在飞的 GET），只是新任务会按新名额排队。
            TurboBudget.setCap(LIMITER.ceiling());
        } catch (Throwable t) {
            // 采样线程绝不能因为任何异常死掉（死了吞吐就永远定格）
            System.err.println("[turbo] 吞吐采样异常: " + t);
        }
    }

    /**
     * 带权重与序号的 FutureTask：{@code PriorityBlockingQueue} 直接按 {@link Comparable} 排序。
     *
     * <p>顺序：权重大的先出队；同权重按入队序号（FCFS）——这条是防饥饿的硬要求，
     * 否则同权重的任务会退化成无序。
     */
    private static final class PrioTask<T> extends FutureTask<T> implements Comparable<PrioTask<?>> {
        private final int weight;
        private final long seq;
        private final Lane lane;

        PrioTask(Callable<T> callable, int weight, Lane lane) {
            super(callable);
            this.weight = weight;
            this.seq = SEQ.getAndIncrement();
            this.lane = lane;
        }

        @Override
        public int compareTo(PrioTask<?> other) {
            int byWeight = Integer.compare(other.weight, this.weight);   // 权重大的排前面
            if (byWeight != 0) {
                return byWeight;
            }
            return Long.compare(this.seq, other.seq);
        }

        @Override
        public String toString() {
            return "PrioTask(" + lane + "," + weight + "," + seq + ")";
        }
    }

    /**
     * 会「要线程」的优先队列。
     *
     * <p>{@code PriorityBlockingQueue} 无界 ⇒ {@code ThreadPoolExecutor} 的
     * {@code maximumPoolSize} 永远用不上（它只在入队失败时才扩容）。资源下载是典型的
     * 「几十个一起阻塞在 socket 上」的负载，只有 8 个线程等于把 32 条在途硬压到 8，
     * 吞吐直接砍到 1/4。所以这里在「已经有活但线程还没满」时返回 false，
     * 让 TPE 去 {@code addWorker}；扩容失败（已到 32 / 正在关闭）由 {@link ForceQueue} 兜底入队。
     */
    private static final class GrowQueue extends PriorityBlockingQueue<Runnable> {
        private static final long serialVersionUID = 1L;
        private volatile ThreadPoolExecutor pool;

        void bind(ThreadPoolExecutor owner) {
            this.pool = owner;
        }

        @Override
        public boolean offer(Runnable task) {
            ThreadPoolExecutor owner = pool;
            if (owner != null && owner.getPoolSize() < owner.getMaximumPoolSize()
                    && owner.getActiveCount() >= owner.getPoolSize()) {
                // 有线程都在忙、还能再加一个 → 让 TPE 走扩容分支
                return false;
            }
            return super.offer(task);
        }

        /** 无条件入队（绕过上面的扩容判断），供兜底拒绝策略用。 */
        void forceOffer(Runnable task) {
            super.offer(task);
        }
    }

    /** 兜底：线程已到 32（或此刻无法扩容）时把任务塞回队列，绝不丢。 */
    private static final class ForceQueue implements RejectedExecutionHandler {
        @Override
        public void rejectedExecution(Runnable task, ThreadPoolExecutor executor) {
            if (executor.isShutdown()) {
                return;
            }
            if (executor.getQueue() instanceof GrowQueue queue) {
                queue.forceOffer(task);
            } else {
                executor.getQueue().offer(task);
            }
        }
    }
}
