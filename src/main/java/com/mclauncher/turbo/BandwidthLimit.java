package com.mclauncher.turbo;

import com.mclauncher.SettingsStore;

/**
 * 1.7 下载中心：全局下载限速（总量，不是单连接）。
 *
 * <p>原理：所有下载循环每读到一块字节就调一次 {@link #throttle(long)}，它按
 * {@code 限速 KB/s} 给这批字节预约一个「最早可以继续读」的时间点（跨线程共享的
 * {@code nextFreeNanos}），早于该时间点就睡到点再返回。多个连接同时读时会排队预约，
 * 合起来不会超过设定值；单连接时同样匀速。0 = 不限速，直接返回、零开销。
 *
 * <p>{@link #throttle} 可被中断（取消 / 暂停下载时 interrupt）：捕获后恢复中断位立刻返回，
 * 绝不把取消吞掉。设置值每块现读 {@link SettingsStore#get()}，界面保存后即时生效。
 */
public final class BandwidthLimit {

    private static final Object LOCK = new Object();
    /** 下一次允许发出字节的时间点（{@link System#nanoTime()}）；0 = 空闲。 */
    private static long nextFreeNanos = 0L;

    private BandwidthLimit() {
    }

    /** 当前限速值（KB/s，0 = 不限速）。 */
    public static int currentKbps() {
        try {
            return Math.max(0, SettingsStore.get().speedLimitKbps());
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    /** 清空预约队列（限速设置改变 / 下载全部取消后调一次）。 */
    public static void reset() {
        synchronized (LOCK) {
            nextFreeNanos = 0L;
        }
    }

    /**
     * 读/写完 {@code bytes} 字节后调用：按当前限速把节奏压到设定 KB/s。
     *
     * @param bytes 本次读到的字节数（≤0 直接返回）
     */
    public static void throttle(long bytes) {
        int kbps = currentKbps();
        if (kbps <= 0 || bytes <= 0) {
            return;
        }
        // KB/s → 字节/秒；按 1024 口径与界面显示的 KB 一致
        long bytesPerSec = (long) kbps * 1024L;
        long nanosPerByte = 1_000_000_000L / bytesPerSec;
        if (nanosPerByte <= 0) {
            return;
        }
        long deadline;
        long now = System.nanoTime();
        synchronized (LOCK) {
            long start = Math.max(now, nextFreeNanos);
            deadline = start + bytes * nanosPerByte;
            nextFreeNanos = deadline;
        }
        // 分段睡（每段 ≤ 200ms）：取消 / 关窗口时线程被 interrupt 能很快退出睡眠
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                break;
            }
            long millis = Math.min(200L, left / 1_000_000L);
            int nanos = millis == 0L ? (int) Math.max(1L, left) : (int) (left % 1_000_000L);
            try {
                Thread.sleep(millis, Math.max(0, Math.min(999_999, nanos)));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * 纯函数：给当前限速与一批字节算需要等待的纳秒（给单测用，不碰时钟、不睡眠）。
     * 返回 0 表示不限速 / 无需等待。
     */
    public static long plannedDelayNanos(int kbps, long bytes) {
        if (kbps <= 0 || bytes <= 0) {
            return 0L;
        }
        long bytesPerSec = (long) kbps * 1024L;
        long nanosPerByte = 1_000_000_000L / bytesPerSec;
        return nanosPerByte * bytes;
    }
}
