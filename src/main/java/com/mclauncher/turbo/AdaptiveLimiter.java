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

    private final int floor;
    private final int upper;
    private int limit;
    private int active;
    private int successRun;

    /**
     * @param floor 乘性减的下限：再糟也不低于它，否则一次网络抖动就能把并发打到 1，整批变串行
     * @param start 起步值（约等于常见稳态，别从最低点往上爬）
     * @param upper 加性增的天花板
     */
    public AdaptiveLimiter(int floor, int start, int upper) {
        this.floor = Math.max(1, floor);
        this.upper = Math.max(this.floor, Math.max(1, upper));
        this.limit = Math.max(this.floor, Math.min(start, this.upper));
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
        if (++successRun >= SUCCESS_PER_STEP && limit < upper) {
            limit = Math.min(upper, limit + 1);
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
        return Math.max(1, Math.min(limit, TurboBudget.resourceCeiling(upper)));
    }

    /** AIMD 自己算出的上限（不经预算收紧；单测看加性增 / 乘性减用）。 */
    public synchronized int aimdLimit() {
        return limit;
    }

    /** 当前在途数（诊断用）。 */
    public synchronized int active() {
        return active;
    }
}
