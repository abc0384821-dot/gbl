package com.mclauncher.turbo;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 两条下载通道的健康状态机（官方 / 镜像），进程内一份，带冷却与迟滞。
 *
 * <p><b>为什么需要它：</b>1.5.6 不再双发竞速（{@link TurboHttp} 里说清了原因：一个对象只发一个 GET），
 * 那么「走哪条通道」就必须靠<b>学</b>而不是靠比。学的东西只有两样：最近的成功/失败与延迟。
 * 有了它，官方域连续失败时能整批翻到镜像；镜像被 429 按住时能自动把活交回官方；
 * 镜像同步滞后（sha1 对不上）时也能立刻换边。
 *
 * <p><b>状态迁移（宁可多试，绝不永久拉黑）：</b>
 * <pre>
 *   UNKNOWN ──成功──▶ FAST ──连续失败 3 次──▶ SUSPECT ──再失败 1 次──▶ DEAD
 *      ▲                 ▲                                            │
 *      │                 └──────── 连续成功 40 次 ─────────────────────┘
 *      └──────────────── DEAD 冷却 60s 后重探（不回 FAST，先回 UNKNOWN）
 * </pre>
 * 判「慢」是另一条独立判据：镜像 P50 &gt; 2×官方 P50 + 300ms 时镜像降为 SUSPECT（不判死），
 * 这样镜像只是「稍慢」时它仍然可用，只是不再被优先选择。
 *
 * <p>全部方法 synchronized：调用频率是「每个对象一次」，相对一次 HTTP 往返完全可忽略，
 * 用一把锁换掉无锁结构的复杂度是划算的。
 */
public final class ChannelHealth {

    /** 两条通道。语义上是「源的优先级」，不是域名——一条通道背后可能因镜像规则换主机。 */
    public enum Channel {
        /** Mojang 官方域（resources.download.minecraft.net）。 */
        OFFICIAL("官方"),
        /** 国内镜像（BMCLAPI）。 */
        MIRROR("镜像");

        private final String label;

        Channel(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        /** 另一条通道。 */
        public Channel other() {
            return this == OFFICIAL ? MIRROR : OFFICIAL;
        }
    }

    /** 通道状态。 */
    public enum State {
        UNKNOWN, FAST, SUSPECT, DEAD
    }

    /** 连续失败多少次判「疑似死」。 */
    private static final int SUSPECT_AFTER = 3;
    /** 连续成功多少次回到 FAST。 */
    private static final int FAST_AFTER = 40;
    /** 判「慢」需要的最少样本数——样本太少时 P50 没有意义，别急着下结论。 */
    private static final int MIN_SAMPLES_FOR_SLOW = 8;
    /** 镜像 P50 超过「官方 P50 × 这个倍数 + 常数毫秒」就算慢。 */
    private static final double SLOW_RATIO = 2.0;
    private static final long SLOW_EXTRA_MS = 300L;

    /** 进程级单例（懒加载持有者写法，天然线程安全）。 */
    private static final class Holder {
        static final ChannelHealth INSTANCE = new ChannelHealth();
    }

    public static ChannelHealth get() {
        return Holder.INSTANCE;
    }

    /** 每个通道一份状态（一条通道固定对应一个域名，因此这也等于「每域名一份」）。 */
    private final Node official = new Node();
    private final Node mirror = new Node();

    /**
     * 本批次是否已经把整批翻到镜像。
     *
     * <p>语义是「批次级偏好」，不是「官方死了」——单个对象仍会先试官方，只有官方连续失败
     * 3 个对象后才整批翻。下一次启动 / 下一个批次会重新从官方开始（不记忆上一批的结论），
     * 因为出口线路可能已经变了。
     */
    private volatile boolean batchFlipped;

    /** 批次内官方连续失败了多少个<b>对象</b>（不是请求数）。 */
    private final AtomicInteger officialObjectFailStreak = new AtomicInteger();

    private ChannelHealth() {
    }

    /** 一条通道当前状态（DEAD 冷却到期后自动降回 UNKNOWN，即「可以再试」）。 */
    public synchronized State state(Channel channel) {
        Node node = node(channel);
        if (node.state == State.DEAD && System.currentTimeMillis() >= node.deadUntil) {
            node.state = State.UNKNOWN;   // 冷却到点：重新试探，而不是永久禁用
        }
        return node.state;
    }

    /** 这条通道现在能不能用（没死、也没被 429 按住）。 */
    public synchronized boolean usable(Channel channel) {
        Node node = node(channel);
        long now = System.currentTimeMillis();
        if (node.state == State.DEAD && now >= node.deadUntil) {
            node.state = State.UNKNOWN;
        }
        return node.state != State.DEAD && now >= node.pauseUntil;
    }

    /**
     * 给一个新对象选起始通道：官方优先，官方不可用才用镜像。
     *
     * <p><b>不锁死单源</b>（不变量 I2）：即使两条都不可用也返回官方——让上层至少发一次请求，
     * 由真实结果来修正状态，而不是卡在「都不敢用」的死角里。
     */
    public synchronized Channel preferred() {
        if (usable(Channel.OFFICIAL)) {
            return Channel.OFFICIAL;
        }
        if (usable(Channel.MIRROR)) {
            return Channel.MIRROR;
        }
        return Channel.OFFICIAL;
    }

    /** 本批次已被翻转到镜像（说明官方在这个网络下确实不通）。 */
    public boolean batchFlipped() {
        return batchFlipped;
    }

    /**
     * 记一次成功：更新延迟样本、连败清零、连续成功够数就回 FAST。
     *
     * @param channel 哪条通道成功的
     * @param millis  这次请求耗时（毫秒）
     */
    public synchronized void noteSuccess(Channel channel, long millis) {
        Node node = node(channel);
        node.failStreak = 0;
        node.pauseUntil = 0L;
        if (millis > 0) {
            node.latency.add(millis);
        }
        node.successStreak++;
        if (node.successStreak >= FAST_AFTER && node.state != State.FAST) {
            node.state = State.FAST;
        }
        if (channel == Channel.OFFICIAL) {
            // 官方能成功就把批次翻转撤销：这说明「官方不可达」是暂时的
            officialObjectFailStreak.set(0);
            batchFlipped = false;
        }
        evaluateSlow();
    }

    /**
     * 记一次请求级失败：连败 +1，按迟滞升级状态。
     *
     * <p>注意这里升的是<b>通道</b>状态（请求级），与 {@link #noteObjectFailure} 的批次级翻转分开记：
     * 一个对象内部可能换通道重试多次，把请求失败次数直接当成对象失败次数会让状态机过于敏感。
     */
    public synchronized void noteFailure(Channel channel) {
        Node node = node(channel);
        node.successStreak = 0;
        node.failStreak++;
        if (node.failStreak >= SUSPECT_AFTER + 1) {
            node.state = State.DEAD;
            node.deadUntil = System.currentTimeMillis() + TurboConfig.DEAD_COOLDOWN_MS;
        } else if (node.failStreak >= SUSPECT_AFTER) {
            node.state = State.SUSPECT;
        }
        // 一两次失败不改结论：小对象偶发超时太常见，迟滞就是为它准备的
    }

    /**
     * 记「一个对象最终没下下来」：这是批次级判据，官方连续 3 个对象失败就整批翻到镜像。
     *
     * <p>为什么用「对象」而不是「请求」：一次对象失败可能已经换通道重试过，
     * 真正说明「这条路不通」的是「官方连续 3 个对象都拿不到」，不是某一次 500。
     */
    public synchronized void noteObjectFailure(Channel channel) {
        if (channel != Channel.OFFICIAL) {
            return;
        }
        int streak = officialObjectFailStreak.incrementAndGet();
        if (streak >= SUSPECT_AFTER) {
            batchFlipped = true;
        }
    }

    /** 记一个对象最终成功（撤销官方连败计数，但批次翻转要等通道真的好起来才撤）。 */
    public synchronized void noteObjectSuccess(Channel channel) {
        if (channel == Channel.OFFICIAL) {
            officialObjectFailStreak.set(0);
        }
    }

    /**
     * 记一次 429：这条通道停摆 {@link TurboConfig#RATE_LIMIT_PAUSE_MS}（服务端给了 Retry-After 就取较长者）。
     *
     * <p>429 <b>不是</b>失败：状态机不动、不报错，只是这条通道暂时不参与选择，由另一条顶上。
     */
    public synchronized void noteRateLimited(Channel channel, long retryAfterMs) {
        Node node = node(channel);
        long pause = Math.max(TurboConfig.RATE_LIMIT_PAUSE_MS,
                retryAfterMs > 0 ? retryAfterMs : 0L);
        node.pauseUntil = Math.max(node.pauseUntil, System.currentTimeMillis() + pause);
        node.limited++;
    }

    /** 距离这条通道解除 429 停摆还有多少毫秒（0 = 没被限流）。 */
    public synchronized long pauseRemainingMs(Channel channel) {
        long left = node(channel).pauseUntil - System.currentTimeMillis();
        return left > 0 ? left : 0L;
    }

    /** 这条通道被 429 过的次数（给人看的诊断信息）。 */
    public synchronized long rateLimitedCount(Channel channel) {
        return node(channel).limited;
    }

    /**
     * 中途复核：每处理 {@link TurboConfig#RECHECK_EVERY} 个对象调一次，重新判「镜像是慢还是快」。
     *
     * <p>为什么不额外发一个探测请求：本版最硬的判据是「requests_per_file = 1.00」，
     * 每 200 个对象凭空多打一个包虽然只有 0.5%，但会把这条判据变成一个带噪声的值，
     * 反而看不清真正的双发问题。而延迟样本本来就在每次真实请求上持续产生，
     * 用它们重算 P50 同样能在网络中途变化时翻盘——省一次请求，结论一样准。
     */
    public synchronized void recheck() {
        evaluateSlow();
        // 冷却到点的通道在这里也顺手复活，避免只有下一次 state() 调用才更新
        state(Channel.OFFICIAL);
        state(Channel.MIRROR);
    }

    /** 一句话描述当前判定，写进日志与 {@code TurboMetrics.snapshotForTests156()}。 */
    public synchronized String verdict() {
        StringBuilder sb = new StringBuilder();
        sb.append("official=").append(state(Channel.OFFICIAL));
        sb.append(" mirror=").append(state(Channel.MIRROR));
        if (batchFlipped) {
            sb.append(" batch=mirror");
        }
        long officialP50 = official.percentile(50.0);
        long mirrorP50 = mirror.percentile(50.0);
        if (officialP50 > 0 || mirrorP50 > 0) {
            sb.append(" p50(official=").append(officialP50)
                    .append("ms, mirror=").append(mirrorP50).append("ms)");
        }
        if (mirror.limited > 0) {
            sb.append(" mirror429=").append(mirror.limited);
        }
        return sb.toString();
    }

    /** 两条通道的样本总量（探针判断「学出来了没有」用）。 */
    public synchronized int sampleCount(Channel channel) {
        return node(channel).latency.size();
    }

    /** 判「慢」：镜像 P50 明显高于官方时把镜像降为 SUSPECT（不判死，仍可用作兜底）。 */
    private void evaluateSlow() {
        if (official.latency.size() < MIN_SAMPLES_FOR_SLOW || mirror.latency.size() < MIN_SAMPLES_FOR_SLOW) {
            return;
        }
        long officialP50 = official.percentile(50.0);
        long mirrorP50 = mirror.percentile(50.0);
        if (officialP50 <= 0 || mirrorP50 <= 0) {
            return;
        }
        double threshold = officialP50 * SLOW_RATIO + SLOW_EXTRA_MS;
        if (mirrorP50 > threshold && mirror.state == State.FAST) {
            mirror.state = State.SUSPECT;
            System.err.println("[turbo] 镜像偏慢（P50 " + mirrorP50 + "ms vs 官方 " + officialP50
                    + "ms），降为 SUSPECT，仍保留作兜底");
        }
    }

    private Node node(Channel channel) {
        return channel == Channel.MIRROR ? mirror : official;
    }

    /**
     * 单个通道的状态与样本。
     *
     * <p>{@code latency} 用与 {@link TurboMetrics} 同思路的定长环：只要最近的样本，
     * 内存常量、算法简单；判慢本来就该看「现在」而不是历史平均。
     */
    private static final class Node {
        State state = State.UNKNOWN;
        int failStreak;
        int successStreak;
        long deadUntil;
        long pauseUntil;
        long limited;
        final Latency latency = new Latency();

        long percentile(double pct) {
            return latency.percentile(pct);
        }
    }

    /** 定长延迟样本环（32 个足够算 P50，越短越能反映「现在」）。 */
    private static final class Latency {
        private final long[] samples = new long[32];
        private int next;
        private int size;

        void add(long millis) {
            samples[next] = millis;
            next = (next + 1) % samples.length;
            if (size < samples.length) {
                size++;
            }
        }

        int size() {
            return size;
        }

        long percentile(double pct) {
            if (size == 0) {
                return -1L;
            }
            long[] copy = new long[size];
            System.arraycopy(samples, 0, copy, 0, size);
            java.util.Arrays.sort(copy);
            int idx = (int) Math.ceil(pct / 100.0 * size) - 1;
            if (idx < 0) {
                idx = 0;
            }
            if (idx >= size) {
                idx = size - 1;
            }
            return copy[idx];
        }
    }
}
