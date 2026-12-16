package com.mclauncher.turbo;

/**
 * 1.6.9 垃圾网（高延迟 / 丢包 / 限速 / 拦截 / 代理不稳）下载重试策略。
 *
 * <p>参考 HMCL {@code FetchTask} 的成熟做法：默认 5 次重试、候选源按顺序回退、
 * 断点续传、4xx 永久错误不重试而 5xx / 429 重试，并把退避做成有上限的指数等待，
 * 让一次抖动后仍能自己接上，而不是整批任务直接判死。
 *
 * <p>纯函数集中在这里：FileFetch / GameDownloader / LibFetcher 共用同一口径，
 * {@link com.mclauncher.BadNetUnitTest} 直接压边界，不靠联网碰运气。
 */
public final class BadNet {

    /** 单文件 / 单段 / 单库最多尝试次数（对齐 HMCL FetchTask.DEFAULT_RETRY=5）。 */
    public static final int MAX_ATTEMPTS = 5;

    /** 重试退避基数（毫秒）：0.5s → 1s → 2s → 4s → 8s。 */
    public static final long BASE_BACKOFF_MS = 500L;

    /** 单次普通失败退避上限（毫秒）。 */
    public static final long MAX_BACKOFF_MS = 8_000L;

    /** 429 未给 Retry-After 时的退避基数（毫秒）。 */
    public static final long RATE_LIMIT_BASE_MS = 2_000L;

    /** 429 Retry-After 退避上限（毫秒），绝不被超大 Retry-After 拖死。 */
    public static final long MAX_RATE_LIMIT_MS = 20_000L;

    private BadNet() {
    }

    /**
     * 第 {@code attempt} 次失败后的等待毫秒（attempt 从 0 起）：指数退避 + 上限。
     * 例：0→500、1→1000、2→2000、3→4000、4→8000、更大→8000。
     */
    public static long backoffMs(int attempt) {
        int shift = Math.max(0, Math.min(attempt, 8));
        long wait = BASE_BACKOFF_MS << shift;
        return Math.min(MAX_BACKOFF_MS, wait);
    }

    /**
     * HTTP 429 退避：服务端给了 Retry-After 就照它（至少 1 秒、最多 20 秒）；
     * 没给就按 {@code 2s * (attempt+1)} 递增，同样封顶 20 秒。
     */
    public static long rateLimitBackoffMs(long retryAfterMs, int attempt) {
        long wait = retryAfterMs > 0L
                ? retryAfterMs
                : RATE_LIMIT_BASE_MS * (Math.max(0, attempt) + 1L);
        return Math.max(1_000L, Math.min(MAX_RATE_LIMIT_MS, wait));
    }

    /**
     * 该 HTTP 状态码是否值得照原样重试：2xx 成功、408 请求超时、416 断点过期、
     * 425 过早、429 限流、5xx 服务端/网关抖动都算瞬时失败；其余 4xx（400/403/404…）
     * 重试也拿不到内容，交给调用方换候选源或直接失败。
     */
    public static boolean retryableStatus(int code) {
        if (code >= 200 && code < 300) {
            return true;
        }
        if (code == 408 || code == 416 || code == 425 || code == 429) {
            return true;
        }
        return code >= 500 && code <= 599;
    }

    /** 明确不该原地重试的永久性 4xx（404 / 403 / 400 等）。 */
    public static boolean fatalStatus(int code) {
        return code >= 400 && code < 500 && !retryableStatus(code);
    }
}
