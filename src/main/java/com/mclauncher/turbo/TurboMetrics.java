package com.mclauncher.turbo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 1.5.6 加速链路的仪表盘：只记数、不参与任何决策，任何计数失败都不能影响下载。
 *
 * <p>为什么要专门做一份指标而不是看日志：这一版的核心承诺是<b>「一个资源对象 = 一次 HTTP 请求」</b>。
 * 老实现每个对象都要双源竞速，等于向服务器发两个 GET 再丢掉一个——那是「慢」的根因之一，
 * 但它在日志里完全看不出来（日志只在失败时说话）。所以必须有一个能直接读出的比值
 * {@link #requestsPerFile()}：它等于 1.00 就证明没有双发，涨到 1.5 就说明某条路径又在偷偷多发。
 *
 * <p>同样地，{@code sha1_rejects} / {@code 429} / {@code retry} 三个计数器的健康值都是 0：
 * 它们一旦不为 0 就是「有对象被退回来了」，配合 {@code per_host_p50} 就能判断是镜像同步滞后
 * 还是本机网络抖动。探针读一次 {@link #snapshotForTests156()} 即可拿到全部数据。
 */
public final class TurboMetrics {

    /** 每个域名保留多少个延迟样本（够算 P50/P90，又不至于把内存吃掉）。 */
    private static final int LATENCY_SAMPLES = 128;

    private TurboMetrics() {
        // 静态工具类
    }

    /** 累计发出的 HTTP 请求数（只统计「为某个资源对象发的」请求，不含通道探测）。 */
    private static final AtomicLong REQUESTS = new AtomicLong();

    /** 已经处理完的对象数（成功 + 最终失败），作为 {@link #requestsPerFile()} 的分母。 */
    private static final AtomicLong OBJECTS = new AtomicLong();

    /** 探测 / 复核这类「影子请求」的条数，单列出来，免得污染 requests_per_file。 */
    private static final AtomicLong PROBE_REQUESTS = new AtomicLong();

    /** 重试次数（同源/换通道重发都算）。健康值是 0。 */
    private static final AtomicLong RETRIES = new AtomicLong();

    /** sha1 校验失败次数。健康值是 0；不为 0 说明有通道给了错的内容（镜像同步滞后最常见）。 */
    private static final AtomicLong SHA1_REJECTS = new AtomicLong();

    /** 429 次数。健康值是 0；不为 0 说明某条通道被限流了。 */
    private static final AtomicLong RATE_LIMITED = new AtomicLong();

    /** 观察到的最大在途请求数，用来验证 AIMD 有没有真的爬到预期的并发区间。 */
    private static final AtomicInteger MAX_IN_FLIGHT = new AtomicInteger();
    private static final AtomicInteger IN_FLIGHT = new AtomicInteger();

    /** 按域名的延迟样本环；key 是域名，value 是定长环形数组 + 游标。 */
    private static final Map<String, Ring> PER_HOST = new ConcurrentHashMap<>();

    /** 记一次「为对象发出的请求」。 */
    public static void noteRequest(String host) {
        REQUESTS.incrementAndGet();
        Ring ring = ringOf(host);
        ring.hits++;
    }

    /** 记一次影子探测请求（不计入 requests_per_file）。 */
    public static void noteProbeRequest(String host) {
        PROBE_REQUESTS.incrementAndGet();
        ringOf(host).hits++;
    }

    /** 记一个对象处理完毕（无论成败）。 */
    public static void noteObject() {
        OBJECTS.incrementAndGet();
    }

    /** 记一次重试。 */
    public static void noteRetry() {
        RETRIES.incrementAndGet();
    }

    /** 记一次 sha1 校验失败。 */
    public static void noteSha1Reject() {
        SHA1_REJECTS.incrementAndGet();
    }

    /** 记一次 429 限流。 */
    public static void note429(String host) {
        RATE_LIMITED.incrementAndGet();
        ringOf(host).limited++;
    }

    /** 记一次请求耗时（毫秒）。0 或负值直接忽略，别把 P50 拖歪。 */
    public static void noteLatency(String host, long millis) {
        if (millis <= 0) {
            return;
        }
        ringOf(host).add(millis);
    }

    /** 记一次在途数变化：进入 +1、退出 -1，并顺手更新峰值。 */
    public static void noteInFlightDelta(int delta) {
        int now = IN_FLIGHT.addAndGet(delta);
        int peak = MAX_IN_FLIGHT.get();
        while (now > peak && !MAX_IN_FLIGHT.compareAndSet(peak, now)) {
            peak = MAX_IN_FLIGHT.get();
        }
    }

    /** 本轮真实峰值并发（诊断用）。 */
    public static int maxInFlight() {
        return MAX_IN_FLIGHT.get();
    }

    /** 当前在途请求数（探针读取用）。 */
    public static int currentInFlight() {
        return IN_FLIGHT.get();
    }

    /**
     * 每个对象平均发了几个请求——本版最硬的一条判据。
     *
     * <p>算法：资源请求总数 / 已处理对象数。分母为 0 时返回 0（还没开始下载，别报个假 1.00）。
     * 探测请求<b>不</b>计入分子（{@link #noteProbeRequest} 单独记），所以这个值只反映
     * 「每个对象被真正下载了几次」，而不是「这个进程一共打了几个包」。
     */
    public static double requestsPerFile() {
        long objects = OBJECTS.get();
        if (objects <= 0) {
            return 0.0;
        }
        return REQUESTS.get() / (double) objects;
    }

    /**
     * 一秒钟能读全的现场快照（名字固定为 {@code snapshotForTests156}，供 1.5.6 探针直接反射调用）。
     *
     * <p>返回的是普通 {@link Map}（不引第三方 JSON 依赖），键名全部小写下划线，
     * 便于探针原样打印或写进诊断包。{@code per_host_p50} / {@code per_host_p90} 是嵌套 Map，
     * key 是域名，value 是毫秒数。
     */
    public static Map<String, Object> snapshotForTests156() {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("requests_total", REQUESTS.get());
        snap.put("objects_settled", OBJECTS.get());
        snap.put("requests_per_file", round2(requestsPerFile()));
        snap.put("probe_requests", PROBE_REQUESTS.get());
        snap.put("retry_count", RETRIES.get());
        snap.put("sha1_rejects", SHA1_REJECTS.get());
        snap.put("rate_limited_429", RATE_LIMITED.get());
        snap.put("max_in_flight", MAX_IN_FLIGHT.get());
        snap.put("channel_verdict", ChannelHealth.get().verdict());
        snap.put("in_flight_ceiling", Math.min(TurboConfig.IN_FLIGHT_CEIL, TurboBudget.resourceCeiling()));
        Map<String, Object> p50 = new LinkedHashMap<>();
        Map<String, Object> p90 = new LinkedHashMap<>();
        Map<String, Object> hits = new LinkedHashMap<>();
        Map<String, Long> limited = new LinkedHashMap<>();
        for (Map.Entry<String, Ring> e : PER_HOST.entrySet()) {
            Ring ring = e.getValue();
            p50.put(e.getKey(), ring.percentile(50.0));
            p90.put(e.getKey(), ring.percentile(90.0));
            hits.put(e.getKey(), ring.hits);
            limited.put(e.getKey(), ring.limited);
        }
        snap.put("per_host_p50", p50);
        snap.put("per_host_p90", p90);
        snap.put("per_host_requests", hits);
        snap.put("per_host_429", limited);
        return snap;
    }

    /** 全部计数清零（只给自测/基准用，产品路径不会调它）。 */
    public static void reset() {
        REQUESTS.set(0);
        OBJECTS.set(0);
        PROBE_REQUESTS.set(0);
        RETRIES.set(0);
        SHA1_REJECTS.set(0);
        RATE_LIMITED.set(0);
        MAX_IN_FLIGHT.set(0);
        IN_FLIGHT.set(0);
        PER_HOST.clear();
    }

    private static Ring ringOf(String host) {
        String key = host == null || host.isBlank() ? "(unknown)" : host.toLowerCase(Locale.ROOT);
        return PER_HOST.computeIfAbsent(key, k -> new Ring());
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /**
     * 一个域名的延迟样本环。
     *
     * <p>用「定长数组 + 覆盖写」而不是 List：资源下载是几千上万个对象的高频路径，
     * 无界集合会把内存吃掉；定长环既能算最近的 P50/P90，内存又是常量。
     * 读快照时加锁拷一份出来算分位数，写入路径只碰下标，冲突概率极低。
     */
    private static final class Ring {
        private final long[] samples = new long[LATENCY_SAMPLES];
        private int next;
        private int size;
        private long hits;
        private long limited;

        synchronized void add(long millis) {
            samples[next] = millis;
            next = (next + 1) % samples.length;
            if (size < samples.length) {
                size++;
            }
        }

        /** 分位数（毫秒，四舍五入）；没有样本时返回 -1，避免把「没数据」说成「0 毫秒」。 */
        synchronized long percentile(double pct) {
            if (size == 0) {
                return -1L;
            }
            List<Long> copy = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                copy.add(samples[i]);
            }
            copy.sort(Long::compareTo);
            int idx = (int) Math.ceil(pct / 100.0 * size) - 1;
            if (idx < 0) {
                idx = 0;
            }
            if (idx >= size) {
                idx = size - 1;
            }
            return copy.get(idx);
        }
    }
}
