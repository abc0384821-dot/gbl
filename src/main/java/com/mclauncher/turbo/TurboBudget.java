package com.mclauncher.turbo;

import com.mclauncher.GameDownloader;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 跨链路共享的并发配额（1.5.6）。
 *
 * <p><b>为什么需要它：</b>一次「装好并启动」同时有三条链路在抢出口带宽——
 * 客户端 jar（{@code GameDownloader}，6 段并发）、依赖库（{@code LibFetcher}，12 并发）、
 * 资源对象（本版 AIMD 爬升到 48）。三条各自都「合理」，加起来却是 66 条并发连接打同一个出口：
 * 家用路由器的 NAT 会话表、运营商的小包处理、CDN 的每 IP 限速，任何一个先到瓶颈，
 * 三路一起变慢，而每一路都以为是对方的问题。
 *
 * <p>所以资源那条链路的上界必须<b>让位</b>给正在跑的大文件：
 * {@code 资源上界 = min(AIMD 上界, 48 - jar 在途 - 库在途)}。
 * 大文件（jar）本身带宽需求最高、分段最贵，让它先用；资源都是几 KB 的小对象，
 * 并发降下来只是多几个 RTT，不会真的慢多少。
 *
 * <p><b>不修改 {@code GameDownloader}：</b>它的断点续传格式是红线（不变量 I4），
 * 一行都不能碰。因此这里只读它的公开量：{@code active()}（队列里在下的任务数）与
 * {@code SEGMENTS}（每任务分段数），自己折算成在途请求数。读不到（类初始化失败/被裁剪）一律按 0 处理，
 * 配额退化回满额——宁可并发高一点，也不能因为统计失败把资源下载卡死。
 */
public final class TurboBudget {

    /** 资源链路的总配额上界：三条链路加起来不该超过这个数。 */
    /** 全局在途连接上限（jar + 库 + 资源之和）：32 已到本机实测吞吐平台，
     *  再往前只会把长尾摊给更多请求。与 {@link TurboConfig#IN_FLIGHT_CEIL} 对齐。 */
    private static final int TOTAL_CONNECTION_CAP = 384;

    /** 库链路在途数（由 {@code GameLauncher} 在补库阶段按批设置，补完清零）。 */
    private static final AtomicInteger LIB_ACTIVE = new AtomicInteger();

    /** 最近一次算出来的 jar 在途数，给指标快照读（-1 表示还没算过）。 */
    private static final AtomicInteger LAST_JAR_ACTIVE = new AtomicInteger(-1);

    private TurboBudget() {
        // 静态工具类
    }

    /**
     * 进入补库阶段：告知当前会占多少条并发。
     *
     * @param active {@code LibFetcher} 那一侧同时在跑的请求数（它内部池子上限 12）
     */
    public static void setLibActive(int active) {
        LIB_ACTIVE.set(Math.max(0, active));
    }

    /** 补库阶段结束，把库占用的配额还回去。 */
    public static void clearLibActive() {
        LIB_ACTIVE.set(0);
    }

    /** 库链路当前占用的在途数。 */
    public static int libActive() {
        return LIB_ACTIVE.get();
    }

    /**
     * jar 链路当前占用的在途请求数。
     *
     * <p>折算：{@code 在下的任务数（不超过 MAX_ACTIVE）× 每任务分段数（SEGMENTS）}。
     * 这是<b>上界估计</b>而不是精确值——分段请求是边算边发的，某一刻未必真开着 6 条，
     * 但用上界来收紧资源并发是偏保守的方向，正合我们的目的（给大文件让路）。
     */
    public static int jarActive() {
        try {
            int jobs = Math.min(GameDownloader.MAX_ACTIVE, GameDownloader.DEFAULT.active());
            int value = Math.max(0, jobs) * GameDownloader.SEGMENTS;
            LAST_JAR_ACTIVE.set(value);
            return value;
        } catch (Throwable t) {
            // 读不到就当没占用：绝不让统计失败把资源下载卡死
            LAST_JAR_ACTIVE.set(0);
            return 0;
        }
    }

    /**
     * 资源链路此刻允许的在途上界。
     *
     * @param aimdUpper 调用方 AIMD 自己算出的上界（通常是 {@link TurboConfig#IN_FLIGHT_CEIL}）
     * @return 至少 4 条（给资源留一条底线，不然 jar 在跑时资源会完全停摆），最多 {@code aimdUpper}
     */
    public static int resourceCeiling(int aimdUpper) {
        int jar = jarActive();
        int lib = libActive();
        int remaining = TOTAL_CONNECTION_CAP - jar - lib;
        // 底线 4：jar + lib 加起来顶满时资源仍然慢慢往前挪，而不是彻底饿死
        int ceiling = Math.min(aimdUpper, Math.max(4, remaining));
        return Math.max(1, ceiling);
    }

    /** 资源链路此刻允许的在途上界（用默认 AIMD 上界）。 */
    public static int resourceCeiling() {
        return resourceCeiling(TurboConfig.IN_FLIGHT_CEIL);
    }

    /** 最近一次折算出的 jar 在途数（指标快照用；未算过给 -1）。 */
    public static int lastJarActive() {
        return LAST_JAR_ACTIVE.get();
    }
}
