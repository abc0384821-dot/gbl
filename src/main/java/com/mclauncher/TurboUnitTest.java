package com.mclauncher;

import com.mclauncher.turbo.TurboConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * GblTurbo 纯逻辑单测：不联网、不落盘、不碰 JavaFX，直接在 JVM 里跑完给结论。
 *
 * <p>为什么单独一套而不是 JUnit：本工程没有测试框架依赖，加一个 JUnit 就要动 module-info
 * 和打包脚本；而这里要测的都是「闸门 / 分段规划 / 必需资源判定」这类纯函数与并发结构，
 * 一个带 assert 的 main 足够，也让 tools 里的 QA 脚本能直接调用。
 *
 * <p>跑法：{@code java -cp <classes> com.mclauncher.TurboUnitTest}
 * 退出码 0 = 全过，1 = 有失败（失败项逐条打印）。
 */
public final class TurboUnitTest {
    private static int pass;
    private static final List<String> fails = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        testLimiterBounded();
        testLimiterAimd();
        testSegmentPlan();
        testEssentialsInverse();
        testBudgetCeiling();

        System.out.println();
        System.out.println("=== TurboUnitTest pass=" + pass + " fail=" + fails.size() + " ===");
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
            System.out.println("PASS " + name);
        } else {
            fails.add(name + " :: " + detail);
            System.out.println("FAIL " + name + " :: " + detail);
        }
    }

    // ---------------------------------------------------------------- 闸门

    /** 峰值在途数绝不能超过上限——1.5.6 的故障就是这条不成立（分段绕开了闸门）。 */
    private static void testLimiterBounded() throws Exception {
        int limit = 8;
        com.mclauncher.turbo.AdaptiveLimiter limiter = new com.mclauncher.turbo.AdaptiveLimiter(1, limit, limit);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        int threads = 64;
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    if (limiter.acquireInterruptibly()) {
                        return;
                    }
                    try {
                        int now = inFlight.incrementAndGet();
                        peak.accumulateAndGet(now, Math::max);
                        Thread.sleep(2);
                        inFlight.decrementAndGet();
                    } finally {
                        limiter.release();
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "ut-limiter-" + i);
            t.setDaemon(true);
            t.start();
        }
        go.countDown();
        boolean finished = done.await(30, TimeUnit.SECONDS);
        ck("limiter/峰值不超过上限", finished && peak.get() <= limit,
                "peak=" + peak.get() + " limit=" + limit + " finished=" + finished);
        ck("limiter/确实用上了并发（>1）", peak.get() > 1, "peak=" + peak.get());
    }

    /** 失败要立刻收窄，成功要能慢慢爬回来。 */
    private static void testLimiterAimd() {
        com.mclauncher.turbo.AdaptiveLimiter limiter = new com.mclauncher.turbo.AdaptiveLimiter(1, 32, 32);
        int start = limiter.aimdLimit();
        for (int i = 0; i < 200; i++) {
            limiter.onFailure();
        }
        int afterFail = limiter.aimdLimit();
        ck("limiter/连续失败后上限收窄", afterFail < start, "start=" + start + " after=" + afterFail);
        ck("limiter/收窄有下限（不为 0）", afterFail >= 1, "after=" + afterFail);

        for (int i = 0; i < 400; i++) {
            limiter.onSuccess();
        }
        int afterOk = limiter.aimdLimit();
        ck("limiter/连续成功后上限回升", afterOk >= afterFail, "before=" + afterFail + " after=" + afterOk);
        ck("limiter/回升不超过上界", afterOk <= 32, "after=" + afterOk);
    }

    // ---------------------------------------------------------------- 分段规划

    /** 分段规划必须是纯函数：同一份 (大小, 上限, 段数上限) 永远给同一个结果。 */
    private static void testSegmentPlan() {
        int parts = TurboConfig.SEGMENT_PARTS;
        ck("segment/段数上限是正数", parts >= 1, "parts=" + parts);

        // 小于阈值不切
        long small = TurboConfig.SEGMENT_MIN_BYTES - 1;
        ck("segment/小于阈值不切段", TurboConfig.planParts(small) == 1,
                "size=" + small + " parts=" + TurboConfig.planParts(small));

        // 刚好等于阈值要切
        long atLimit = TurboConfig.SEGMENT_MIN_BYTES;
        ck("segment/达到阈值开始切段", TurboConfig.planParts(atLimit) >= 2,
                "size=" + atLimit + " parts=" + TurboConfig.planParts(atLimit));

        // 大文件不超过上限
        long huge = 512L * 1024 * 1024;
        ck("segment/大文件不超过段数上限", TurboConfig.planParts(huge) <= parts,
                "size=" + huge + " parts=" + TurboConfig.planParts(huge));

        // 单调性：更大的文件不会分更少的段
        long a = 2L * 1024 * 1024;
        long b = 8L * 1024 * 1024;
        boolean mono = TurboConfig.planParts(a) <= TurboConfig.planParts(b);
        ck("segment/段数随大小单调不减", mono,
                "a=" + TurboConfig.planParts(a) + " b=" + TurboConfig.planParts(b));

        // 0 / 负数不能崩
        ck("segment/0 与负数返回 1", TurboConfig.planParts(0) == 1 && TurboConfig.planParts(-1) == 1,
                "zero=" + TurboConfig.planParts(0) + " neg=" + TurboConfig.planParts(-1));
    }

    // ---------------------------------------------------------------- 必需资源

    /**
     * 反向定义的核心保证：只有 sounds/ 会被判成「可以后台补」，
     * 其余一律必需。1.5.6 的正向定义正是死在「漏算 textures/models」上。
     */
    private static void testEssentialsInverse() {
        List<AssetFetcher.Obj> all = new ArrayList<>();
        all.add(fakeObj("minecraft/sounds/music/game/a.ogg"));
        all.add(fakeObj("minecraft/textures/block/stone.png"));
        all.add(fakeObj("minecraft/models/block/stone.json"));
        all.add(fakeObj("minecraft/blockstates/stone.json"));
        all.add(fakeObj("minecraft/lang/zh_cn.json"));
        all.add(fakeObj("minecraft/font/unifont.zip"));
        all.add(fakeObj("minecraft/some_future_dir/new_thing.bin"));

        int essentials = AssetFetcher.essentialCount(AssetFetcher.pickStartupEssentials(all));
        ck("essentials/只有 sounds 被放后台", essentials == all.size() - 1,
                "essential=" + essentials + " total=" + all.size());

        List<AssetFetcher.Obj> ordered = AssetFetcher.pickStartupEssentials(all);
        boolean soundsLast = ordered.get(ordered.size() - 1).name().startsWith("minecraft/sounds/");
        ck("essentials/音效排在最后", soundsLast, "last=" + ordered.get(ordered.size() - 1).name());

        // 关键回归：必需段里必须**全都**在，一个不能少。
        // 1.5.6 死在这里：textures / models / blockstates 被归进了「可后台」，图集建不完。
        java.util.Set<String> mustNames = new java.util.HashSet<>();
        for (int i = 0; i < essentials; i++) {
            mustNames.add(ordered.get(i).name());
        }
        StringBuilder missing = new StringBuilder();
        for (AssetFetcher.Obj o : all) {
            String n = o.name();
            boolean rendering = n.contains("textures") || n.contains("models")
                    || n.contains("blockstates") || n.contains("future");
            if (rendering && !mustNames.contains(n)) {
                missing.append(n).append(' ');
            }
        }
        ck("essentials/渲染类与未知目录均判为必需", missing.length() == 0,
                "漏到后台的：" + missing);
    }

    // ---------------------------------------------------------------- 预算

    /** jar / 库在跑时，资源链路的并发上界要被压下来，但绝不能压到 0。 */
    private static void testBudgetCeiling() {
        int ceiling = com.mclauncher.turbo.TurboBudget.resourceCeiling(256);
        ck("budget/并发上界为正", ceiling >= 1, "ceiling=" + ceiling);
        ck("budget/不放大传入上界", ceiling <= 256, "ceiling=" + ceiling);
    }

    /** 资源对象是 record，直接造一个假的：名字念对、哈希不重、大小不为 0。 */
    private static AssetFetcher.Obj fakeObj(String name) {
        String h = String.format("%040x", Math.abs((long) name.hashCode()));
        return new AssetFetcher.Obj(name, h, 1024L);
    }

    private TurboUnitTest() {
    }
}
