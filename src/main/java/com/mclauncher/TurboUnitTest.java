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
        testSegmentLayout();
        testEssentialsInverse();
        testBudgetCeiling();
        testSchedulerTicketBalance();
        testSchedulerCapNotExceeded();
        testSchedulerCeilDefault();
        testSchedulerDescribe();
        testCeilingGoodputRamp();
        testCeilingPlateauLocks();
        testCeilingGoodputDrop();
        testCeilingIdleDoesNotDecide();
        testLimiterLimitedLinkConverges();
        testLimiterLowGoodputAloneIsNotLimited();
        testLimiterPinsOnlyWhenConcurrencySpread();
        testLimiterWarmupWindowIsNotEvidence();
        testLimiterPinnedIgnoresLowRun();
        testLimiterAuditLiftsWhenLinkRecovered();
        testLimiterAuditKeepsPinWhenStillLimited();
        testLimiterAuditSkipsWhenConcurrencyLow();
        testLimiterRecoversAfterUnthrottle();
        testLimiterGateRespectsHardMax();
        testSegmentPlan();
        testAssetPartsAdaptive();
        testSegmentResumeAndReject();
        testSegmentResumeWithoutEtag();
        testSegmentRejectsCorrupt();
        testSegmentCommitAndDiscard();
        testSegmentSingleFallback();
        testSoundGate();
        testCoreLayout();
        testVerifyLedger();
        testThroughputMeter();
        testThroughputWindowExpires();
        testThroughputIgnoresGarbage();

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
        com.mclauncher.turbo.AdaptiveLimiter limiter = new com.mclauncher.turbo.AdaptiveLimiter(1, 32, 32, true);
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

        // ★1.6 回归：段数绝不能超过「存储实现的硬上限」——上面那条拿 SEGMENT_PARTS 自己当上限，
        // 是自证，抓不到「配置被抬到 32、SegmentStore 只有 8」这类两边不同步。
        // 1.6 开发期真的踩过：SEGMENT_PARTS 误用 clampInflight（下界 32）求值成 32，
        // open() 又把 count 夹回 8，调用方按下标取号 → ArrayIndexOutOfBoundsException: Index 8
        // out of bounds for length 8，每个 ≥2 MiB 的对象都先炸一次再回退重下。
        int hard = com.mclauncher.turbo.SegmentStore.MAX_PARTS;
        ck("segment/段数不超过 SegmentStore 硬上限（8）",
                TurboConfig.SEGMENT_PARTS <= hard
                        && TurboConfig.planParts(huge) <= hard
                        && TurboConfig.planParts(Long.MAX_VALUE) <= hard,
                "cfg=" + TurboConfig.SEGMENT_PARTS + " huge=" + TurboConfig.planParts(huge)
                        + " max=" + TurboConfig.planParts(Long.MAX_VALUE) + " hard=" + hard);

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

    // ---------------------------------------------------------------- 资源侧段数自适应

    /**
     * 1.6.1：资源侧段数按<b>实测吞吐</b>自适应（档位 1 / 2 / 4 / 8，每次只走一档 + 20% 死区）。
     *
     * <p>全部只压纯函数（{@code planAssetPartsFor} / {@code nextAssetPartsTier} /
     * {@code planAssetPartsForTier}），不联网、不落盘、不动全局状态，
     * 因此可以反复跑而互不影响。这是 1.6「8 路 Range 打在限速 CDN 上把全量拖慢一倍」那次的回归闸，
     * 其中<b>第 10 条（限速平台恒不抬档）是本改动最关键的安全线</b>：
     * 限速桶实测平台 8.93~9.53 MB/s，只要门槛 10.0 在平台之上，限速链路永远停在单流。
     */
    private static void testAssetPartsAdaptive() {
        final long mib64 = 64L << 20;
        final long gib1 = 1L << 30;
        final int max = com.mclauncher.turbo.SegmentStore.MAX_PARTS;

        // ① 没有采样 → 单流。启动最初几秒 EWMA 还是 0，绝不能因此就开始分段。
        int noSample = TurboConfig.planAssetPartsFor(0.0, mib64, 0);
        ck("asset/无采样默认单流", noSample == 1, "mbps=0.0 parts=" + noSample);

        // ② 负值与 NaN 按 1 段：坏采样（计时异常 / 除零）不许变成「很多段」。
        int negative = TurboConfig.planAssetPartsFor(-1.0, mib64, 0);
        int nan = TurboConfig.planAssetPartsFor(Double.NaN, mib64, 0);
        ck("asset/负值与 NaN 按 1 段", negative == 1 && nan == 1,
                "neg=" + negative + " nan=" + nan);

        // ③ ~ ⑤ 三档门槛的两侧：内侧一档、外侧不抬（含边界正好等于门槛的那一侧）。
        int below10 = TurboConfig.planAssetPartsFor(9.99, mib64, 0);
        int at10 = TurboConfig.planAssetPartsFor(10.0, mib64, 0);
        ck("asset/阈值 10 两侧", below10 == 1 && at10 == 2,
                "9.99=" + below10 + " 10.0=" + at10);

        int below15 = TurboConfig.planAssetPartsFor(14.99, mib64, 0);
        int at15 = TurboConfig.planAssetPartsFor(15.0, mib64, 0);
        ck("asset/阈值 15 两侧", below15 == 2 && at15 == 4,
                "14.99=" + below15 + " 15.0=" + at15);

        int below20 = TurboConfig.planAssetPartsFor(19.99, mib64, 0);
        int at20 = TurboConfig.planAssetPartsFor(20.0, mib64, 0);
        ck("asset/阈值 20 两侧", below20 == 4 && at20 == 8,
                "19.99=" + below20 + " 20.0=" + at20);

        // ⑥ 死区带内不降档：14.9（4 档下沿 12.0 之上）/ 11.9（2 档下沿 8.0 之上）/ 19.9（8 档下沿 16.0 之上）
        boolean holdInBand = TurboConfig.nextAssetPartsTier(14.9, 4) == 4
                && TurboConfig.nextAssetPartsTier(11.9, 2) == 2
                && TurboConfig.nextAssetPartsTier(9.9, 1) == 1
                && TurboConfig.nextAssetPartsTier(19.9, 8) == 8;
        ck("asset/滞回带内不降档", holdInBand,
                "14.9@4=" + TurboConfig.nextAssetPartsTier(14.9, 4)
                        + " 11.9@2=" + TurboConfig.nextAssetPartsTier(11.9, 2)
                        + " 9.9@1=" + TurboConfig.nextAssetPartsTier(9.9, 1)
                        + " 19.9@8=" + TurboConfig.nextAssetPartsTier(19.9, 8));

        // ⑦ 跌破下沿才降一档：11.9 跌破 4 档下沿 12.0 / 7.9 跌破 2 档下沿 8.0 / 15.9 跌破 8 档下沿 16.0
        boolean stepDown = TurboConfig.nextAssetPartsTier(11.9, 4) == 2
                && TurboConfig.nextAssetPartsTier(7.9, 2) == 1
                && TurboConfig.nextAssetPartsTier(15.9, 8) == 4;
        ck("asset/跌破下沿才降一档", stepDown,
                "11.9@4=" + TurboConfig.nextAssetPartsTier(11.9, 4)
                        + " 7.9@2=" + TurboConfig.nextAssetPartsTier(7.9, 2)
                        + " 15.9@8=" + TurboConfig.nextAssetPartsTier(15.9, 8));

        // ⑧ 单拍尖峰只升一档：这就是「斜坡保险」——500 MB/s 也不许从 1 直接弹到 8。
        boolean singleStep = TurboConfig.nextAssetPartsTier(500.0, 1) == 2
                && TurboConfig.nextAssetPartsTier(500.0, 4) == 8
                && TurboConfig.nextAssetPartsTier(1e6, 1) == 2;
        ck("asset/单拍尖峰只升一档", singleStep,
                "500@1=" + TurboConfig.nextAssetPartsTier(500.0, 1)
                        + " 500@4=" + TurboConfig.nextAssetPartsTier(500.0, 4)
                        + " 1e6@1=" + TurboConfig.nextAssetPartsTier(1e6, 1));

        // ⑨ 连续低样本逐档回落：链路变慢是一拍一拍退回去的，不是一步到底。
        int tier = 8;
        StringBuilder trail = new StringBuilder("8");
        for (int i = 0; i < 3; i++) {
            tier = TurboConfig.nextAssetPartsTier(3.0, tier);
            trail.append("->").append(tier);
        }
        ck("asset/连续低样本逐档回落", tier == 1, "trail=" + trail);

        // ⑩ ★本改动最关键的一条：限速平台（8.93~9.53 MB/s）恒不抬档。
        // 1.6 的事故就是资源侧在限速链路上开了 8 段，每请求 p50 920ms→8.8s。门槛 10.0 在平台之上，
        // 任何限速链路都必须停在单流；这条一旦红，等于把 1.6 事故重新放出来。
        int limited = 1;
        StringBuilder limitedTrail = new StringBuilder("1");
        for (double sample : new double[]{8.9, 9.5, 9.53}) {
            limited = TurboConfig.nextAssetPartsTier(sample, limited);
            limitedTrail.append("@").append(sample).append("->").append(limited);
        }
        ck("asset/限速平台恒不抬档", limited == 1, "trail=" + limitedTrail);

        // ⑪ env 覆盖压过自适应：写了正数就完全跳过实测，写 1 即回退到 1.6 的单流。
        boolean envWins = TurboConfig.planAssetPartsFor(500.0, mib64, 3) == 3
                && TurboConfig.planAssetPartsFor(0.5, mib64, 8) == 8
                && TurboConfig.planAssetPartsFor(500.0, mib64, 99) == 8
                && TurboConfig.planAssetPartsFor(500.0, mib64, 1) == 1;
        ck("asset/env 覆盖压过自适应", envWins,
                "3=" + TurboConfig.planAssetPartsFor(500.0, mib64, 3)
                        + " 8=" + TurboConfig.planAssetPartsFor(0.5, mib64, 8)
                        + " 99=" + TurboConfig.planAssetPartsFor(500.0, mib64, 99)
                        + " 1=" + TurboConfig.planAssetPartsFor(500.0, mib64, 1));

        // ⑫ size 边界：差 1 字节仍是单流（2 MiB 门槛），刚好到门槛就能按档切满 8 段。
        long justBelow = TurboConfig.SEGMENT_MIN_BYTES - 1;
        int belowMin = TurboConfig.planAssetPartsFor(20.0, justBelow, 0);
        int atMin = TurboConfig.planAssetPartsFor(20.0, TurboConfig.SEGMENT_MIN_BYTES, 0);
        int huge = TurboConfig.planAssetPartsFor(20.0, Long.MAX_VALUE, 0);
        ck("asset/size 边界", belowMin == 1 && atMin == 8 && huge == 8,
                "below=" + belowMin + " at=" + atMin + " huge=" + huge);

        // ⑬ 硬上限 8：跟 SegmentStore.MAX_PARTS 绑死（1.6 那次 ArrayIndexOutOfBounds 的回归闸）。
        int gig = TurboConfig.planAssetPartsFor(500.0, gib1, 0);
        int forcedHigh = TurboConfig.planAssetPartsFor(500.0, gib1, 64);
        ck("asset/硬上限 8", gig <= max && forcedHigh == max,
                "gig=" + gig + " forced64=" + forcedHigh + " max=" + max);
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

    // ---------------------------------------------------------------- 统一调度面

    /** 在途计数必须是「真计数」：拿一个名额 +1、还回去归 0，绝不虚报。 */
    private static void testSchedulerTicketBalance() throws Exception {
        int before = com.mclauncher.turbo.TurboScheduler.inFlight();
        com.mclauncher.turbo.TurboScheduler.Ticket ticket =
                com.mclauncher.turbo.TurboScheduler.acquire(com.mclauncher.turbo.TurboScheduler.Lane.MOD);
        int during = com.mclauncher.turbo.TurboScheduler.inFlight();
        ticket.close();
        ticket.close();   // 幂等：重复关闭绝对不能多还一个名额
        int after = com.mclauncher.turbo.TurboScheduler.inFlight();
        ck("scheduler/在途计数 0→1→0 且 close 幂等", before == 0 && during == 1 && after == 0,
                "before=" + before + " during=" + during + " after=" + after);
    }

    /**
     * 同一车道连续取名额，到上限就不许再多给。
     *
     * <p>做法：先把上限个名额全占住，再从另一个线程取第 N+1 个——它必须<b>停在那儿</b>
     * （300ms 内回不来），还掉一个之后必须能立刻拿到。这条是 1.5.6「峰值冲到 2048 条」的回归闸。
     */
    private static void testSchedulerCapNotExceeded() throws Exception {
        // ★1.6：这里不能用 IN_FLIGHT_CEIL 当上限。真正的放行上限是
        // min(AIMD 天花板, TurboBudget.cap())，而 TurboBudget.cap() 只在吞吐采样线程里被
        // setCap 抬起来；单测里没有采样线程，它就停在起点 32。以前默认值也是 32 所以两边一致，
        // 默认值改回 256 之后第 33 次 acquire 会永久阻塞（实测整条单测挂住 23 分钟）。
        int cap = Math.min(TurboConfig.IN_FLIGHT_CEIL, com.mclauncher.turbo.TurboBudget.cap());
        List<com.mclauncher.turbo.TurboScheduler.Ticket> held = new ArrayList<>(cap);
        for (int i = 0; i < cap; i++) {
            held.add(com.mclauncher.turbo.TurboScheduler.acquire(
                    com.mclauncher.turbo.TurboScheduler.Lane.MOD));
        }
        int atCap = com.mclauncher.turbo.TurboScheduler.inFlight();
        CountDownLatch extra = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            com.mclauncher.turbo.TurboScheduler.Ticket t =
                    com.mclauncher.turbo.TurboScheduler.acquire(com.mclauncher.turbo.TurboScheduler.Lane.MOD);
            t.close();
            extra.countDown();
        }, "ut-sched-waiter");
        waiter.setDaemon(true);
        waiter.start();
        boolean blocked = !extra.await(300, TimeUnit.MILLISECONDS);
        held.remove(held.size() - 1).close();
        boolean woke = extra.await(5, TimeUnit.SECONDS);
        for (com.mclauncher.turbo.TurboScheduler.Ticket t : held) {
            t.close();
        }
        waiter.interrupt();
        int after = com.mclauncher.turbo.TurboScheduler.inFlight();
        ck("scheduler/占满上限不再放行、归还即刻放行", atCap == cap && blocked && woke && after == 0,
                "cap=" + cap + " atCap=" + atCap + " blocked=" + blocked + " woke=" + woke
                        + " after=" + after);
    }

    /**
     * 上限默认值必须是 256。
     *
     * <p>1.6 开发期一度定 32（依据「32 并发≈97~118 req/s，48/64 不再涨」），但那条结论是在
     * <b>限速</b>链路上测的；直连实测 32 档全量 99.35 s、256 档 29.34 s（1.5.9 是 30.35 s），
     * 32 档直接是三倍慢。默认值因此回到 256，代价是限速下多开连接（p95 165），已记入发布说明。
     */
    private static void testSchedulerCeilDefault() {
        ck("scheduler/上限默认 256（直连实测 32 档会三倍慢）",
                TurboConfig.IN_FLIGHT_CEIL == 256,
                "ceil=" + TurboConfig.IN_FLIGHT_CEIL);
    }

    /** 诊断串必须能直接看出「哪条车道、多少在途、天花板多少、天花板是怎么来的」。 */
    private static void testSchedulerDescribe() {
        String text = com.mclauncher.turbo.TurboScheduler.describe();
        ck("scheduler/describe 含 lane 与 ceil", text.contains("lane=") && text.contains("ceil="),
                "describe=" + text);
        // 基线跟着默认值走（1.6 定 256）：这里断言「有基线字段且等于当前默认」，不写死数字，
        // 免得下次调默认值又要改一遍测试。
        ck("scheduler/describe 含 ceiling 来源与基线",
                text.contains("ceilSrc=") && text.contains("base=" + TurboConfig.IN_FLIGHT_CEIL),
                "describe=" + text);
    }

    // ---------------------------------------------------------------- 吞吐驱动的上限

    /** 总吞吐每拍 +8%（还没到平台）→ 每拍 ×1.5，能一路爬到 96 以上。 */
    private static void testCeilingGoodputRamp() {
        com.mclauncher.turbo.AdaptiveLimiter limiter = new com.mclauncher.turbo.AdaptiveLimiter(1, 32, 32, true);
        double mbps = 24.0;
        StringBuilder trail = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            int c = limiter.ceiling();
            trail.append(c).append("->");
            limiter.onWindow(c, mbps);
            mbps *= 1.08;
        }
        ck("ceiling/吞吐每拍 +8% 能爬到 96 以上",
                limiter.ceiling() > 96 && limiter.aimdLimit() == limiter.ceiling(),
                "trail=" + trail + " ceiling=" + limiter.ceiling());
    }

    /** 吞吐被限速桶钉死（9.4/9.4/9.3/9.3）→ 三拍判平台，锁在 32，之后即使变快 60s 内也不再涨。 */
    private static void testCeilingPlateauLocks() {
        com.mclauncher.turbo.AdaptiveLimiter limiter = new com.mclauncher.turbo.AdaptiveLimiter(1, 32, 32, true);
        double[] seq = {9.4, 9.4, 9.3, 9.3};
        for (double g : seq) {
            limiter.onWindow(limiter.ceiling(), g);
        }
        int locked = limiter.ceiling();
        limiter.onWindow(locked, 30.0);   // 突然变快也不许再涨
        ck("ceiling/吞吐钉死三拍锁 32 且 60s 内不再上探",
                locked == 32 && limiter.ceiling() == 32
                        && "plateau".equals(limiter.ceilingSource()),
                "locked=" + locked + " now=" + limiter.ceiling() + " src=" + limiter.ceilingSource());
    }

    /** 吞吐掉到峰值 85% 以下且环比 -20% → ×0.7 回落，limit 同步压到新上限。 */
    private static void testCeilingGoodputDrop() {
        com.mclauncher.turbo.AdaptiveLimiter limiter = new com.mclauncher.turbo.AdaptiveLimiter(1, 32, 32, true);
        limiter.onWindow(32, 24.0);          // 基数
        limiter.onWindow(32, 26.0);          // +8.3% 连续第 1 拍
        limiter.onWindow(32, 28.5);          // +9.6% 连续第 2 拍 → 上探 48
        int probed = limiter.ceiling();
        limiter.onWindow(probed, 21.0);      // 环比 -26% 且 < 28.5*0.85 → 回落
        ck("ceiling/吞吐跌两成才回落",
                probed == 48 && limiter.ceiling() == 34
                        && limiter.aimdLimit() <= limiter.ceiling()
                        && "throttle-down".equals(limiter.ceilingSource()),
                "probed=" + probed + " ceiling=" + limiter.ceiling()
                        + " limit=" + limiter.aimdLimit() + " src=" + limiter.ceilingSource());
    }

    /** 零字节拍不决策：空转既不判平台，也不回落。 */
    private static void testCeilingIdleDoesNotDecide() {
        com.mclauncher.turbo.AdaptiveLimiter limiter = new com.mclauncher.turbo.AdaptiveLimiter(1, 32, 32, true);
        for (int i = 0; i < 10; i++) {
            limiter.onWindow(32, 0.0);
        }
        ck("ceiling/零字节拍不决策",
                limiter.ceiling() == 32 && "baseline".equals(limiter.ceilingSource()),
                "ceiling=" + limiter.ceiling() + " src=" + limiter.ceilingSource());
    }

    /** 可控时钟：把「3 秒后才试探」虚拟推进，生产路径不塞 sleep。 */
    private static final class FakeClock implements java.util.function.LongSupplier {
        private long now;

        FakeClock(long start) {
            this.now = start;
        }

        @Override
        public long getAsLong() {
            return now;
        }

        void advance(long nanos) {
            now += nanos;
        }
    }

    /**
     * 短跑（essentials 173 个对象）跑过 6s 地板后，连续两窗就收敛到 32。
     *
     * <p>并发 167 低于 {@code ceil(cap*0.9)=173}：限速判定若压在 {@code atCeiling} 之后，
     * 每拍都在 {@code !atCeiling} 早退，一次都不收敛（首版 essentials p95 168 就是这么来的）。
     * 喂的并发 167 就是这条用例的全部意义，别改成 192。
     */
    private static void testLimiterLimitedLinkConverges() {
        com.mclauncher.turbo.AdaptiveLimiter lim = new com.mclauncher.turbo.AdaptiveLimiter(
                TurboConfig.IN_FLIGHT_FLOOR, TurboConfig.IN_FLIGHT_CEIL,
                TurboConfig.IN_FLIGHT_CEIL, true);
        FakeClock clock = new FakeClock(1_000_000_000L);
        lim.setClockForTests(clock);
        StringBuilder trail = new StringBuilder();
        com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
        lim.onWindow(167, 9.4);                     // 起跑首窗：起算 6s 时间地板
        clock.advance(6_500_000_000L);
        for (int i = 0; i < 2; i++) {
            com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
            trail.append(lim.effectiveLimit()).append('/').append(lim.ceiling()).append("->");
            lim.onWindow(167, 9.4);
            clock.advance(500_000_000L);
        }
        ck("limiter/短跑(167并发)6s 后第 2 拍收敛到 32",
                lim.ceiling() == 32 && lim.effectiveLimit() <= 32
                        && "limited".equals(lim.ceilingSource()),
                "trail=" + trail + " ceiling=" + lim.ceiling() + " eff=" + lim.effectiveLimit()
                        + " cap=" + com.mclauncher.turbo.TurboBudget.cap()
                        + " src=" + lim.ceilingSource());
    }

    /** 把闸门喂到「限速 32 档」稳态：先跑过 6s 时间地板，再连两窗 192 条 9.4 MB/s 压档。 */
    private static com.mclauncher.turbo.AdaptiveLimiter pinnedOnLimited(FakeClock clock) {
        com.mclauncher.turbo.AdaptiveLimiter lim = new com.mclauncher.turbo.AdaptiveLimiter(
                TurboConfig.IN_FLIGHT_FLOOR, TurboConfig.IN_FLIGHT_CEIL,
                TurboConfig.IN_FLIGHT_CEIL, true);
        lim.setClockForTests(clock);
        com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
        lim.onWindow(192, 9.4);                     // 起跑首窗：只用来起算时间地板
        clock.advance(6_500_000_000L);              // 越过 LIMITED_EVIDENCE_NANOS(6s)
        for (int i = 0; i < 2; i++) {               // 6s 之后仍然连续两窗才压档
            com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
            lim.onWindow(192, 9.4);
            clock.advance(500_000_000L);
        }
        return lim;
    }

    /**
     * 并发没铺开时的低吞吐不算限速：直连 32 条只有 5.2 MB/s，按吞吐判会误压到 32，
     * 而实测直连全量会因此慢 2.27 倍。判据是「并发铺开了还上不去」，不是「吞吐低」。
     */
    private static void testLimiterLowGoodputAloneIsNotLimited() {
        com.mclauncher.turbo.TurboBudget.setCap(TurboConfig.IN_FLIGHT_CEIL);
        com.mclauncher.turbo.AdaptiveLimiter lim = new com.mclauncher.turbo.AdaptiveLimiter(
                TurboConfig.IN_FLIGHT_FLOOR, TurboConfig.IN_FLIGHT_CEIL,
                TurboConfig.IN_FLIGHT_CEIL, true);
        StringBuilder trail = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            lim.onWindow(32, 5.0);
            trail.append(lim.ceiling()).append('/').append(lim.ceilingSource()).append("->");
        }
        ck("limiter/并发没铺开时低吞吐不算限速",
                lim.ceiling() == TurboConfig.IN_FLIGHT_CEIL
                        && !"limited".equals(lim.ceilingSource()),
                "trail=" + trail + " ceiling=" + lim.ceiling() + " src=" + lim.ceilingSource());
    }

    /**
     * 起跑 6s 内不判限速，6s 后还要连续两窗才压。
     *
     * <p>为什么必须有时间地板：fast 期一拍只有 500ms，前 6s 每拍都决策，所以「两窗」只等于 1s；
     * 而实测 0.3~1.3s 的窗吞吐只有 0.0~1.3MB/s（TLS 还没回来）、并发已 192 ⇒ 只靠窗数必然误压。
     */
    private static void testLimiterPinsOnlyWhenConcurrencySpread() {
        FakeClock clock = new FakeClock(1_000_000_000L);
        com.mclauncher.turbo.TurboBudget.setCap(TurboConfig.IN_FLIGHT_CEIL);
        com.mclauncher.turbo.AdaptiveLimiter lim = new com.mclauncher.turbo.AdaptiveLimiter(
                TurboConfig.IN_FLIGHT_FLOOR, TurboConfig.IN_FLIGHT_CEIL,
                TurboConfig.IN_FLIGHT_CEIL, true);
        lim.setClockForTests(clock);
        lim.onWindow(190, 8.4);
        lim.onWindow(190, 8.4);                     // 起跑期两窗（t 未动）：地板未到，不压
        int inWarmup = lim.ceiling();
        String warmupSrc = lim.ceilingSource();
        clock.advance(6_500_000_000L);              // 越过 LIMITED_EVIDENCE_NANOS(6s)
        lim.onWindow(190, 8.4);
        lim.onWindow(190, 8.4);                     // 6s 后连续两窗：压 32
        ck("limiter/起跑 6s 内不判限速、6s 后连两窗才压",
                inWarmup != 32 && !"limited".equals(warmupSrc)
                        && lim.ceiling() == 32 && "limited".equals(lim.ceilingSource()),
                "inWarmup=" + inWarmup + "/" + warmupSrc + " ceiling=" + lim.ceiling()
                        + " src=" + lim.ceilingSource() + " auditAt=" + lim.auditAtNanos());
    }

    /** 起跑期 0.5/1.3 MB/s（并发已 192）不许当链路证据；直连就靠这条不被误压。 */
    private static void testLimiterWarmupWindowIsNotEvidence() {
        FakeClock clock = new FakeClock(1_000_000_000L);
        com.mclauncher.turbo.TurboBudget.setCap(TurboConfig.IN_FLIGHT_CEIL);
        com.mclauncher.turbo.AdaptiveLimiter lim = new com.mclauncher.turbo.AdaptiveLimiter(
                TurboConfig.IN_FLIGHT_FLOOR, TurboConfig.IN_FLIGHT_CEIL,
                TurboConfig.IN_FLIGHT_CEIL, true);
        lim.setClockForTests(clock);
        lim.onWindow(192, 0.5);                 // 0.3~1.3s 那几窗的真实量级
        clock.advance(500_000_000L);
        lim.onWindow(192, 1.3);
        clock.advance(500_000_000L);
        lim.onWindow(192, 8.5);                 // 首字节回来
        ck("limiter/起跑期低吞吐不压档（直连误判场景）",
                lim.ceiling() == TurboConfig.IN_FLIGHT_CEIL
                        && !"limited".equals(lim.ceilingSource()),
                "ceiling=" + lim.ceiling() + " src=" + lim.ceilingSource()
                        + " lowRunPending=" + lim.auditAtNanos());
    }

    /** 压档之后停在 32 的窗口不受 lowRun 影响：不重复压、不推迟已排好的复核。 */
    private static void testLimiterPinnedIgnoresLowRun() {
        FakeClock clock = new FakeClock(1_000_000_000L);
        com.mclauncher.turbo.AdaptiveLimiter lim = pinnedOnLimited(clock);
        long auditAfterPin = lim.auditAtNanos();
        StringBuilder trail = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
            lim.onWindow(32, 7.6);              // 32 档低吞吐：并发没铺开，走 else 清 lowRun
            trail.append(lim.ceiling()).append('/').append(lim.ceilingSource()).append("->");
        }
        ck("limiter/压档后停 32 不受 lowRun 影响",
                lim.ceiling() == 32 && "limited".equals(lim.ceilingSource())
                        && auditAfterPin > 0L && lim.auditAtNanos() == auditAfterPin,
                "trail=" + trail + " auditAfterPin=" + auditAfterPin
                        + " auditNow=" + lim.auditAtNanos());
    }

    /** 复核窗口跑得动（190 条 12.7 MB/s）⇒ 限速已解除，整档放开、交回常规 AIMD。 */
    private static void testLimiterAuditLiftsWhenLinkRecovered() {
        FakeClock clock = new FakeClock(1_000_000_000L);
        com.mclauncher.turbo.AdaptiveLimiter lim = pinnedOnLimited(clock);
        clock.advance(20_500_000_000L);             // 越过首次宽限 AUDIT_GRACE_NANOS(20s)
        com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
        lim.onWindow(lim.effectiveLimit(), 8.4);    // 到点：整档放开一个复核窗
        int lifted = lim.ceiling();
        String liftedSrc = lim.ceilingSource();
        com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
        lim.onWindow(190, 12.7);                    // 复核结算：能跑到 12.7 ⇒ 恢复
        ck("limiter/复核窗口跑得动就解除压档（audit-up）",
                lifted > 32 && "audit".equals(liftedSrc)
                        && "audit-up".equals(lim.ceilingSource())
                        && lim.effectiveLimit() > 32,
                "lifted=" + lifted + " liftSrc=" + liftedSrc + " ceiling=" + lim.ceiling()
                        + " src=" + lim.ceilingSource() + " eff=" + lim.effectiveLimit());
    }

    /** 复核窗口仍上不去（8.4 < 10）⇒ 继续压 32，且下一轮间隔 60s 而不是首次的 20s。 */
    private static void testLimiterAuditKeepsPinWhenStillLimited() {
        FakeClock clock = new FakeClock(1_000_000_000L);
        com.mclauncher.turbo.AdaptiveLimiter lim = pinnedOnLimited(clock);
        long firstAudit = lim.auditAtNanos();
        clock.advance(20_500_000_000L);
        com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
        lim.onWindow(lim.effectiveLimit(), 8.4);    // 到点：放开一窗
        int lifted = lim.ceiling();
        com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
        lim.onWindow(190, 8.4);                     // 结算：还是 8.4 ⇒ 探不动
        ck("limiter/复核窗口仍上不去就继续压 32（下一轮 60s）",
                lifted > 32 && lim.ceiling() == 32
                        && "limited".equals(lim.ceilingSource())
                        && lim.auditAtNanos() > firstAudit + 30_000_000_000L,
                "lifted=" + lifted + " ceiling=" + lim.ceiling() + " src=" + lim.ceilingSource()
                        + " firstAudit=" + firstAudit + " nextAudit=" + lim.auditAtNanos());
    }

    /**
     * 复核窗并发只有个位数（收尾期）时不许结算：那条 0.3MB/s 证明不了链路，
     * 结算成「限速」会把下一个任务卡在 32 直到下一次复核。
     */
    private static void testLimiterAuditSkipsWhenConcurrencyLow() {
        FakeClock clock = new FakeClock(1_000_000_000L);
        com.mclauncher.turbo.AdaptiveLimiter lim = pinnedOnLimited(clock);
        clock.advance(20_500_000_000L);
        com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
        lim.onWindow(lim.effectiveLimit(), 9.4);    // 到点：放开一窗 → 128
        int lifted = lim.ceiling();
        long nowAfterLift = clock.getAsLong();
        com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
        lim.onWindow(5, 0.3);                       // 收尾期：只剩 5 条连接
        ck("limiter/复核窗并发不足不结算（不误压 32）",
                lifted > 32 && lim.ceiling() == lifted
                        && !"limited".equals(lim.ceilingSource())
                        && lim.auditAtNanos() >= nowAfterLift + 59_000_000_000L,
                "lifted=" + lifted + " ceiling=" + lim.ceiling() + " src=" + lim.ceilingSource()
                        + " now=" + nowAfterLift + " nextAudit=" + lim.auditAtNanos());
    }

    /**
     * 解除限速后快链路仍可走老路：吞吐 ≥20 MB/s 时 rising 那条通道照样能爬到 96 以上。
     *
     * <p>喂 +8%/拍 的爬坡（不是常数 24.0）：{@code riseRun} 要连续两拍环比 ≥5% 才动上限。
     */
    private static void testLimiterRecoversAfterUnthrottle() {
        FakeClock clock = new FakeClock(1_000_000_000L);
        com.mclauncher.turbo.AdaptiveLimiter lim = pinnedOnLimited(clock);
        boolean converged = lim.ceiling() == 32;
        StringBuilder trail = new StringBuilder();
        int afterSecondTick = -1;
        double mbps = 24.0;
        for (int i = 0; i < 8; i++) {
            com.mclauncher.turbo.TurboBudget.setCap(lim.ceiling());
            lim.onWindow(lim.effectiveLimit(), mbps);
            trail.append(lim.ceiling()).append("->");
            if (i == 1) {
                afterSecondTick = lim.ceiling();
            }
            mbps *= 1.08;
        }
        ck("limiter/快链路仍能爬到 96 以上（probe-up）",
                converged && lim.ceiling() >= 96 && "probe-up".equals(lim.ceilingSource()),
                "converged=" + converged + " trail=" + trail
                        + " ceiling=" + lim.ceiling() + " src=" + lim.ceilingSource());
        ck("limiter/解除限速第二拍就已越过 32", afterSecondTick > 32,
                "afterSecondTick=" + afterSecondTick + " trail=" + trail);
    }

    /**
     * 硬门禁的不变式是「<b>实际放行上限</b> ≤ HARD_MAX」，不是「ceiling ≤ HARD_MAX」。
     *
     * <p>出厂 ceiling 故意保留 256（1.6.1 实测 256 档全量 29.34s 是最优档），真正封顶由
     * {@link com.mclauncher.turbo.TurboBudget#setCap(int)} 的 [4,192] 夹取完成。
     */
    private static void testLimiterGateRespectsHardMax() {
        com.mclauncher.turbo.TurboBudget.setCap(TurboConfig.IN_FLIGHT_CEIL);
        com.mclauncher.turbo.AdaptiveLimiter lim = new com.mclauncher.turbo.AdaptiveLimiter(32, 256, 256, true);
        int eff = lim.effectiveLimit();
        ck("limiter/实际放行上限不超过 HARD_MAX", eff <= 192,
                "eff=" + eff + " ceiling=" + lim.ceiling()
                        + " cap=" + com.mclauncher.turbo.TurboBudget.cap());
    }

    // ---------------------------------------------------------------- 段级续传契约

    /** 建一个临时目录里的 20MB 目标，返回 [dir, target]。 */
    private static java.nio.file.Path[] tmpTarget() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("gbl-seg-");
        return new java.nio.file.Path[]{dir, dir.resolve("big.bin")};
    }

    /** 新任务：段首尾无缝覆盖 [0,size)、sidecar 写 mode=range、已有字节为 0。 */
    private static void testSegmentLayout() throws Exception {
        java.nio.file.Path[] t = tmpTarget();
        long size = 20L * 1024 * 1024;
        com.mclauncher.turbo.SegmentStore st = com.mclauncher.turbo.SegmentStore.open(
                "https://x/big.bin", t[1], size, 8, "", null);
        boolean covered = st.start(0) == 0 && st.end(7) == size - 1 && st.have(0) == 0;
        for (int i = 1; i < 8; i++) {
            covered &= st.start(i) == st.end(i - 1) + 1;
        }
        ck("segment/段首尾无缝覆盖且 mode=range", covered && "range".equals(st.mode())
                        && java.nio.file.Files.exists(st.sidecar()),
                "start0=" + st.start(0) + " end7=" + st.end(7) + " mode=" + st.mode());
        st.discard();
    }

    /** 已有段 + 校验器一致 → 续传（have 保留）；校验器不一致 → 全清重来。 */
    private static void testSegmentResumeAndReject() throws Exception {
        java.nio.file.Path[] t = tmpTarget();
        long size = 1024 * 1024;
        var v = new com.mclauncher.turbo.SegmentStore.Validator("\"abc\"", "Mon, 01 Jan 2026 00:00:00 GMT", size);
        com.mclauncher.turbo.SegmentStore first = com.mclauncher.turbo.SegmentStore.open(
                "https://x/a.bin", t[1], size, 4, "", v);
        try (var out = first.append(0)) {
            out.write(new byte[1000]);   // 第 0 段先写 1000 字节
        }
        com.mclauncher.turbo.SegmentStore again = com.mclauncher.turbo.SegmentStore.open(
                "https://x/a.bin", t[1], size, 4, "", v);
        long kept = again.have(0);
        var bad = new com.mclauncher.turbo.SegmentStore.Validator("\"other\"", "x", size);
        com.mclauncher.turbo.SegmentStore rejected = com.mclauncher.turbo.SegmentStore.open(
                "https://x/a.bin", t[1], size, 4, "", bad);
        ck("segment/校验器一致才续传、不一致全清",
                kept == 1000 && rejected.have(0) == 0,
                "kept=" + kept + " afterReject=" + rejected.have(0));
        again.discard();
    }

    /**
     * 只有 sha1、没有 ETag 的续传（T4 探针抓到的真 bug）：
     * 竞速胜出源的响应不带 ETag，sidecar 里 etag 是空串；下一次续传时 HEAD 却拿到了 ETag。
     * 「现在有、当初没有」绝不能判成「换了文件」，否则 16MB 残片会被整份作废。
     */
    private static void testSegmentResumeWithoutEtag() throws Exception {
        java.nio.file.Path[] t = tmpTarget();
        long size = 1024 * 1024;
        String sha = "b144164540f8e6949a2e7c1332cd5a80c19549fa";
        com.mclauncher.turbo.SegmentStore first = com.mclauncher.turbo.SegmentStore.open(
                "https://x/d.bin", t[1], size, 4, sha, null);
        try (var out = first.append(0)) {
            out.write(new byte[1000]);
        }
        // ① 同 sha1、validator 仍为 null → 必须续（不能 fresh 清掉）
        long kept = com.mclauncher.turbo.SegmentStore.open(
                "https://x/d.bin", t[1], size, 4, sha, null).have(0);
        // ② sidecar 里 etag 为空，这次 HEAD 拿到了真 ETag → 仍须续（不能因「现在有」判不同）
        var later = new com.mclauncher.turbo.SegmentStore.Validator("\"real\"",
                "Mon, 01 Jan 2026 00:00:00 GMT", size);
        long keptWithEtag = com.mclauncher.turbo.SegmentStore.open(
                "https://x/d.bin", t[1], size, 4, sha, later).have(0);
        // ③ sha1 换了 → 整份重下
        long rejected = com.mclauncher.turbo.SegmentStore.open(
                "https://x/d.bin", t[1], size, 4,
                "0000000000000000000000000000000000000000", null).have(0);
        // ④ 一个凭据都没有（validator=null 且 sha1 空）→ 不敢续，全清
        com.mclauncher.turbo.SegmentStore noProof = com.mclauncher.turbo.SegmentStore.open(
                "https://x/d.bin", t[1], size, 4, sha, null);
        long blind = com.mclauncher.turbo.SegmentStore.open(
                "https://x/d.bin", t[1], size, 4, "", null).have(0);
        ck("segment/只有 sha1 也敢续、换 sha1 与零凭据都拒续",
                kept == 1000 && keptWithEtag == 1000 && rejected == 0 && blind == 0,
                "kept=" + kept + " keptWithEtag=" + keptWithEtag
                        + " rejected=" + rejected + " blind=" + blind);
        noProof.discard();
    }

    /** sidecar 坏了 / 段长越界 → 拒续（宁可重下，不拼坏文件）。 */
    private static void testSegmentRejectsCorrupt() throws Exception {
        java.nio.file.Path[] t = tmpTarget();
        long size = 1024 * 1024;
        var v = new com.mclauncher.turbo.SegmentStore.Validator("\"abc\"", "lm", size);
        com.mclauncher.turbo.SegmentStore st = com.mclauncher.turbo.SegmentStore.open(
                "https://x/c.bin", t[1], size, 4, "", v);
        java.nio.file.Files.writeString(st.sidecar(), "{not json");
        long corrupt = com.mclauncher.turbo.SegmentStore.open(
                "https://x/c.bin", t[1], size, 4, "", v).have(0);
        // 再建一次并让第 0 段超过该有的大小
        com.mclauncher.turbo.SegmentStore st2 = com.mclauncher.turbo.SegmentStore.open(
                "https://x/c.bin", t[1], size, 4, "", v);
        try (var out = st2.append(0)) {
            out.write(new byte[(int) (st2.end(0) - st2.start(0) + 1) + 1]);
        }
        long oversize = com.mclauncher.turbo.SegmentStore.open(
                "https://x/c.bin", t[1], size, 4, "", v).have(0);
        ck("segment/sidecar 损坏与段长越界都拒续", corrupt == 0 && oversize == 0,
                "corrupt=" + corrupt + " oversize=" + oversize);
        st2.discard();
    }

    /** 提交：合并 → 校 sha1 → move → 删段 → 删 sidecar；完成与取消都零残留。 */
    private static void testSegmentCommitAndDiscard() throws Exception {
        java.nio.file.Path[] t = tmpTarget();
        byte[] data = new byte[200_000];
        java.util.Random rnd = new java.util.Random(7);
        rnd.nextBytes(data);
        String sha1;
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            sha1 = sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        com.mclauncher.turbo.SegmentStore st = com.mclauncher.turbo.SegmentStore.open(
                "https://x/d.bin", t[1], data.length, 4, sha1, null);
        for (int i = 0; i < 4; i++) {
            int from = (int) st.start(i);
            int len = (int) (st.end(i) - st.start(i) + 1);
            try (var out = st.append(i)) {
                out.write(data, from, len);
            }
        }
        boolean ok = st.commit(sha1, "");
        boolean noPart = !java.nio.file.Files.exists(st.sidecar());
        for (java.nio.file.Path p : st.partFiles()) {
            noPart &= !java.nio.file.Files.exists(p);
        }
        long written = java.nio.file.Files.size(t[1]);

        com.mclauncher.turbo.SegmentStore d = com.mclauncher.turbo.SegmentStore.open(
                "https://x/e.bin", t[0].resolve("e.bin"), 1000, 4, "", null);
        try (var out = d.append(0)) {
            out.write(new byte[10]);
        }
        d.discard();
        boolean clean = !java.nio.file.Files.exists(d.sidecar()) && d.bytesHave() == 0;
        ck("segment/提交后零残留、取消后零残留",
                ok && noPart && written == data.length && clean,
                "ok=" + ok + " noPart=" + noPart + " written=" + written + " clean=" + clean);
    }

    /** 200 回落：mode 变 single、range 段全删，提交走整文件（不重复写）。 */
    private static void testSegmentSingleFallback() throws Exception {
        java.nio.file.Path[] t = tmpTarget();
        byte[] data = new byte[5000];
        java.util.Arrays.fill(data, (byte) 7);
        com.mclauncher.turbo.SegmentStore st = com.mclauncher.turbo.SegmentStore.open(
                "https://x/f.bin", t[1], data.length, 4, "", null);
        try (var out = st.append(2)) {
            out.write(new byte[100]);   // 先留一段残片，markSingle 必须清掉
        }
        st.markSingle();
        try (var out = java.nio.file.Files.newOutputStream(st.singlePart())) {
            out.write(data);
        }
        boolean rangeGone = st.have(2) == 0;
        boolean ok = st.commit("", "");
        ck("segment/200 回落走整文件且不重复写",
                "single".equals(st.mode()) && rangeGone && ok
                        && java.nio.file.Files.size(t[1]) == data.length,
                "mode=" + st.mode() + " rangeGone=" + rangeGone + " ok=" + ok);
    }

    // ---------------------------------------------------------------- 吞吐量尺

    /** 记了字节就该有速率；reset 必须把它清干净（基准复用同一进程时不 reset 就会串场）。 */
    /** 1.6：core/ 收拢——engines 与 jre 搬进 core、幂等、异步不阻塞、读取侧认新布局。 */
    private static void testCoreLayout() throws Exception {
        String oldHome = System.getProperty("java.application.home");
        String oldAppPath = System.getProperty("jpackage.app-path");
        try {
            System.clearProperty("jpackage.app-path");

            // 场景一：老布局两个目录都在，迁移后进 core/，同卷原子改名不留老目录
            java.nio.file.Path root = java.nio.file.Files.createTempDirectory("gbl-core-");
            System.setProperty("java.application.home", root.toString());
            java.nio.file.Files.createDirectories(root.resolve("engines").resolve("terracotta"));
            java.nio.file.Files.writeString(root.resolve("engines").resolve("terracotta").resolve("t.exe"), "xx");
            java.nio.file.Files.createDirectories(root.resolve("jre").resolve("bin"));
            java.nio.file.Files.writeString(root.resolve("jre").resolve("bin").resolve("java.exe"), "yyy");

            long t0 = System.nanoTime();
            com.mclauncher.CoreLayout.migrateAsync();
            long asyncMillis = (System.nanoTime() - t0) / 1_000_000L;
            String st = awaitMigration();
            com.mclauncher.CoreLayout.migrateAsync();   // 同根第二次调用必须是空操作
            String st2 = com.mclauncher.CoreLayout.state();

            java.nio.file.Path core = root.resolve("core");
            boolean engineNew = java.nio.file.Files.isRegularFile(core.resolve("engines").resolve("terracotta").resolve("t.exe"));
            boolean jreNew = java.nio.file.Files.isRegularFile(core.resolve("jre").resolve("bin").resolve("java.exe"));
            boolean legacyGone = !java.nio.file.Files.exists(root.resolve("engines"))
                    && !java.nio.file.Files.exists(root.resolve("jre"));
            boolean resolved = com.mclauncher.CoreLayout.enginesDir().equals(core.resolve("engines"))
                    && com.mclauncher.CoreLayout.jreDir().equals(core.resolve("jre"))
                    && com.mclauncher.CoreLayout.legacyEnginesDir().equals(root.resolve("engines"))
                    && com.mclauncher.CoreLayout.legacyJreDir().equals(root.resolve("jre"));
            ck("corelayout/engines+jre 收进 core、异步立即返回、读取侧认新布局",
                    asyncMillis < 1000 && "done".equals(st) && "done".equals(st2)
                            && engineNew && jreNew && legacyGone && resolved
                            && java.nio.file.Files.isRegularFile(core.resolve(".migrated")),
                    "asyncMillis=" + asyncMillis + " st=" + st + " st2=" + st2 + " engineNew=" + engineNew
                            + " jreNew=" + jreNew + " legacyGone=" + legacyGone + " resolved=" + resolved);

            // 场景二：core/engines 已有内容 → 幂等跳过，绝不覆盖老目录、绝不合并
            java.nio.file.Path root2 = java.nio.file.Files.createTempDirectory("gbl-core2-");
            System.setProperty("java.application.home", root2.toString());
            java.nio.file.Files.createDirectories(root2.resolve("engines").resolve("terracotta"));
            java.nio.file.Files.writeString(root2.resolve("engines").resolve("terracotta").resolve("old.exe"), "old");
            java.nio.file.Files.createDirectories(root2.resolve("core").resolve("engines").resolve("terracotta"));
            java.nio.file.Files.writeString(root2.resolve("core").resolve("engines").resolve("terracotta").resolve("new.exe"), "new");
            com.mclauncher.CoreLayout.migrateAsync();
            String st3 = awaitMigration();
            boolean keptOld = java.nio.file.Files.isRegularFile(root2.resolve("engines").resolve("terracotta").resolve("old.exe"));
            boolean keptNew = java.nio.file.Files.isRegularFile(
                    root2.resolve("core").resolve("engines").resolve("terracotta").resolve("new.exe"));
            ck("corelayout/目标非空则跳过（不覆盖、不合并、不删源）",
                    "done".equals(st3) && keptOld && keptNew,
                    "st=" + st3 + " keptOld=" + keptOld + " keptNew=" + keptNew);
        } finally {
            if (oldHome == null) {
                System.clearProperty("java.application.home");
            } else {
                System.setProperty("java.application.home", oldHome);
            }
            if (oldAppPath == null) {
                System.clearProperty("jpackage.app-path");
            } else {
                System.setProperty("jpackage.app-path", oldAppPath);
            }
        }
    }

    /** 等迁移守护线程收尾：只读状态轮询，最多 10 秒（测试里等，生产调用方绝不 join）。 */
    private static String awaitMigration() throws InterruptedException {
        String st = com.mclauncher.CoreLayout.state();
        for (int i = 0; i < 200 && "running".equals(st); i++) {
            Thread.sleep(50);
            st = com.mclauncher.CoreLayout.state();
        }
        return st;
    }

    /**
     * 1.6 T5：校验台账——「下载完成即验」的结论要能跨进程留下来，
     * 并且「size/mtime 变了」必须失效，损坏隔离单必须压过 size 放行。
     */
    private static void testVerifyLedger() throws Exception {
        String oldDir = System.getProperty("gbl.ledger.dir");
        try {
            java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("gbl-ledger-");
            System.setProperty("gbl.ledger.dir", dir.toString());
            com.mclauncher.VerifyLedger.reset();

            java.nio.file.Path good = dir.resolve("lib.jar");
            java.nio.file.Files.writeString(good, "0123456789");
            long size = java.nio.file.Files.size(good);
            long stamp = java.nio.file.Files.getLastModifiedTime(good).toMillis();
            String digest = "1234567890abcdef1234567890abcdef12345678";

            boolean emptyBefore = !com.mclauncher.VerifyLedger.trusted(good, size, stamp, digest);
            com.mclauncher.VerifyLedger.record(good, size, stamp, digest);
            boolean hit = com.mclauncher.VerifyLedger.trusted(good, size, stamp, digest);
            boolean shaChanged = !com.mclauncher.VerifyLedger.trusted(good, size, stamp,
                    "ffffffffffffffffffffffffffffffffffffffff");
            boolean sizeChanged = !com.mclauncher.VerifyLedger.trusted(good, size + 1, stamp, digest);
            boolean stampChanged = !com.mclauncher.VerifyLedger.trusted(good, size, stamp + 1, digest);
            boolean blankShaOk = com.mclauncher.VerifyLedger.trusted(good, size, stamp, null);
            ck("ledger/登记后命中、sha1/size/mtime 任一变了即失效",
                    emptyBefore && hit && shaChanged && sizeChanged && stampChanged && blankShaOk,
                    "emptyBefore=" + emptyBefore + " hit=" + hit + " shaChanged=" + shaChanged
                            + " sizeChanged=" + sizeChanged + " stampChanged=" + stampChanged
                            + " blankShaOk=" + blankShaOk);

            // 落盘 → reset 内存（模拟「关掉启动器再打开」）→ 仍命中
            com.mclauncher.VerifyLedger.flush();
            com.mclauncher.VerifyLedger.reset();
            boolean persisted = com.mclauncher.VerifyLedger.trusted(good, size, stamp, digest);
            boolean badFileWritten = java.nio.file.Files.isRegularFile(
                    dir.resolve("verify-ledger.json"));
            ck("ledger/结论跨进程存活（flush → 清内存 → 仍命中）",
                    persisted && badFileWritten,
                    "persisted=" + persisted + " file=" + badFileWritten);

            // 损坏隔离单：进隔离 → 不再受信；清隔离 → 恢复
            com.mclauncher.VerifyLedger.quarantine(good, "sha1 对不上");
            boolean qHit = com.mclauncher.VerifyLedger.quarantineHit(good);
            boolean qNotTrusted = !com.mclauncher.VerifyLedger.trusted(good, size, stamp, digest);
            com.mclauncher.VerifyLedger.flush();
            com.mclauncher.VerifyLedger.reset();
            boolean qPersisted = com.mclauncher.VerifyLedger.quarantineHit(good);
            com.mclauncher.VerifyLedger.clearQuarantine(good);
            boolean qCleared = !com.mclauncher.VerifyLedger.quarantineHit(good);
            ck("ledger/隔离单压过 size 放行，且清隔离后恢复",
                    qHit && qNotTrusted && qPersisted && qCleared,
                    "qHit=" + qHit + " qNotTrusted=" + qNotTrusted
                            + " qPersisted=" + qPersisted + " qCleared=" + qCleared);

            // 「真的验过才写台账」：只按 size 猜的放行不许留下记录（否则坏文件永久放行）
            java.nio.file.Path guessed = dir.resolve("guessed.bin");
            java.nio.file.Files.writeString(guessed, "abc");
            boolean neverRecorded = !com.mclauncher.VerifyLedger.trusted(guessed,
                    java.nio.file.Files.size(guessed),
                    java.nio.file.Files.getLastModifiedTime(guessed).toMillis(), "");
            ck("ledger/没算过 sha1 的文件不会凭空受信", neverRecorded, "neverRecorded=" + neverRecorded);

            // 启动门禁的口径：sha1 计数是可测量、可归零的
            com.mclauncher.VerifyLedger.resetSha1Count();
            com.mclauncher.VerifyLedger.noteSha1();
            com.mclauncher.VerifyLedger.noteSha1();
            ck("ledger/sha1 计数可归零可累加（启动门禁的测量口）",
                    com.mclauncher.VerifyLedger.sha1Count() == 2L,
                    "count=" + com.mclauncher.VerifyLedger.sha1Count());
        } finally {
            if (oldDir == null) {
                System.clearProperty("gbl.ledger.dir");
            } else {
                System.setProperty("gbl.ledger.dir", oldDir);
            }
            com.mclauncher.VerifyLedger.reset();
        }
    }

    /** 1.6 T7：音效闸门——游戏在跑就关、退出立刻开、开关关掉后恒开。 */
    private static void testSoundGate() throws Exception {
        String old = System.getProperty("gbl.soundgate");
        try {
            System.setProperty("gbl.soundgate", "on");
            com.mclauncher.turbo.SoundGate.gameExited();
            boolean idleOpen = com.mclauncher.turbo.SoundGate.open();
            com.mclauncher.turbo.SoundGate.gameStarted();
            boolean playingClosed = !com.mclauncher.turbo.SoundGate.open();
            // 等待中被打断要能立刻返回 false（启动器退出不该被闸门卡住）
            Thread waiter = new Thread(() -> com.mclauncher.turbo.SoundGate.awaitOpen());
            waiter.setDaemon(true);
            waiter.start();
            long t0 = System.currentTimeMillis();
            Thread.sleep(150);
            waiter.interrupt();
            waiter.join(3000);
            long waited = System.currentTimeMillis() - t0;
            com.mclauncher.turbo.SoundGate.gameExited();
            long resumedAt = System.currentTimeMillis();
            Thread late = new Thread(() -> com.mclauncher.turbo.SoundGate.awaitOpen());
            late.start();
            late.join(2000);
            boolean resumedFast = !late.isAlive();
            long resumeMs = System.currentTimeMillis() - resumedAt;
            System.setProperty("gbl.soundgate", "off");
            com.mclauncher.turbo.SoundGate.gameStarted();
            boolean offAlwaysOpen = com.mclauncher.turbo.SoundGate.open();
            com.mclauncher.turbo.SoundGate.gameExited();
            String detail = "idleOpen=" + idleOpen + " playingClosed=" + playingClosed
                    + " waited=" + waited + "ms resumed=" + resumedFast + "/" + resumeMs + "ms"
                    + " offOpen=" + offAlwaysOpen;
            ck("soundgate/游戏在跑关闸、退出即刻续、开关关掉恒开",
                    idleOpen && playingClosed && !waiter.isAlive() && resumedFast
                            && resumeMs < 5000 && offAlwaysOpen, detail);
        } finally {
            com.mclauncher.turbo.SoundGate.gameExited();
            if (old == null) {
                System.clearProperty("gbl.soundgate");
            } else {
                System.setProperty("gbl.soundgate", old);
            }
        }
    }

    private static void testThroughputMeter() {
        com.mclauncher.turbo.ThroughputMeter.reset();
        double empty = com.mclauncher.turbo.ThroughputMeter.windowMBps();
        // 三条样本：各 1 MiB / 100ms → 窗口速率应远大于 1 MB/s（三条挤在毫秒级窗口里）
        for (int i = 0; i < 3; i++) {
            com.mclauncher.turbo.ThroughputMeter.note(1L << 20, 100_000_000L,
                    com.mclauncher.turbo.TurboScheduler.Lane.ASSET);
        }
        double mbps = com.mclauncher.turbo.ThroughputMeter.windowMBps();
        double perConn = com.mclauncher.turbo.ThroughputMeter.perConnKBps();
        java.util.Map<String, Object> snap = com.mclauncher.turbo.ThroughputMeter.snapshot();
        com.mclauncher.turbo.ThroughputMeter.reset();
        double afterReset = com.mclauncher.turbo.ThroughputMeter.windowMBps();
        ck("throughput/记录后有速率、reset 归零、单连接有值",
                empty == 0.0 && mbps > 1.0 && perConn > 0.0 && afterReset == 0.0
                        && ((Number) snap.get("samples")).intValue() == 3,
                "empty=" + empty + " mbps=" + mbps + " perConn=" + perConn
                        + " afterReset=" + afterReset + " snap=" + snap);
    }

    /** 窗口只认最近 2 秒：过期样本必须滚出去，否则迟到的高峰会把闸门一直顶在高位。 */
    private static void testThroughputWindowExpires() throws Exception {
        com.mclauncher.turbo.ThroughputMeter.reset();
        com.mclauncher.turbo.ThroughputMeter.note(8L << 20, 500_000_000L,
                com.mclauncher.turbo.TurboScheduler.Lane.ASSET);
        double now = com.mclauncher.turbo.ThroughputMeter.windowMBps();
        Thread.sleep(2_200L);   // 越过 2 秒窗口
        double later = com.mclauncher.turbo.ThroughputMeter.windowMBps();
        ck("throughput/窗口只认最近 2 秒", now > 0.0 && later == 0.0,
                "now=" + now + " later=" + later);
    }

    /** 半截 / 非法样本不许进窗口：否则一次超时断流就能把「吞吐」拉高，得出还能加并发的错结论。 */
    private static void testThroughputIgnoresGarbage() {
        com.mclauncher.turbo.ThroughputMeter.reset();
        com.mclauncher.turbo.ThroughputMeter.note(0L, 1000L, com.mclauncher.turbo.TurboScheduler.Lane.ASSET);
        com.mclauncher.turbo.ThroughputMeter.note(1024L, 0L, com.mclauncher.turbo.TurboScheduler.Lane.ASSET);
        com.mclauncher.turbo.ThroughputMeter.note(-5L, -1L, com.mclauncher.turbo.TurboScheduler.Lane.ASSET);
        java.util.Map<String, Object> snap = com.mclauncher.turbo.ThroughputMeter.snapshot();
        ck("throughput/非法样本不入窗口",
                ((Number) snap.get("samples")).intValue() == 0
                        && com.mclauncher.turbo.ThroughputMeter.windowMBps() == 0.0,
                "snap=" + snap);
    }

    /** 资源对象是 record，直接造一个假的：名字念对、哈希不重、大小不为 0。 */
    private static AssetFetcher.Obj fakeObj(String name) {
        String h = String.format("%040x", Math.abs((long) name.hashCode()));
        return new AssetFetcher.Obj(name, h, 1024L);
    }

    private TurboUnitTest() {
    }
}
