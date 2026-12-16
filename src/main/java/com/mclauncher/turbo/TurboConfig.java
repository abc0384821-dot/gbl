package com.mclauncher.turbo;

import com.mclauncher.SettingsStore;

/**
 * 1.5.6 加速链路的开关与常量集中处（纯静态、无状态、不碰网络）。
 *
 * <p>为什么单独立一个类而不是到处读环境变量：这套开关一共四个（总闸、流水线、essentials 优先，
 * 以及由总闸派生的「镜像兜底」），散落在五六个类里各读一遍 {@code System.getenv}，
 * 很容易出现「A 类认为开着、B 类认为关着」的半开状态——那种 bug 在现场表现为
 * 「偶尔快偶尔慢」，最难查。这里一次性算出结果并缓存在 {@link Holder} 里，
 * 同一进程内所有调用点看到的一定是同一个答案。
 *
 * <p>口径（与 1.5.6 架构定稿一致）：
 * <ul>
 *   <li>{@code GBL_TURBO=off} 或设置项 {@code turbo=false} → 整套返回老实现，
 *       {@code AssetFetcher.fetch} 走原来的双源竞速，流水线也不启用。</li>
 *   <li>{@code GBL_TURBO_PIPELINE} 环境变量与设置项 {@code pipeline} 双控制，<b>默认关</b>。
 *       环境变量写 {@code on} 表示强制开启、写 {@code off} 表示强制关闭，不写才看设置项——
 *       这样现场排查时不必改用户配置就能临时打开或彻底关掉。</li>
 *   <li>essentials 优先（先下启动必需的那批就放行）由 {@code GBL_TURBO_ESSENTIALS=off} 单独关，
 *       关掉即退回「全下完才放行」的老口径，不需要连累其它开关。</li>
 * </ul>
 */
public final class TurboConfig {

    /** 资源下载在途请求的下界：再低就浪费带宽，小对象靠并发摊平 RTT。 */
    public static final int IN_FLIGHT_FLOOR = 32;

    /**
     * 资源下载在途请求的起步值：直接从「常见稳态」附近开始（约 32），而不是从 16 慢慢爬。
     *
     * <p>为什么起步就 32：资源对象都是几 KB，吞吐几乎完全由「同时在飞几个请求」决定，
     * 从 16 以「每 8 个成功 +1」的加性速度爬到 32 要走 128 个对象——前 128 个白白只用了半个身位。
     * 起步 32 仍然在 AIMD 的自适应区间 [16,48] 内：失败会乘性掉到 16 甚至更低，
     * 成功再往 48 爬，收敛方向没变，只是不再浪费开头那一段。
     */
    /**
     * 资源下载在途请求的上界（AIMD 的爬升天花板，实际还要受 {@link TurboBudget} 收紧）。
     *
     * <p><b>★1.6 最终定档 256（开发期一度定 32，实测打回）：</b>开发期据「32 并发≈97~118 req/s，
     * 48/64 吞吐不再上升」把默认压到 32，想省掉限速链路上的空转连接。但 1.6 真机全量复测
     * （26.4 索引 36、5404 对象 / 462.9 MB、资源侧单流、同窗口 4 跑取中位）拿到的是：
     * <table>
     *   <tr><th>在途上限</th><th>全量耗时</th><th>对比 1.5.9（30.35 s）</th></tr>
     *   <tr><td>32</td><td>99.35 s</td><td>3.27×</td></tr>
     *   <tr><td>128</td><td>82.77 s</td><td>2.73×</td></tr>
     *   <tr><td>256</td><td><b>29.34 s</b></td><td><b>0.97×（还快 3.3%）</b></td></tr>
     * </table>
     * 32 条连接在直连上只有 4.66 MB/s，喂不饱 CDN，五个多文件全在排队——「32 是吞吐平台」
     * 这个结论只在<b>限速</b>链路上成立，直连上它是三倍慢。所以默认值回到 256。
     *
     * <p><b>代价（已知，不许悄悄忘掉）：</b>限速 9.7 MB/s 下 256 条连接仍在空转，
     * 实测 p95 在途 165（32 档是 32）。吞吐不受影响（8.93~9.53 MB/s，比 1.5.9 的 9.70 差 2~8%），
     * 但「限速时不该白开连接」这条门禁没做到，属于下一版要补的「限速感知自动回落」。
     * 这一条已写进发布说明与 check 门禁注释，不靠记忆传承。
     *
     * <p>排查时可临时用 {@code GBL_TURBO_INFLIGHT=<n>} 覆盖，不用改代码重打包；
     * 取值会被夹到 [{@link #IN_FLIGHT_FLOOR}, 256] 之内，避免手滑写个 0 或 9999。
     */
    public static final int IN_FLIGHT_CEIL = clampInflight(envInt("GBL_TURBO_INFLIGHT", 256));

    /**
     * 资源下载的起步并发：等于天花板（256）。
     *
     * <p>为什么起步就到顶：资源对象都是几 KB，吞吐几乎完全由「同时在飞几个请求」决定。
     * 从 16 以「每 8 个成功 +1」的加性速度爬到 32 要走 128 个对象，前 128 个白白只用了半个身位；
     * 而失败时 AIMD 的乘性下降（-1/8）仍然生效，收敛方向没变。
     */
    public static final int IN_FLIGHT_START = IN_FLIGHT_CEIL;

    /**
     * 多大的对象才值得切片：1 MiB。
     *
     * <p>实测依据（1.21.5 的 4200 个资源对象）：74 个 &gt;1MiB 的大文件占了 239.5 MiB，
     * 也就是 58% 的字节量；而单连接拉它们只有 0.63~1.5 MB/s。把这一批切成 8 段并行后
     * 实测 34 MB/s（20 倍）。1.6 T4 把门槛从 1 MiB 提到 <b>2 MiB</b>：2 MiB 以下走单流，
     * 减少小对象的「多段 + 合并 + 账本」开销（每个对象都要写 sidecar、合并、算一次 sha1）。
     */
    public static final long SEGMENT_MIN_BYTES = 2L << 20;

    /**
     * 资源侧自适应的第一档门槛：实测吞吐 <b>≥ 10 MB/s</b> 才允许从单流抬到 2 段。
     *
     * <p><b>为什么是 10.0（不是 8、不是 12）：</b>1.6 的限速链路（10 MB/s 桶）实测平台是
     * <b>8.93~9.53 MB/s</b>，取 9.53 再加 5% 余量 = 10.0。也就是说<b>任何被限速的链路都必须停在
     * 单流</b>，这个门槛就是 1.6 那次事故的免疫区：1.6 资源侧默认 8 段并发 Range，在限速链路上
     * 每请求 p50 从 920 ms 抬到 8.8 s、全量从 ~31 s 抬到 33~63 s（且同跑法自己就漂）。
     * 门槛设在实测平台之上，限速链路永远进不了分段分支，不用靠「用户手工把关」。
     */
    public static final double ASSET_PARTS_UP_2 = 10.0;
    /** 第二档门槛：≥ 15 MB/s 抬到 4 段（10.0 与 20.0 之间留 5 MB/s 的中间档）。 */
    public static final double ASSET_PARTS_UP_4 = 15.0;
    /**
     * 第三档门槛：≥ 20 MB/s 抬到 8 段。
     *
     * <p><b>★必须与 {@code AdaptiveLimiter.FAST_LINK_MBPS} 同值（20.0）：</b>那个常量是既有的
     * 「快链路」定义——直连实测 32 MB/s 上下、限速 9.5，20.0 正好落在两者中间。
     * 两处口径一旦分叉，就会出现「闸门认为链路很快、段数认为链路很慢」的半开状态，
     * 现场表现为「偶尔快偶尔慢」，最难查。改其中一个必须同时改另一个。
     */
    public static final double ASSET_PARTS_UP_8 = 20.0;
    /**
     * 降档下沿系数：<b>上沿 × 0.8</b>，也就是 20% 的死区。
     *
     * <p>抬档门槛 10 / 15 / 20 与降档门槛 8 / 12 / 16 之间各留 2~4 MB/s 的死区，
     * 使吞吐在门槛附近抖动时不会来回换档（死区是「不抖」的唯一保证，比任何滤波都便宜）。
     */
    public static final double ASSET_PARTS_DOWN = 0.8;

    /**
     * 大文件切几段：8。
     *
     * <p>实测同一台机器、同一个 10.8 MB 对象：1 段 1.51 MB/s、4 段 1.88、8 段 2.33、16 段 3.32；
     * 但按 74 个大文件整体计，8 段已经到 33.98 MB/s，16 段 33.88 MB/s（无增益），
     * 8 段/256 连接反而掉到 31.88。所以 8 是性价比与稳定性的拐点，再往上只多消耗连接。
     *
     * <p><b>★这里必须用 {@link #clampParts} 而不是 {@link #clampInflight}：</b>两者的下界完全
     * 不是一回事——并发下界是 32（少于 32 条连接等于用半条链路），而段数上界是
     * {@link SegmentStore#MAX_PARTS} = 8。1.6 开发期一度写错成 {@code clampInflight(envInt(..., 8))}，
     * 于是 {@code SEGMENT_PARTS} 被夹到 32，而 {@code SegmentStore} 又把 count 夹回 8，
     * 段循环按下标 8..31 取号 → {@code ArrayIndexOutOfBoundsException: Index 8 out of bounds for length 8}，
     * 每个 ≥2 MiB 的对象（26.4 里是音乐 ogg）都先炸一次再回退，40 MB 的对象集被拖成 4 倍时间。
     * 下游 {@link #planParts} 还有一道 {@code min(MAX_PARTS)} 兜底，两层都不许拆。
     */
    public static final int SEGMENT_PARTS = clampParts(envInt("GBL_TURBO_PARTS", 8));

    /**
     * 这个大小的对象应该切几段（纯函数，单测直接压它）。
     *
     * <p>规则与 1.5.6 以来一致，不改行为，只是从 {@code AssetEngine.pullSegmented}
     * 里抽出来：原来段数计算埋在一个十几行的方法里，
     * 没法单测。
     *
     * <ul>
     *   <li>小于 {@link #SEGMENT_MIN_BYTES}：1 段（不切）—— 4200 个对象里 4126 个都是这类，
     *       切了只会让请求数暴涨而收益为零。</li>
     *   <li>否则按 {@code size / 256 KiB} 取整，封顶 {@link #SEGMENT_PARTS}。
     *       极小的段反而因为建连成本占主导而变慢，256 KiB 是实测出来的均衡点。</li>
     * </ul>
     */
    public static int planParts(long size) {
        if (size < SEGMENT_MIN_BYTES) {
            return 1;
        }
        long bySize = size / (256L * 1024L);
        // 两道封顶：SEGMENT_PARTS（配置/环境变量）与 SegmentStore.MAX_PARTS（存储实现的硬上限）。
        // 后者不能省——{@code open()} 会把 count 夹到 8，而调用方的段循环按下标取号，
        // 两边一旦不同步就是越界（见 {@link #SEGMENT_PARTS} 注释里的那次事故）。
        int cap = Math.min(SEGMENT_PARTS, SegmentStore.MAX_PARTS);
        return (int) Math.max(1, Math.min(cap, bySize));
    }

    /**
     * 资源对象（{@code assets/objects}）的段数：<b>按实测吞吐自适应，起步是 1（单流）</b>。
     *
     * <p><b>历史（1.6）：</b>1.6 资源侧写死「默认 1」。依据是 1.6 实测（26.4 索引 36、5404 对象 /
     * 462.9 MB、同一台机器、同一张网）：对 ≥2 MiB 的对象开 8 路并发 Range 之后，
     * <b>每请求 p50 从 920 ms 涨到 8.8 s</b>，全量耗时由 30.96 / 31.84 / 31.74 s 变成
     * 62.13 / 63.10 / 32.85 / 42.86 s——不仅慢，而且同一跑法自己就漂。对照：段数=1（全单流）
     * 三跑 29.91 / 32.09 / 34.19 s，与 1.5.9 完全同档。keep-alive 复用率 95.4%
     * （271 条连接 / 5859 次请求），所以既不是本地合并也不是连接重建，
     * 代价在「同一对象 8 路 Range 打在 CDN 上」这一段。
     *
     * <p><b>1.6.1 改成分段自适应</b>：写死 1 对<b>直连</b>是浪费——直连实测 32 MB/s 上下，
     * 只要并发够，8 段能把大对象（sounds/ 里那批 ogg）拉到 34 MB/s（20 倍）；而限速链路上
     * 分段是纯损失。两件事的分界线就是<b>实测吞吐</b>，所以按 {@link ThroughputMeter#ewmaMBps()}
     * 分四档 {@code 1 / 2 / 4 / 8}，只认已经发生的实测，不猜。
     *
     * <p><b>★1.6.1 实测把这条判据证伪了，所以自适应出厂默认关闭：</b>成对交替 A/B
     * （index 36、5404 对象、462.9 MB、同一分钟交替跑）实测：恒单流 21.16 s、8 段 25.31 s、
     * 1.5.9 基线 20.79 / 20.44 / 21.19 s、自适应 22.94 / 23.32 / 24.82 s——<b>分段本身在这条链路上
     * 就是负收益（+19.6%），而且吞吐越高越是负收益</b>（1.6 那次 14 MB/s 下 8 段反而略快，
     * 32 MB/s 下 8 段纯损失）。也就是说「吞吐高 → 该多分段」这个前提不成立：
     * 分段的收益取决于<b>单连接吞吐能否吃满链路</b>（延迟/瓶颈在哪），而不是总吞吐。
     * 结论：出厂恒单流（与 1.6 一致），自适应只在 {@code GBL_TURBO_ASSET_ADAPTIVE=1} 时生效，
     * 留作对照实验；真要按实测切段，判据要换成「单对象分段后吞吐 vs 单流吞吐」的反馈，
     * 而不是拿总吞吐映射档位。
     *
     * <p><b>三条安全口径（缺一条就会重演 1.6 事故）：</b>
     * <ol>
     *   <li><b>每份采样只决策一次</b>：本方法每个对象调一次，几百毫秒内能调上千次；
     *       不判「这份 EWMA 是不是新的」，一个 25 MB/s 的采样会在同一个 tick 内被连读三次，
     *       直接 {@code 1→2→4→8} 弹到 8 段，把「单拍只升一档」的斜坡保险废掉。</li>
     *   <li><b>每次只走一档 + 20% 死区</b>：升/降都是一步，绝不跳档；门槛附近抖动不会来回换档。</li>
     *   <li><b>env 永远优先</b>：{@code GBL_TURBO_ASSET_PARTS} 写了正数就完全跳过自适应
     *       （写 1 即回退到 1.6 的单流），现场排查不必改代码重打包。</li>
     * </ol>
     *
     * @param size 对象字节数
     * @return 段数（≥1，≤{@link SegmentStore#MAX_PARTS}）
     */
    public static int planAssetParts(long size) {
        int forced = envInt("GBL_TURBO_ASSET_PARTS", 0);
        // env 优先：写了正数就完全跳过自适应（=1 就是「回退到 1.6 单流」的开关）。
        // forced 分支下 tier 不参与计算（cap 只看 forced），这里传 1 是为了表达「与本档无关」。
        if (forced > 0) {
            return planAssetPartsForTier(1, size, forced);
        }
        // ★出厂默认恒单流：1.6.1 实测证伪了「吞吐越高分段越划算」（见方法注释），
        // 不把负收益发出去。自适应留一个 env 开关，供对照实验与后续换判据时复用。
        if (!envTrue("GBL_TURBO_ASSET_ADAPTIVE")) {
            return planAssetPartsForTier(1, size, 0);
        }
        double mbps = ThroughputMeter.ewmaMBps();
        // ★每份采样只决策一次：mbps 与上次决策时相同 → 说明调度线程还没产出新样本，直接沿用上档。
        // 不判这一下的话，同一个采样会在一个 tick 内被连读三次，1→2→4→8 一步到位（斜坡保险失效）。
        if (mbps != assetPartsMbps) {
            assetPartsMbps = mbps;
            assetPartsTier = nextAssetPartsTier(mbps, assetPartsTier);
        }
        return planAssetPartsForTier(assetPartsTier, size, forced);
    }

    /**
     * 当前生效的资源侧档位（{@code 1 / 2 / 4 / 8}）。
     *
     * <p><b>benign race（刻意不加锁）：</b>写这段的是 {@code planAssetParts} 的热路径
     * （每个资源对象一次，一次全量上千次），多线程同时读改写时可能丢一拍更新——
     * 最坏结果是「晚一拍到位」。因为降档规则是「每次只走一档 + 20% 死区」，丢一拍不会造成
     * 抖动，也不会跳档，最多晚一个采样（2 s）到档；为它加一把锁反而把锁竞争放进热路径。
     * 这个取舍是明确的，不是漏了同步。
     */
    private static volatile int assetPartsTier = 1;

    /** 上次决策用到的采样值（MB/s）：只用来判「这份 EWMA 是不是新的」，不参与任何计算。 */
    private static volatile double assetPartsMbps;

    /**
     * 阈值映射（<b>无滞回</b>）：把这台机器的实测吞吐直接翻成一个档位。
     *
     * <p>产线热路径<b>不走这支</b>（它没有滞回，会在门槛两侧来回跳）：产线用
     * {@link #nextAssetPartsTier} 一步一步挪，再交给 {@link #planAssetPartsForTier} 钳制。
     * 这里保留一个无滞回的直映射，是为了让「实测量 → 档位」这条判据本身可以被单测逐档压死
     * （9.99 / 10.0 / 14.99 / 15.0 / 19.99 / 20.0 六个数各自落在哪一档）。
     * 分档与 {@link #ASSET_PARTS_UP_2} / {@link #ASSET_PARTS_UP_4} / {@link #ASSET_PARTS_UP_8}
     * 一一对应：{@code ≥20→8}、{@code ≥15→4}、{@code ≥10→2}、其余（含 ≤0 / NaN）→1。
     *
     * @param mbps      实测/假设吞吐（MB/s）
     * @param size      对象字节数
     * @param forced    环境变量强制值（&gt;0 时压过一切，见 {@link #planAssetPartsForTier}）
     * @return 段数
     */
    public static int planAssetPartsFor(double mbps, long size, int forced) {
        return planAssetPartsForTier(assetPartsTierFor(mbps), size, forced);
    }

    /**
     * 滞回一步（<b>无状态</b>，prev 由调用方传入）：给定上一档与当前实测，返回这一拍应该停在的档。
     *
     * <p>规则（档位序列 {@code 1→2→4→8}，<b>禁止跳档</b>）：
     * <ul>
     *   <li>{@code mbps} 不是有限正数（NaN / Inf / ≤0）→ 原样返回 {@code prev}：没数据不动档。</li>
     *   <li>{@code mbps ≥ 上一档的抬档门槛} → 升一档（最高 8）。</li>
     *   <li>{@code mbps < 本档门槛 × }{@link #ASSET_PARTS_DOWN} → 降一档（最低 1）。</li>
     *   <li>否则（落在 20% 死区里）→ 不动。</li>
     * </ul>
     * 无状态是刻意的：档位由调用方持有（{@link #assetPartsTier}），这个函数随时可以被单测
     * 用任意 {@code prev} 直接压，不依赖任何全局准备。
     *
     * @param mbps    实测吞吐（MB/s）
     * @param prevTier 上一档（1 / 2 / 4 / 8，其它值按区间归一到最近档）
     * @return 这一拍该用的档
     */
    public static int nextAssetPartsTier(double mbps, int prevTier) {
        if (!Double.isFinite(mbps) || mbps <= 0.0) {
            return prevTier;
        }
        int prev = clampAssetTier(prevTier);
        int up = assetPartsTierUp(prev);
        // 升档：够到上一档的门槛才走一步（单拍尖峰也只能升一格，斜坡保险）。
        if (up > prev && mbps >= assetPartsUpThreshold(up)) {
            return up;
        }
        // 降档：跌破本档门槛 ×0.8 才走一步，避免在门槛附近来回换档（死区）。
        if (mbps < assetPartsUpThreshold(prev) * ASSET_PARTS_DOWN) {
            return assetPartsTierDown(prev);
        }
        return prev;
    }

    /**
     * 最终钳制：把档位/强制值收敛成「这个 size 真正能切几段」。
     *
     * <p><b>★这里的上界必须同时是 {@link SegmentStore#MAX_PARTS}：</b>1.6 的事故就是上界只取了一边
     * ——{@code SEGMENT_PARTS} 被 {@code clampInflight}（下界 32）顶到 32，而 {@code SegmentStore.open()}
     * 又把 count 夹回 8，调用方的段循环按下标 8..31 取号 →
     * {@code ArrayIndexOutOfBoundsException: Index 8 out of bounds for length 8}，
     * 每个 ≥2 MiB 的对象先炸一次再回退。所以任何段数都过这一道 {@code min(..., MAX_PARTS)}。
     *
     * @param tier   自适应档位（1 / 2 / 4 / 8）
     * @param size   对象字节数
     * @param forced 环境变量强制值（&gt;0 时压过 {@code tier}）
     * @return 段数（≥1，≤{@code MAX_PARTS}）
     */
    public static int planAssetPartsForTier(int tier, long size, int forced) {
        if (size < SEGMENT_MIN_BYTES) {
            return 1;
        }
        // forced>0 压过 tier（env 永远优先）；两条路都要过 min(..., MAX_PARTS)，
        // 且 tier 即使是 0 或负数也会被下面那道 max(1, ...) 兜成 1（size 已 ≥2 MiB，bySize ≥8）。
        int cap = forced > 0
                ? Math.min(clampParts(forced), SegmentStore.MAX_PARTS)
                : Math.min(tier, SegmentStore.MAX_PARTS);
        long bySize = size / (256L * 1024L);
        return (int) Math.max(1, Math.min(cap, bySize));
    }

    /** 实测量 → 档位（无滞回）；非有限 / ≤0 一律单流。 */
    private static int assetPartsTierFor(double mbps) {
        if (!Double.isFinite(mbps) || mbps <= 0.0) {
            return 1;
        }
        if (mbps >= ASSET_PARTS_UP_8) {
            return 8;
        }
        if (mbps >= ASSET_PARTS_UP_4) {
            return 4;
        }
        if (mbps >= ASSET_PARTS_UP_2) {
            return 2;
        }
        return 1;
    }

    /** 把任意整数归一到合法档位（1 / 2 / 4 / 8），避免外部传入 0 / 3 / 99 时算出怪数。 */
    private static int clampAssetTier(int raw) {
        if (raw >= 8) {
            return 8;
        }
        if (raw >= 4) {
            return 4;
        }
        if (raw >= 2) {
            return 2;
        }
        return 1;
    }

    /** 上一档（8 已是顶，返回自身表示「没有更上面一档」）。 */
    private static int assetPartsTierUp(int tier) {
        switch (tier) {
            case 1:
                return 2;
            case 2:
                return 4;
            case 4:
                return 8;
            default:
                return 8;
        }
    }

    /** 下一档（1 已是底，返回自身）。 */
    private static int assetPartsTierDown(int tier) {
        switch (tier) {
            case 8:
                return 4;
            case 4:
                return 2;
            case 2:
                return 1;
            default:
                return 1;
        }
    }

    /**
     * 到这一档的抬档门槛（MB/s）。
     *
     * <p>档 1 没有门槛（它是地板，永远「已经到位」），返回 0.0：
     * 于是 {@code mbps < 0.0 × 0.8} 恒不成立，地板不会自己往下掉。
     */
    private static double assetPartsUpThreshold(int tier) {
        switch (tier) {
            case 8:
                return ASSET_PARTS_UP_8;
            case 4:
                return ASSET_PARTS_UP_4;
            case 2:
                return ASSET_PARTS_UP_2;
            default:
                return 0.0;
        }
    }

    /** 镜像被 429 限流后停多久：到点自动恢复，期间由官方顶上，不报错也不阻塞。 */
    public static final int RATE_LIMIT_PAUSE_MS = 60_000;
    /** 通道被判 DEAD 后的冷却时间：到点降回 UNKNOWN 重新试探，绝不永久拉黑一条线路。 */
    public static final int DEAD_COOLDOWN_MS = 60_000;

    /** 连接超时：与既有竞速链保持一致（6s），不再为慢线长等。 */
    public static final int CONNECT_TIMEOUT_MS = 10_000;

    /** 单次请求的整体读超时上限（连接 + 读完 body）；资源对象都很小，15s 已经非常宽松。 */
    public static final int READ_TIMEOUT_MS = 20_000;

    /** 手动跟 3xx 的最大跳数：官方 CDN / BMCLAPI 签名直链 1~2 跳足够，4 跳防跳转环。 */
    public static final int MAX_REDIRECTS = 4;

    /** 一批里每处理多少个对象复核一次通道快慢（用已有延迟样本，不额外发请求）。 */
    public static final int RECHECK_EVERY = 200;

    private TurboConfig() {
        // 静态工具类
    }

    /**
     * 总闸：{@code GBL_TURBO=off} 或设置项 {@code turbo=false} 时返回 false。
     *
     * <p>环境变量的「关」优先于设置项的「开」——现场要能把机器一键拉回已知可用的老实现，
     * 这条优先级不能反。
     */
    public static boolean enabled() {
        return Holder.ENABLED;
    }

    /**
     * 流水线（库 / 资源 / 通道探测并发）是否启用：<b>默认关</b>，且必须总闸也开着。
     *
     * <p>总闸关掉时流水线一并关闭，是为了兑现「{@code GBL_TURBO=off} 完全回退」这句承诺：
     * 关掉总闸却还在并发编排版本准备，一旦出问题就分不清是引擎的问题还是编排的问题。
     */
    public static boolean pipelineEnabled() {
        return Holder.PIPELINE;
    }

    /** essentials 优先（先下启动必需的那批就放行）是否启用；{@code GBL_TURBO_ESSENTIALS=off} 可单独关掉。 */
    public static boolean essentialsFirst() {
        return Holder.ESSENTIALS;
    }

    /**
     * 一句话说明当前生效的组合，供日志与诊断包留痕（出问题时能确认到底走了哪条路）。
     *
     * <p>1.6.1 追加 {@code assetParts=<档位>@<实测>MB/s}：资源侧段数变成自适应之后，
     * 「为什么这次没分段」必须能在诊断包里一眼看出来——是链路只跑到 9.5 MB/s（限速免疫区），
     * 还是 {@code GBL_TURBO_ASSET_PARTS} 被写死了，靠这一档就能分辨。
     */
    public static String describe() {
        return "turbo=" + (Holder.ENABLED ? "on" : "off")
                + " pipeline=" + (Holder.PIPELINE ? "on" : "off")
                + " essentialsFirst=" + (Holder.ESSENTIALS ? "on" : "off")
                + " assetParts=" + assetPartsTier + "@"
                + String.format("%.1f", assetPartsMbps) + "MB/s";
    }

    /** 环境变量是否显式写成了「关」。 */
    private static boolean envFalse(String name) {
        String raw = System.getenv(name);
        if (raw == null) {
            return false;
        }
        String v = raw.trim();
        return v.equalsIgnoreCase("off") || v.equalsIgnoreCase("false")
                || v.equalsIgnoreCase("0") || v.equalsIgnoreCase("no");
    }

    /** 环境变量是否显式写成了「开」。 */
    private static boolean envTrue(String name) {
        String raw = System.getenv(name);
        if (raw == null) {
            return false;
        }
        String v = raw.trim();
        return v.equalsIgnoreCase("on") || v.equalsIgnoreCase("true")
                || v.equalsIgnoreCase("1") || v.equalsIgnoreCase("yes");
    }

    /** 读一个整型环境变量；缺失 / 不是数字都退回默认值，绝不抛异常。 */
    private static int envInt(String name, int fallback) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    /** 把并发覆盖值夹进合法区间：低于下界会浪费带宽，高于 64 只会制造长尾。 */
    private static int clampInflight(int raw) {
        return Math.max(IN_FLIGHT_FLOOR, Math.min(256, raw));
    }

    /**
     * 把段数覆盖值夹进合法区间：<b>下界 1、上界 {@link SegmentStore#MAX_PARTS}</b>。
     *
     * <p>绝不能拿 {@link #clampInflight} 代替（它的下界是 32，会把段数顶到 8 以上）。
     * 上界跟存储实现的硬上限绑在一起，谁改 {@code MAX_PARTS} 这里自动跟随。
     */
    private static int clampParts(int raw) {
        return Math.max(1, Math.min(SegmentStore.MAX_PARTS, raw));
    }

    /**
     * 懒初始化持有者：四个开关只在第一次用到时求值一次。
     *
     * <p>用静态内部类而不是 {@code static final} 字段直接算，是为了把「读配置文件」
     * 这件事推迟到真正下载的时候——启动器首屏完全不碰下载链路时，不该为了一个开关去解析 JSON。
     * 类初始化本身是线程安全且只执行一次的，天然解决并发首读问题。
     */
    private static final class Holder {
        static final boolean ENABLED = !envFalse("GBL_TURBO") && settingsTurbo();
        static final boolean PIPELINE = ENABLED && pipelineSwitch();
        /**
         * 必备资源优先放行（先把不能少的那批下完就放行启动，其余后台补）。
         *
         * <p><b>1.5.6 翻车 → 1.5.7 关掉 → 1.5.9 重做</b>。三步都有实测依据：
         * <ul>
         *   <li>1.5.6 用正向定义（只认 lang / gui-title / font），对 26.4 的 5404 个对象只覆盖 157 个，
         *       剩下含 textures / models / blockstates 的 5247 个被丢后台 → 图集建不完 → 游戏卡死 63 秒自退。</li>
         *   <li>1.5.7 为了保平安直接关掉，回到「全下完才放行」。</li>
         *   <li>1.5.9 改成<b>反向定义</b>：默认全部必需，只把 {@code minecraft/sounds/} 放后台。
         *       26.4 实测 sounds/ 占 366.4 MB / 79.1%，而缺音效只会「没声音」，
         *       SoundEngine 会跳过找不到的音效，不影响渲染。
         *       新目录自动归入「必需」，不会因为漏算把游戏弄坏。</li>
         * </ul>
         *
         * <p>想彻底退回「全下完才放行」：{@code GBL_TURBO_ESSENTIALS=off}。
         */
        static final boolean ESSENTIALS = ENABLED && !envFalse("GBL_TURBO_ESSENTIALS");

        private static boolean settingsTurbo() {
            try {
                return SettingsStore.load().turbo();
            } catch (RuntimeException ex) {
                // 配置读不出来时按「开」处理：1.5.6 的加速链路是默认路径，
                // 不能因为一个坏配置文件就把功能静默关掉（真出问题时用户还有 GBL_TURBO=off）。
                System.err.println("[turbo] 读设置项 turbo 失败，按开启处理: " + ex);
                return true;
            }
        }

        private static boolean pipelineSwitch() {
            if (envTrue("GBL_TURBO_PIPELINE")) {
                return true;
            }
            if (envFalse("GBL_TURBO_PIPELINE")) {
                return false;
            }
            try {
                return SettingsStore.load().pipeline();
            } catch (RuntimeException ex) {
                System.err.println("[turbo] 读设置项 pipeline 失败，按关闭处理: " + ex);
                return false;
            }
        }
    }
}
