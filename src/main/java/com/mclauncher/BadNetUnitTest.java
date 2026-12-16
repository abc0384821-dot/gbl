package com.mclauncher;

import com.mclauncher.turbo.BadNet;
import com.mclauncher.turbo.TurboConfig;

/**
 * 1.6.9 垃圾网重试策略纯逻辑单测（不联网、不落盘、不碰 JavaFX）。
 *
 * <p>跑法：{@code java -cp <classes> com.mclauncher.BadNetUnitTest}
 * 退出码 0 = 全过，1 = 有失败（逐条打印）。
 */
public final class BadNetUnitTest {
    private static int pass;
    private static final java.util.List<String> fails = new java.util.ArrayList<>();

    public static void main(String[] args) {
        testAttempts();
        testBackoffSequence();
        testBackoffCap();
        testRateLimit();
        testStatus();
        testWiring();
        System.out.println("=== BadNetUnitTest pass=" + pass + " fail=" + fails.size() + " ===");
        for (String f : fails) {
            System.out.println("FAIL " + f);
        }
        if (!fails.isEmpty()) {
            System.exit(1);
        }
    }

    private static void ck(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
        } else {
            fails.add(name + " | " + detail);
        }
        System.out.println((ok ? "PASS " : "FAIL ") + name + " | " + detail);
    }

    private static void testAttempts() {
        ck("badnet/次数对齐HMCL的5次", BadNet.MAX_ATTEMPTS == 5,
                "MAX_ATTEMPTS=" + BadNet.MAX_ATTEMPTS);
    }

    private static void testBackoffSequence() {
        long[] want = {500L, 1000L, 2000L, 4000L, 8000L};
        StringBuilder sb = new StringBuilder();
        boolean ok = true;
        for (int i = 0; i < want.length; i++) {
            long got = BadNet.backoffMs(i);
            sb.append(i).append(':').append(got).append(" ");
            ok &= got == want[i];
        }
        ck("badnet/指数退避500到8000", ok, sb.toString());
    }

    private static void testBackoffCap() {
        long high = BadNet.backoffMs(6);
        long neg = BadNet.backoffMs(-3);
        ck("badnet/退避封顶且负次数安全",
                high == BadNet.MAX_BACKOFF_MS && neg == BadNet.BASE_BACKOFF_MS,
                "high=" + high + " neg=" + neg);
    }

    private static void testRateLimit() {
        long fromHeader = BadNet.rateLimitBackoffMs(12_000L, 0);
        long huge = BadNet.rateLimitBackoffMs(9_999_999L, 0);
        long tiny = BadNet.rateLimitBackoffMs(100L, 0);
        long auto = BadNet.rateLimitBackoffMs(0L, 2);
        ck("badnet/429退避尊重Retry-After并夹在1到20秒",
                fromHeader == 12_000L && huge == BadNet.MAX_RATE_LIMIT_MS
                        && tiny == 1_000L && auto == 6_000L,
                "header=" + fromHeader + " huge=" + huge + " tiny=" + tiny + " auto=" + auto);
    }

    private static void testStatus() {
        boolean ok = BadNet.retryableStatus(200) && BadNet.retryableStatus(206)
                && BadNet.retryableStatus(408) && BadNet.retryableStatus(416)
                && BadNet.retryableStatus(425) && BadNet.retryableStatus(429)
                && BadNet.retryableStatus(500) && BadNet.retryableStatus(503)
                && !BadNet.retryableStatus(404) && !BadNet.retryableStatus(403)
                && !BadNet.retryableStatus(400);
        boolean fatal = BadNet.fatalStatus(404) && BadNet.fatalStatus(403)
                && BadNet.fatalStatus(400) && !BadNet.fatalStatus(429)
                && !BadNet.fatalStatus(503) && !BadNet.fatalStatus(200);
        ck("badnet/4xx永久错不重试·5xx与429重试", ok && fatal,
                "retryable=" + ok + " fatal=" + fatal);
    }

    private static void testWiring() {
        boolean ok = FileFetch.RETRY == BadNet.MAX_ATTEMPTS
                && TurboConfig.RECHECK_EVERY > 0;
        ck("badnet/FileFetch接入统一重试次数", ok,
                "FileFetch.RETRY=" + FileFetch.RETRY + " recheck=" + TurboConfig.RECHECK_EVERY);
    }

    private BadNetUnitTest() {
    }
}
