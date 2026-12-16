package com.mclauncher.turbo;

import com.mclauncher.ProxyRoute;

import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.net.URI;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 1.5.6 的单一请求出口：{@link java.net.HttpURLConnection}，手动跟 3xx，<b>读满 body 才还连接</b>。
 *
 * <p><b>为什么不用 {@code RaceFetch}：</b>那套原语是「双源并发竞速」，对同一个对象发两个 GET 再丢掉一路。
 * 资源对象动辄几千个，每个都发两遍等于向服务器白要多一倍带宽，还要靠 cancel 掉一路来止损。
 * 而 JDK 的 {@code Http1Exchange.cancelImpl()} 最终会在 finally 里 {@code connection.close(error)} ——
 * cancel 必然销毁连接，与 keep-alive 物理互斥。所以本版的核心不变量是：
 * <b>一个对象只发一个 GET，任何时刻都不主动取消一个已经发出的 GET</b>。
 * 代价是「选源」不能再靠竞速，改成 {@link ChannelHealth} 用样本学出来的判断（官方优先、镜像兜底）。
 *
 * <p><b>为什么手动跟 3xx：</b>{@code HttpURLConnection} 的自动跳转会丢掉我们的 UA 与 Range 头。
 * 关掉自动跟随（{@code NEVER}）才能逐跳控制预算、限制跳数、把最终签名直链作为响应 URL 交出；
 * 同时每一跳的响应体都读满再关，连接才能回到池里复用——这是高并发下不把端口打爆的前提。
 *
 * <p><b>为什么单独一个 executor：</b>JDK 在没显式指定 executor 时会用公共池
 * （{@code ForkJoinPool.commonPool()} 或内部缓存池）。资源下载会长时间占满几十条在途请求，
 * 扔进公共池会和 JavaFX 的其它异步任务抢线程；这里用自己的 daemon 线程池，互不干扰。
 */
public final class TurboHttp {

    /** 请求头与既有网络层保持一致，免得被 CDN 当成陌生客户端降速。 */
    private static final String USER_AGENT = "GBL-Launcher";


    /**
     * 进程级单例 client：HTTP/1.1 强制 + 出海选路 + 不自动跟重定向。
     *
     * <p>HTTP/1.1 是硬要求：默认 HTTP/2 在高延迟链路会把拥塞窗口压死，吞吐掉到 KB/s（0.9.0 踩过）。
     * {@code ProxyRoute.selector()} 让官方出海 CDN 走代理决策、境内镜像域直连，
     * 一个共享 client 天然支持两条通道走不同线路，不必为每个源各建一个连接池。
     */
    /**
     * 1.5.6 定案：<b>不用 {@code java.net.http.HttpClient}</b>，改用 {@code HttpURLConnection}。
     *
     * <p>这是本版最重要的一条实测结论。同一批 600 个资源对象、同样 128 个业务线程：
     * <ul>
     *   <li>{@code HttpClient}：7.50 s / <b>80.0 req/s</b></li>
     *   <li>{@code HttpURLConnection}：5.01 s / <b>119.7 req/s</b></li>
     * </ul>
     * 两者差 50%，而且把 HttpClient 的 executor 从 8 加到 64、连接池参数从默认调到 512，
     * 吞吐都没有任何变化——说明瓶颈在 HttpClient 自身（连接管理与响应流的固定开销），
     * 不在我们的线程模型或连接池配置上。项目历史上也踩过一次同样的坑
     * （{@code RaceFetch} 注释记着「0.9.0 曾把文件下载从 HttpClient 换回 HttpURLConnection」）。
     *
     * <p>{@code HttpURLConnection} 走的是 {@code sun.net.www} 那套老实现：连接对象与 socket
     * 一一对应，读完 body 后同一 socket 直接被复用于下一个请求，没有额外的帧解析与状态机。
     * 对「几千个几十 KB 的小对象」这种负载，这层开销就是全部差距。
     */
    static {
        // 全局打开 keep-alive：HttpURLConnection 默认对同一 host 复用连接，
        // 但只有把这个开关打开才真正把 socket 放回池里（而不是读完就关）。
        System.setProperty("http.keepAlive", "true");
        System.setProperty("http.maxConnections", "512");
    }

    private TurboHttp() {
        // 静态工具类
    }

    /** 响应体的落点：边读边写（落盘 + 算 sha1），绝不把整个对象读进内存。 */
    public interface BodySink {
        /**
         * @param buffer 数据缓冲（调用方不得长期持有，读完即弃）
         * @param offset 起始偏移
         * @param length 有效字节数
         */
        void accept(byte[] buffer, int offset, int length) throws IOException;
    }

    /** 一次成功请求（最终 2xx）的结果。 */
    public record Response(int status, String url, long contentLength, int hops) {
    }

    /** 非 2xx 且不是 429 的响应：状态码原样带出来，由上层决定是换通道还是记失败。 */
    public static final class HttpStatusException extends IOException {
        private static final long serialVersionUID = 1L;
        /** HTTP 状态码。 */
        public final int status;

        public HttpStatusException(int status, String url) {
            super("HTTP " + status + " " + url);
            this.status = status;
        }
    }

    /**
     * 429 限流：单独一个异常类型，因为它的处置方式和别的失败完全相反——
     * 不是「这条通道不行」，而是「这条通道被按住了，歇 60 秒就好」，期间把活交给另一条通道即可。
     */
    public static final class RateLimited extends IOException {
        private static final long serialVersionUID = 1L;
        /** 服务端 {@code Retry-After} 提示（毫秒）；没给就是 0，由上层用默认停摆时长兜。 */
        public final long retryAfterMs;

        public RateLimited(String url, long retryAfterMs) {
            super("HTTP 429 限流 " + url);
            this.retryAfterMs = retryAfterMs;
        }
    }

    /**
     * 发一个 GET，把响应体逐块喂给 {@code sink}，读满后关闭流归还连接。
     *
     * <p>处置顺序刻意写成「先看状态码、再决定读到哪」：
     * <ul>
     *   <li>2xx → 读满并交给 sink（唯一会调用 sink 的分支）；</li>
     *   <li>3xx → 读满丢弃（中转响应体没有内容，不读会白占连接），再按 Location 跟下一跳；</li>
     *   <li>429 → 读满丢弃后抛 {@link RateLimited}；</li>
     *   <li>其它 → 读满丢弃后抛 {@link HttpStatusException}。</li>
     * </ul>
     * 所有分支都走 try-with-resources，异常路径关流也是「读完了再关」，不会留下半截连接。
     *
     * @param url  目标地址
     * @param sink 响应体落点；为 null 表示只探状态（调用方自己承担「没读 body」的后果，本类内部不用）
     * @return 最终 2xx 的响应信息
     * @throws RateLimited         被 429 限流
     * @throws HttpStatusException 其它非 2xx
     * @throws IOException         网络 / 重定向 / 中断类失败
     */
    public static Response get(String url, BodySink sink) throws IOException {
        return fetch(url, -1L, -1L, sink, false);
    }

    /**
     * 拉一个字节区间，把数据交给 {@code sink}，返回实际收到的字节数。
     *
     * <p>服务端不认 Range（回 200 而不是 206）时返回 -1，让调用方退回整文件下载——
     * 绝不能把 200 的完整响应体当成某个片段截断。
     */
    public static long getRange(String url, long start, long end, BodySink sink) throws IOException {
        Response r = fetch(url, start, end, sink, true);
        return r.status() == 206 ? r.contentLength() : -1L;
    }

    /**
     * 真正发请求：{@link HttpURLConnection} + 手动跟 3xx + 读满 body。
     *
     * <p>「读满 body」是连接可复用的唯一前提：没读完就关，socket 会被丢弃并重新握手，
     * 几千个对象下来就是几十秒的纯握手开销（v0.4.9 踩过一模一样的坑）。
     *
     * @param wantRange true 时按 {@code Range} 头发区间请求；false 时整文件
     */
    private static Response fetch(String url, long start, long end, BodySink sink, boolean wantRange)
            throws IOException {
        if (url == null || url.isBlank()) {
            throw new IOException("请求地址为空");
        }
        String current = url;
        Set<String> visited = new HashSet<>();
        for (int hop = 0; hop <= TurboConfig.MAX_REDIRECTS; hop++) {
            if (!visited.add(current)) {
                throw new IOException("重定向成环：" + current);
            }
            java.net.URL target = toUrl(current);
            java.net.URLConnection raw = openWithRoute(target);
            if (!(raw instanceof java.net.HttpURLConnection conn)) {
                throw new IOException("不是 HTTP 连接：" + current);
            }
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(TurboConfig.CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(TurboConfig.READ_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setUseCaches(false);
                if (wantRange && start >= 0 && end >= start) {
                    conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
                }
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = conn.getHeaderField("Location");
                    // 3xx 的 body 通常为空，但仍要读掉再关，否则连接不能复用
                    drainQuietly(conn);
                    if (location == null || location.isBlank()) {
                        throw new HttpStatusException(code, current);
                    }
                    if (hop == TurboConfig.MAX_REDIRECTS) {
                        throw new IOException("重定向超过 " + TurboConfig.MAX_REDIRECTS
                                + " 跳：" + code + " " + current + " → " + location);
                    }
                    current = resolve(current, location);
                    continue;
                }
                if (code == 429) {
                    long wait = retryAfterMs(conn);
                    drainQuietly(conn);
                    throw new RateLimited(current, wait);
                }
                if (code < 200 || code >= 300) {
                    drainQuietly(conn);
                    throw new HttpStatusException(code, current);
                }
                long written;
                try (InputStream body = conn.getInputStream()) {
                    written = pump(body, sink);
                } finally {
                    conn.disconnect();
                }
                long declared = conn.getContentLengthLong();
                return new Response(code, current, declared > 0 ? declared : written, hop);
            } catch (IOException ex) {
                conn.disconnect();
                throw ex;
            }
        }
        throw new IOException("重定向超过 " + TurboConfig.MAX_REDIRECTS + " 跳：" + url);
    }

    /** 按代理选路打开连接：出海域走代理，境内域直连（语义与 {@code ProxyRoute.forUrl} 一致）。 */
    private static java.net.URLConnection openWithRoute(java.net.URL target) throws IOException {
        Proxy proxy = explicitProxy();
        if (proxy == null) {
            proxy = ProxyRoute.forUrl(target.toString());
        }
        return proxy == null || proxy == Proxy.NO_PROXY
                ? target.openConnection()
                : target.openConnection(proxy);
    }

    /**
     * 显式代理（只在 {@code http.proxyHost} 被<b>显式设过</b>时生效，供限速台/排障用）。
     *
     * <p>为什么要有这一条：1.5.9 的 {@code openConnection()} 不带 Proxy 时走
     * {@code ProxySelector.getDefault()}，本来就会认 {@code http.proxyHost}；1.6 在这里显式传了
     * 一个 Proxy 就绕过了默认选择器，于是同一个属性在 1.6 上会失效 —— 不补这一条，
     * A/B 组里「1.6 走代理、1.5.9 直连」会污染实测。这里只加<b>读取</b>，
     * {@link ProxyRoute} 的选源逻辑一字不动（属性没设时行为与以前完全一致）。
     */
    private static Proxy explicitProxy() {
        String host = System.getProperty("http.proxyHost");
        if (host == null || host.isBlank()) {
            return null;
        }
        String rawPort = System.getProperty("http.proxyPort");
        int port = 80;
        if (rawPort != null && !rawPort.isBlank()) {
            try {
                port = Integer.parseInt(rawPort.trim());
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return new Proxy(Proxy.Type.HTTP, new java.net.InetSocketAddress(host.trim(), port));
    }

    private static java.net.URL toUrl(String url) throws IOException {
        try {
            return new java.net.URL(url);
        } catch (java.net.MalformedURLException ex) {
            throw new IOException("请求地址非法：" + url, ex);
        }
    }

    /** 把响应体读掉再关：不读就想复用连接是错的，socket 会被丢弃重连。 */
    private static void drainQuietly(java.net.HttpURLConnection conn) {
        try (InputStream in = conn.getErrorStream() != null
                ? conn.getErrorStream() : safeStream(conn)) {
            if (in != null) {
                drain(in);
            }
        } catch (IOException ignore) {
            // 错误流读不到无所谓，反正这次请求要失败
        }
    }

    private static InputStream safeStream(java.net.HttpURLConnection conn) {
        try {
            return conn.getInputStream();
        } catch (IOException ex) {
            return null;
        }
    }

    private static long retryAfterMs(java.net.HttpURLConnection conn) {
        String raw = conn.getHeaderField("Retry-After");
        if (raw != null) {
            try {
                return Math.max(1000L, Long.parseLong(raw.trim()) * 1000L);
            } catch (NumberFormatException ignore) {
                // 不是秒数就退回默认
            }
        }
        return TurboConfig.RATE_LIMIT_PAUSE_MS;
    }

    /** 这个 URL 的域名（小写）；解析不出来给空串。指标分桶与通道判定都靠它。 */
    public static String hostOf(String url) {
        if (url == null) {
            return "";
        }
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host.toLowerCase(java.util.Locale.ROOT);
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    /**
     * 拉一个字节区间，把数据交给 {@code sink}，返回实际收到的字节数。
     *
     * <p><b>为什么单独一个方法而不是给 {@link #get} 加参数：</b>{@link #get} 的语义是「读满整个响应体」，
     * 而分段还要额外区分「服务端不认 Range、直接回 200 整文件」这种降级情况——那种情况下
     * 读到的字节数和期望区间不符，必须让调用方知道并走整文件路径，不能静默截断。
     *
     * @param url   目标地址
     * @param start 起始字节（含）
     * @param end   结束字节（含）
     * @param sink  数据落点
     * @return 实际收到的字节数；若服务端忽略 Range 返回 200，返回 -1 让调用方降级
     */
    /** 读满并交给 sink，返回读到的字节数；sink 为 null 时只读不写（仍读满，保证连接可复用）。 */
    private static long pump(InputStream body, BodySink sink) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = body.read(buffer)) > 0) {
            BandwidthLimit.throttle(n);   // 1.7 下载中心：全局限速（资源 / 库等走统一 HTTP 层的下载）
            if (sink != null) {
                sink.accept(buffer, 0, n);
            }
            total += n;
        }
        return total;
    }

    /** 把响应体读空丢弃（连接归还池的唯一前提），返回丢掉了多少字节。 */
    private static long drain(InputStream body) throws IOException {
        byte[] buffer = new byte[8 * 1024];
        long total = 0;
        int n;
        while ((n = body.read(buffer)) > 0) {
            total += n;
        }
        return total;
    }

    /** Location 可能是相对地址，统一按 URI.resolve 处理（RFC 允许）。 */
    private static String resolve(String base, String location) throws IOException {
        try {
            return URI.create(base).resolve(location.trim()).toString();
        } catch (IllegalArgumentException ex) {
            throw new IOException("重定向地址非法：" + base + " → " + location, ex);
        }
    }

}
