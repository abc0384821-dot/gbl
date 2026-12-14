package com.mclauncher.turbo;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 1.6 吞吐量尺：把「并发该开多大」这件事从「请求成败」换成<b>实测字节速率</b>。
 *
 * <p><b>为什么不能只看成败：</b>1.5.x 的 AIMD 拿「一次请求成功/失败」当反馈。可是限速链路
 * （家里 100M 出口、CDN 每 IP 限速、运营商晚高峰）上请求<b>全部成功</b>，只是每条连接慢下来——
 * 闸门看不到任何失败，于是继续往上加并发，把 32 条连接切成 64 条半速连接，
 * 总吞吐不涨、长尾翻倍。真正该看的量是「每连接每秒拿到多少字节」。
 *
 * <p><b>为什么用滚动窗口而不是累计平均：</b>下载是分阶段的（几百个 3KB 小对象 → 几个 20MB 大件），
 * 累计平均永远滞后一个阶段。这里只保留最近 {@value #WINDOW_NANOS_MS}ms 的样本（环形、最多
 * {@value #WINDOW} 条），过期样本按时间淘汰。
 *
 * <p><b>为什么时间用 {@code System.nanoTime()}：</b>墙钟会被 NTP / 用户改时间跳掉，
 * 一跳就能算出负数或天文数字的速率，进而把闸门打到 1 或者拉到顶。nanoTime 单调，不受影响。
 *
 * <p>本类<b>只记数、不决策</b>：真正的决策在 {@link AdaptiveLimiter#onWindow(int, double)}，
 * 由 {@link TurboScheduler} 每 2 秒喂一次。任何统计异常都不许影响下载，所以所有方法都不抛。
 */
public final class ThroughputMeter {

    /** 环形样本容量（512 条足够覆盖 2 秒内上万个小对象的完成事件）。 */
    public static final int WINDOW = 512;

    /** 滚动窗口长度（毫秒）。 */
    public static final long WINDOW_NANOS_MS = 2_000L;

    private static final long WINDOW_NANOS = WINDOW_NANOS_MS * 1_000_000L;

    /**
     * 窗口速率的最小分母（毫秒）。
     *
     * <p>窗口里只有一个样本时，「首尾样本差」是 0，速率会算成无穷大；实测见过
     * 5.5e8 MB/s 这种数字被喂给 AIMD，闸门一路加并发。宁可低估（把 200ms 当观测跨度），
     * 也不让一个 5KB 的尾部样本影响决策。
     */
    private static final long MIN_SPAN_NANOS_MS = 200L;

    private static final long MIN_SPAN_NANOS = MIN_SPAN_NANOS_MS * 1_000_000L;

    /** EWMA 平滑系数：新样本占 0.3（跟得上阶段切换，又不至于被单个大文件带偏）。 */
    private static final double EWMA_ALPHA = 0.3;

    private static final Object LOCK = new Object();

    /** 每条样本：完成时刻（nanoTime）、字节数、耗时、车道。 */
    private static final long[] AT_NANOS = new long[WINDOW];
    private static final long[] BYTES = new long[WINDOW];
    private static final long[] ELAPSED_NANOS = new long[WINDOW];
    private static final TurboScheduler.Lane[] LANES = new TurboScheduler.Lane[WINDOW];

    private static int next;
    private static int size;

    /** 各车道的累计字节（诊断用，不进窗口）。 */
    private static final Map<TurboScheduler.Lane, Long> LANE_BYTES =
            new java.util.EnumMap<>(TurboScheduler.Lane.class);

    /** 最近一次算出的 EWMA（MB/s）。 */
    private static volatile double ewmaMBps;

    private ThroughputMeter() {
        // 静态工具类
    }

    /**
     * 记一次「成功读完的响应」。
     *
     * <p>只统计<b>读完</b>的那些：半截断流不算吞吐，否则一次超时就能把窗口拉高，
     * 得出「并发还能再加」的错误结论。
     *
     * @param bytes 本次读到的字节数（≤0 忽略）
     * @param nanos 本次从建连到读完的耗时（≤0 忽略）
     * @param lane  车道（null 按 ASSET 记）
     */
    public static void note(long bytes, long nanos, TurboScheduler.Lane lane) {
        if (bytes <= 0L || nanos <= 0L) {
            return;
        }
        TurboScheduler.Lane target = lane == null ? TurboScheduler.Lane.ASSET : lane;
        synchronized (LOCK) {
            AT_NANOS[next] = System.nanoTime();
            BYTES[next] = bytes;
            ELAPSED_NANOS[next] = nanos;
            LANES[next] = target;
            next = (next + 1) % WINDOW;
            if (size < WINDOW) {
                size++;
            }
            LANE_BYTES.merge(target, bytes, Long::sum);
        }
    }

    /**
     * 最近 {@value #WINDOW_NANOS_MS}ms 的实测吞吐（MB/s，1MB = 1024×1024）。
     *
     * <p>分母用<b>实际样本跨度</b>而不是写死 2 秒：刚开始下载时样本只有几百毫秒，
     * 用 2 秒当分母会把速率算低一半，闸门就会误判「太慢」。
     */
    public static double windowMBps() {
        return windowMBps(WINDOW_NANOS);
    }

    /**
     * 最近 {@code spanNanos} 的实测吞吐。
     *
     * <p>1.6 T3 起采样线程前 6 秒按 500ms 窗口评估（短任务也来得及爬档），稳态才回到 2s；
     * 窗口长度由调用方给，这里不写死。
     */
    public static double windowMBps(long spanNanos) {
        long bytes = 0L;
        long earliest = Long.MAX_VALUE;
        long now = System.nanoTime();
        long width = Math.max(MIN_SPAN_NANOS, spanNanos);
        long horizon = now - width;
        synchronized (LOCK) {
            for (int i = 0; i < size; i++) {
                int idx = (next - 1 - i + WINDOW * 2) % WINDOW;
                long at = AT_NANOS[idx];
                if (at < horizon) {
                    break;   // 环是按时间递增写的，遇到过期样本就可以停
                }
                bytes += BYTES[idx];
                earliest = Math.min(earliest, at);
            }
        }
        if (bytes <= 0L || earliest == Long.MAX_VALUE) {
            return 0.0;
        }
        // 分母是「观测跨度」而不是首尾样本差（首尾差在只有一个样本时是 0，
        // 会把速率算成天文数字，闸门就会一路加并发）。跨度不足 200ms 时按 200ms 算：
        // 宁可低估，也不让一个 5KB 的样本把速率吹上天。
        long span = Math.max(MIN_SPAN_NANOS, now - earliest);
        return bytes / (span / 1_000_000_000.0) / (1024.0 * 1024.0);
    }

    /**
     * 单连接实测速率（KB/s）= 窗口吞吐 ÷ 当前在途 p95。
     *
     * <p>用 p95 而不是瞬时在途：瞬时值在两次采样之间会掉到 0（正好在收尾），
     * 用它当分母会算出无穷大，闸门就会以为「每条连接飞快」而继续加并发。
     */
    public static double perConnKBps() {
        double mbps = windowMBps();
        if (mbps <= 0.0) {
            return 0.0;
        }
        int inFlight = Math.max(1, TurboScheduler.p95InFlight());
        return mbps * 1024.0 / inFlight;
    }

    /** EWMA 平滑后的吞吐（MB/s），与 {@link #windowMBps()} 的区别是不随单个样本跳变。 */
    public static double ewmaMBps() {
        return ewmaMBps;
    }

    /** 由 tick 线程每 2 秒调一次：把当前窗口速率并进 EWMA。 */
    static void sample() {
        double now = windowMBps();
        double prev = ewmaMBps;
        ewmaMBps = prev <= 0.0 ? now : prev * (1.0 - EWMA_ALPHA) + now * EWMA_ALPHA;
    }

    /** 清空全部样本（自测 / 基准用，产品路径不调）。 */
    public static void reset() {
        synchronized (LOCK) {
            java.util.Arrays.fill(AT_NANOS, 0L);
            java.util.Arrays.fill(BYTES, 0L);
            java.util.Arrays.fill(ELAPSED_NANOS, 0L);
            java.util.Arrays.fill(LANES, null);
            LANE_BYTES.clear();
            next = 0;
            size = 0;
        }
        ewmaMBps = 0.0;
    }

    /** 一份可读快照（诊断包 / 基准输出用），键名小写下划线。 */
    public static Map<String, Object> snapshot() {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("window_mbps", round2(windowMBps()));
        snap.put("ewma_mbps", round2(ewmaMBps));
        snap.put("per_conn_kbps", (long) Math.round(perConnKBps()));
        synchronized (LOCK) {
            snap.put("samples", size);
            Map<String, Long> perLane = new LinkedHashMap<>();
            for (TurboScheduler.Lane lane : TurboScheduler.Lane.values()) {
                perLane.put(lane.name().toLowerCase(Locale.ROOT),
                        LANE_BYTES.getOrDefault(lane, 0L));
            }
            snap.put("lane_bytes", perLane);
        }
        return snap;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
