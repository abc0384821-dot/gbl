package com.mclauncher.turbo;

import com.mclauncher.ProxyRoute;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Executor;

/**
 * 1.6 全仓<b>唯一</b>的文件传输 client：HTTP/1.1 + 代理选路 + 不跟随重定向，并且<b>挂在自己的池上</b>。
 *
 * <p><b>为什么小对象不走这里：</b>资源对象（几 KB 的贴图 / 模型 / lang）实测
 * {@code HttpURLConnection} 119.7 req/s vs {@code HttpClient} 80.0 req/s——小请求上
 * HttpClient 的 selector 事件循环 + 每请求 {@code CompletableFuture} 的固定开销就是净亏，
 * 所以那条路仍然走 {@link TurboHttp}（{@link AssetEngine} 用的就是它）。本类只服务
 * 「需要流式读 / 需要 ETag / 需要 Range / 需要双源竞速」的大文件：客户端 jar、依赖库、
 * 整合包与内容文件、世界存档，以及 {@code RaceFetch} 的竞速两路。
 *
 * <p><b>为什么要显式传 executor：</b>{@code HttpClient} 不指定执行器时会<b>自建</b>一个
 * 线程池（{@code newCachedThreadPool} 形态），等于在统一调度面之外又开一条没人管得住的路——
 * 这正是 1.5.x「多池无法归口在途」的一半来源。这里把执行器显式绑到
 * {@link TurboScheduler} 的工作池：所有异步回调都记在同一套线程、同一份在途统计里。
 *
 * <p><b>与 {@code RaceFetch.newClient(6000)} 同参：</b>同 HTTP/1.1、同
 * {@code ProxyRoute.selector()}（官方出海域走代理、境内镜像返回 NO_PROXY）、同
 * {@code Redirect.NEVER}（3xx 由调用方自己跟，才能拿到签名后的最终直链）、同 6s 连接超时。
 * 区别只有一个：执行器是共享池，不是 JDK 自建池。
 */
public final class TurboNet {

    /** 连接超时：与 {@code RaceFetch.newClient(6000)} / {@code TurboConfig.CONNECT_TIMEOUT_MS} 一致。 */
    private static final int CONNECT_TIMEOUT_MS = 10_000;

    /** 懒初始化：首屏不碰下载链路时不必为它建连接池。 */
    private static final class Holder {
        static final HttpClient CLIENT = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .proxy(ProxyRoute.selector())
                .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS))
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(executor())
                .build();
    }

    private TurboNet() {
        // 静态工具类
    }

    /** 全仓唯一的文件传输 client（线程安全，可长期复用）。 */
    public static HttpClient client() {
        return Holder.CLIENT;
    }

    /**
     * client 专用的执行器：直接转投 {@link TurboScheduler} 的工作池（资源车道）。
     *
     * <p>返回的是「提交器」而不是某个池的引用——调用方拿不到池，也就无法自己 shutdown 它，
     * 从结构上保证「全仓只有一个池」这件事不被某条链路偷偷破坏。
     */
    public static Executor executor() {
        return TurboScheduler::dispatch;
    }
}
