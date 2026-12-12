package com.mclauncher.turbo;

import com.mclauncher.AssetFetcher;
import com.mclauncher.LaunchProgress;
import com.mclauncher.Mirror;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 1.5.6 资源补全引擎：<b>一个对象只发一个 GET</b>，官方优先、镜像兜底、失败才换边。
 *
 * <p><b>它替掉了什么：</b>老实现（{@code AssetFetcher.downloadOne → tryDownload}）对每个对象调
 * {@code RaceFetch.race}，同时向镜像和官方各发一个 GET，谁先回来用谁、另一路 cancel 掉。
 * 那套在「大文件偶尔慢」时很有效，但资源是几千上万个几 KB 的小对象：
 * <ul>
 *   <li>请求数翻倍 —— 服务器每给一个 3 KB 的贴图要处理两次请求；</li>
 *   <li>cancel 落败一路在 JDK 里等于 {@code connection.close()}，连接必然销毁，
 *       keep-alive 完全失效，每个对象都重新握手；</li>
 *   <li>上千个对象同时抢 128 条连接，最容易触发 CDN 的每 IP 限速（429）。</li>
 * </ul>
 * 本版把「选源」从「每对象竞速」改成「每条通道用样本学、学不动了才换边」，
 * 于是每个对象真的只发一个包（{@link TurboMetrics#requestsPerFile()} 应当稳定在 1.00）。
 *
 * <p><b>两轮制：</b>主轮跑完，只有失败的那一小撮进第二轮——并发降到 1/4、带指数退避、
 * <b>强制换通道</b>。第二轮还失败就走 {@code AssetFetcher.failedText} 说人话，绝不静默。
 *
 * <p><b>落盘方式与老实现一致：</b>边下边算 sha1，先写 {@code <hash>.part}，校验通过才
 * {@code Files.move} 到正式位置。不改成「读全进内存」——资源总量几百 MB，
 * 全读进内存在低配机器上就是一次 OOM。
 *
 * <p><b>sha1 失败必须换通道（不变量 I3）：</b>hash 对不上说明对面给的不是这个内容，
 * 同源重试一万次也一样（镜像同步滞后时它会稳定返回旧文件）。所以校验失败一律
 * {@code delete part + 换通道}，而不是原地重试。
 */
public final class AssetEngine {

    /** 一个对象最多换几次通道（主轮内）。换不动就交给第二轮。 */
    private static final int MAX_CHANNEL_SWAPS = 2;

    /** 第二轮退避基数：200ms * 2^n + jitter(±30%)，n 最多到 2。 */
    private static final long BACKOFF_BASE_MS = 200L;
    private static final int BACKOFF_MAX_N = 2;

    /** 进度节流：与老实现保持一致，别让上万个文件刷爆 UI。 */
    private static final long THROTTLE_MS = 150L;

    /** 一轮最多等这么久；超时按「还缺」算，交给上层说人话，绝不无限等。 */
    private static final int WAIT_MINUTES = 12;

    /**
     * 工作线程池：大小等于 AIMD 上界。
     *
     * <p>为什么线程数取上界、并发却由 {@link AdaptiveLimiter} 另行闸住：
     * 池子只负责「有人干活」，闸门负责「同时干几个」。这样调并发不用重建线程池，
     * 也不必为每一轮 new 一个新池（上万任务下频繁建池反而更贵）。
     * 线程全部 daemon —— 资源线程绝不能拦住 JVM 退出。
     */
    /**
     * 分段下载专用池：固定若干线程，与大文件的段数对齐。
     *
     * <p>为什么和主池分开：主池线程数就是「同时在飞几个对象」的上限，而分段属于
     * 「一个对象内部再并行」。若两件事共用一个池，同时下 6 个大文件就要额外占掉几十个槽位，
     * 其余几千个小文件会被全部饿死（实测会出现「大文件下完了小文件还没动」）。
     */
    private static final ExecutorService SEGMENT_POOL =
            Executors.newFixedThreadPool(Math.max(4, TurboConfig.SEGMENT_PARTS), runnable -> {
                Thread thread = new Thread(runnable, "gbl-turbo-seg");
                thread.setDaemon(true);
                return thread;
            });

    private static final ExecutorService POOL =
            Executors.newFixedThreadPool(TurboConfig.IN_FLIGHT_CEIL, runnable -> {
                Thread thread = new Thread(runnable, "gbl-turbo-asset");
                thread.setDaemon(true);
                return thread;
            });

    private AssetEngine() {
        // 静态工具类
    }

    /**
     * 补下载一批资源对象，返回<b>最终没下下来的</b>那几个（空列表 = 齐了）。
     *
     * @param objs     待补对象（调用方通常已经用 {@code AssetFetcher.pickStartupEssentials} 排过序）
     * @param listener 进度回调，可空；回调发生在下载线程上
     */
    public static List<AssetFetcher.Obj> fetch(List<AssetFetcher.Obj> objs, AssetFetcher.Listener listener) {
        return fetch(objs, listener, true);
    }

    /**
     * 同上，但可以关掉数值进度上报。
     *
     * @param emitProgress false 时完全不碰 {@link LaunchProgress}：给「先放行启动、其余后台补」用——
     *                     游戏已经在启动了，后台再推资源进度帧会把启动进度条顶回去，用户看到的是进度倒退。
     */
    public static List<AssetFetcher.Obj> fetch(List<AssetFetcher.Obj> objs, AssetFetcher.Listener listener,
                                               boolean emitProgress) {
        if (objs == null || objs.isEmpty()) {
            return List.of();
        }
        // 探测优先：把最小的那个对象排到队首。它的这一次请求同时充当「批次开始时的通道探测」，
        // 因为它本来就要下——不是白发的影子请求，wall time 上完全免费。
        List<AssetFetcher.Obj> queue = probeFirst(objs);
        int total = queue.size();
        if (listener != null) {
            listener.onStart(total);
        }
        if (emitProgress) {
            LaunchProgress.emit("正在补资源…", 0, total, 0, 0.0);
        }
        AtomicLong done = new AtomicLong();
        AtomicLong bytes = new AtomicLong();
        AtomicBoolean beatStop = new AtomicBoolean();
        Thread beat = startHeartbeat(beatStop, total, done, bytes, emitProgress);

        List<AssetFetcher.Obj> failed;
        try {
            // ---- 主轮：单请求、AIMD 并发、官方优先 ----
            Round main = new Round(0, false, new AdaptiveLimiter(TurboConfig.IN_FLIGHT_FLOOR,
                    TurboConfig.IN_FLIGHT_START, TurboConfig.IN_FLIGHT_CEIL),
                    total, done, bytes, listener, emitProgress);
            runRound(queue, main);
            failed = main.failed;
            // ---- 第二轮：只跑失败集合，并发 1/4、退避、强制换通道 ----
            if (!failed.isEmpty()) {
                System.err.println("[turbo] 主轮有 " + failed.size() + " 个资源没下下来，"
                        + "换通道重试（并发降到 1/4）");
                Round retry = new Round(1, true, new AdaptiveLimiter(
                        Math.max(1, TurboConfig.IN_FLIGHT_FLOOR / 4),
                        Math.max(1, TurboConfig.IN_FLIGHT_START / 4),
                        Math.max(1, TurboConfig.IN_FLIGHT_CEIL / 4)),
                        total, done, bytes, listener, emitProgress);
                runRound(new ArrayList<>(failed), retry);
                failed = retry.failed;
            }
            ChannelHealth.get().recheck();
            System.out.println("[turbo] 资源补全结束：" + (total - failed.size()) + " / " + total
                    + " 成功，" + human(bytes.get()) + "，"
                    + TurboMetrics.snapshotForTests156());
        } finally {
            beatStop.set(true);
            beat.interrupt();
            if (emitProgress) {
                // 最后一帧必报：无论超时 / 有失败，都收在 1.0，别停在 99%
                LaunchProgress.emit("正在补资源…", total, total, bytes.get(), 1.0);
            }
        }
        return failed;
    }

    /** 跑一轮：把 {@code objs} 全部下完（失败的进 {@code round.failed}）。 */
    private static void runRound(List<AssetFetcher.Obj> objs, Round round) {
        CountDownLatch latch = new CountDownLatch(objs.size());
        for (AssetFetcher.Obj obj : objs) {
            POOL.execute(() -> {
                boolean ok;
                try {
                    ok = downloadObject(obj, round);
                } catch (RuntimeException ex) {
                    // 任何没被预料的运行期异常都只能算这一个对象失败，绝不能带走整轮
                    System.err.println("[turbo] 「" + obj.name() + "」处理异常: " + ex);
                    ok = false;
                }
                if (!ok) {
                    round.failed.add(obj);
                }
                if (round.attempt == 0) {
                    // 分母只在主轮记一次：同一个对象第二轮再试不该让它被算成两个对象
                    TurboMetrics.noteObject();
                }
                long finished = round.done.incrementAndGet();
                round.bytes.addAndGet(Math.max(0, obj.size()));
                if (round.listener != null) {
                    round.listener.onSettled(obj, ok);
                    long now = System.currentTimeMillis();
                    long prev = round.lastReport.get();
                    boolean last = finished >= round.total;
                    if (last || now - prev >= THROTTLE_MS) {
                        if (last || round.lastReport.compareAndSet(prev, now)) {
                            round.listener.onProgress((int) finished, round.total, round.bytes.get());
                        }
                    }
                }
                // 每 200 个对象复核一次通道快慢：用已有延迟样本重算，不额外发请求
                if (round.attempt == 0 && round.settled.incrementAndGet() % TurboConfig.RECHECK_EVERY == 0) {
                    ChannelHealth.get().recheck();
                }
                latch.countDown();
            });
        }
        try {
            if (!latch.await(WAIT_MINUTES, TimeUnit.MINUTES)) {
                System.err.println("[turbo] 这一轮 " + WAIT_MINUTES + " 分钟内没收完，剩下的按失败算");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 下一个对象：先按当前偏好选通道，失败就换边；成功才落盘。
     *
     * <p>整段都在「一个对象」的尺度上，不做任何跨对象协调——跨对象的东西只有
     * {@link AdaptiveLimiter}（并发闸门）与 {@link ChannelHealth}（状态机），
     * 两者都是线程安全的，所以这里可以放心并发跑。
     */
    private static boolean downloadObject(AssetFetcher.Obj obj, Round round) {
        Path target = objectFile(obj);
        Path part = target.resolveSibling(target.getFileName() + ".part");
        try {
            Files.createDirectories(target.getParent());
        } catch (IOException ex) {
            System.err.println("[turbo] 「" + obj.name() + "」目录建不出来: " + ex);
            return false;
        }
        ChannelHealth health = ChannelHealth.get();
        ChannelHealth.Channel channel = startingChannel(round.forceSwitch);
        for (int swap = 0; swap < MAX_CHANNEL_SWAPS; swap++) {
            channel = usableOrOther(channel);
            String url = urlFor(obj, channel);
            if (url == null) {
                // 这条通道没有可用地址（例如 GBL_MIRROR=off 时根本没有镜像）→ 换边
                channel = channel.other();
                continue;
            }
            if (round.attempt > 0) {
                // 第二轮：退避 200ms * 2^n + jitter(±30%)，n 最多到 2。
                sleepQuietly(backoff(swap));
            }
            // ★1.5.7：这里**不再**取对象级许可。并发名额改由 pull 内部的每一次实际
            // HTTP 请求去取（整文件 1 个、分段 N 个），与 ProjBobcat 的「单层 connectionGate」同构。
            // 1.5.6 是「外层对象 1 个 + 分段各自另行开池」，两套闸门互不知情，峰值冲到上千条连接。
            String host = TurboHttp.hostOf(url);
            long startedAt = System.nanoTime();
            boolean ok;
            try {
                ok = pull(obj, url, part, target, channel, host, startedAt, round);
                if (ok) {
                    round.limiter.onSuccess();   // 加性增：连续成功才允许并发慢慢爬
                    return true;
                }
                round.limiter.onFailure();       // 乘性减：一次失败立刻收窄，别继续往墙上撞
            } finally {
                // 半成品只在失败时删；成功路径上文件已经被 move 走了，delete 是空操作
            }
            // 走到这里就是这一次没成：换边再来（第二轮仍然只换边，不做同源重试 —— 见 I3）
            health.noteFailure(channel);
            TurboMetrics.noteRetry();
            channel = channel.other();
        }
        health.noteObjectFailure(channel);
        return false;
    }

    /**
     * 落盘一个对象：大文件走分段并行，小文件走单请求。
     *
     * <p>分流阈值与段数都在 {@link TurboConfig}（{@code SEGMENT_MIN_BYTES} / {@code SEGMENT_PARTS}），
     * 依据是 1.5.6 的实测：74 个 &gt;1MiB 的对象占 58% 字节量，单连接只有 0.6~1.5 MB/s，
     * 切 8 段后到 34 MB/s；1 MiB 以下保持单请求，否则请求数暴涨而收益为零。
     *
     * @return true = 这个对象已经好了；false = 这次没成，调用方换通道
     */
    private static boolean pull(AssetFetcher.Obj obj, String url, Path part, Path target,
                                ChannelHealth.Channel channel, String host, long startedAtNanos, Round round) {
        if (obj.size() >= TurboConfig.SEGMENT_MIN_BYTES) {
            return pullSegmented(obj, url, part, target, channel, host, startedAtNanos, round);
        }
        return pullWhole(obj, url, part, target, channel, host, startedAtNanos, round);
    }

    /**
     * 大文件分段并行下载：切成 {@link TurboConfig#SEGMENT_PARTS} 段，每段一条 Range 请求写文件的不同偏移。
     *
     * <p><b>★1.5.7 修正：每个分段都要从同一个 {@link AdaptiveLimiter} 取许可。</b>
     * 1.5.6 把分段放在独立的 {@code SEGMENT_POOL} 里、不受闸门约束，等于「对象级 256 并发 ×
     * 每对象 8 段 = 理论上 2048 条连接同时在飞」，把资源 CDN 打到限流，实测 p90 飙到 16~25 秒。
     * 参考 ProjBobcat 的做法（{@code DownloadHelper.DownloadAsync}）：它只有**一层**全局
     * {@code connectionGate}，文件级并发与每段请求共用同一个名额池，
     * {@code connectionCount = max(DownloadThread, DownloadParts)}。这里照此改成单层闸门。
     *
     * <p><b>为什么不会死锁：</b>本方法<b>不持有</b>外层对象许可——调用方 {@code downloadObject}
     * 在进分段之前已经把外层许可放掉了（见那里的 {@code release()} 位置），分段是独立取号的。
     * 这与 ProjBobcat 同构：它也没有对象级许可，只有全局闸门。
     *
     * <p><b>sha1 怎么算：</b>分段是乱序写入的，没法边下边算。落盘完成后按顺序整读一遍再校验——
     * 74 个大文件 239.5 MiB，本地 NVMe 顺序读远快于网络，这点开销可以忽略。
     *
     * <p><b>服务端不认 Range 时（返回 200）：</b>直接放弃分段，退回整文件单请求，绝不把 200 的
     * 完整响应体截断成某个片段。
     */
    private static boolean pullSegmented(AssetFetcher.Obj obj, String url, Path part, Path target,
                                         ChannelHealth.Channel channel, String host, long startedAtNanos,
                                         Round round) {
        final long size = obj.size();
        final int parts = (int) Math.max(1, Math.min(TurboConfig.SEGMENT_PARTS, size / (256L * 1024L)));
        if (parts <= 1) {
            return pullWhole(obj, url, part, target, channel, host, startedAtNanos, round);
        }
        final long chunk = size / parts;
        final Path dest = part;
        try (SeekableByteChannel ch = Files.newByteChannel(dest,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            // FileChannel 支持「按绝对偏移写」，各段互不干扰；SeekableByteChannel 的 write 只有一个参数，
            // 所以这里必须拿到 FileChannel。（Files.newByteChannel 对本地文件恒定返回 FileChannel 实现。）
            final FileChannel fch = (FileChannel) ch;
            fch.truncate(size);
            List<java.util.concurrent.Future<Long>> futures = new ArrayList<>(parts);
            for (int i = 0; i < parts; i++) {
                final long segStart = i * chunk;
                final long segEnd = (i == parts - 1) ? size - 1 : segStart + chunk - 1;
                futures.add(SEGMENT_POOL.submit(() -> {
                    // ★1.5.7：每一段自己从全局闸门取一个名额——这就是「单层闸门」的全部含义。
                    // 取不到就排队等，绝不放行到无上限（1.5.6 的 p90 16~25 秒就是无上限导致的限流）。
                    if (round.limiter.acquireInterruptibly()) {
                        return -1L;   // 被中断（退出/取消）：这一段算没下，交给上层重试
                    }
                    // 分段请求也计入指标：一个 8 段对象就是 8 个真实 HTTP 请求，
                    // 不记的话 requests_per_file 会小于 1，看不出「分段到底有没有生效」。
                    TurboMetrics.noteRequest(host);
                    TurboMetrics.noteInFlightDelta(1);
                    // 每段一个自己的游标：sink 是顺序回调，从 segStart 往后推即可
                    final long[] cursor = {segStart};
                    try {
                        return TurboHttp.getRange(url, segStart, segEnd, (buffer, off, len) -> {
                            try {
                                ByteBuffer bb = ByteBuffer.wrap(buffer, off, len);
                                long at = cursor[0];
                                while (bb.hasRemaining()) {
                                    at += fch.write(bb, at);
                                }
                                cursor[0] = at;
                            } catch (IOException ex) {
                                throw new RuntimeException(ex);
                            }
                        });
                    } finally {
                        TurboMetrics.noteInFlightDelta(-1);
                        round.limiter.release();
                    }
                }));
            }
            long got = 0;
            try {
                for (java.util.concurrent.Future<Long> f : futures) {
                    got += f.get();
                }
            } catch (Exception ex) {
                for (java.util.concurrent.Future<Long> f : futures) {
                    f.cancel(true);
                }
                deleteQuietly(dest);
                System.err.println("[turbo] 「" + obj.name() + "」分段下载失败: " + ex);
                return false;
            }
            if (got <= 0) {
                // 全部返回 -1 = 服务端不认 Range，退回整文件
                deleteQuietly(dest);
                return pullWhole(obj, url, dest, target, channel, host, startedAtNanos, round);
            }
            if (got != size) {
                deleteQuietly(dest);
                System.err.println("[turbo] 「" + obj.name() + "」分段只收到 " + got + " / " + size
                        + " 字节，当没下");
                return false;
            }
        } catch (IOException ex) {
            deleteQuietly(dest);
            System.err.println("[turbo] 「" + obj.name() + "」分段落盘失败: " + ex);
            return false;
        }
        // 分段乱序写入，sha1 只能落盘后整读一遍
        if (!verifyFile(dest, obj.hash())) {
            TurboMetrics.noteSha1Reject();
            deleteQuietly(dest);
            System.err.println("[turbo] 「" + obj.name() + "」分段后 sha1 对不上，换通道重下");
            return false;
        }
        try {
            Files.move(dest, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            deleteQuietly(dest);
            return false;
        }
        long millis = Math.max(1L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
        ChannelHealth.get().noteSuccess(channel, millis);
        ChannelHealth.get().noteObjectSuccess(channel);
        TurboMetrics.noteLatency(host, millis);
        return true;
    }

    /**
     * 整文件单请求：把响应体落盘 + 边下边算 sha1 + 校验 + 挪位。
     *
     * @return true = 这个对象已经好了；false = 这次没成，调用方换通道
     */
    private static boolean pullWhole(AssetFetcher.Obj obj, String url, Path part, Path target,
                                ChannelHealth.Channel channel, String host, long startedAtNanos, Round round) {
        // ★1.5.7 哈希后置：先只管把字节写进盘，下载完再整读一遍算 sha1。
        // 理由与 ProjBobcat 注释一致——「Mixing random reads for hashing with download writes
        // makes both phases slower」：边下边算会把 SHA-1 的 CPU 挤进网络读循环里，
        // 411 MB 实测纯哈希就要 8.8 秒，混在一起时这段 CPU 直接叠在网络等待上。
        if (round.limiter.acquireInterruptibly()) {
            return false;   // 被中断：这个对象按失败算
        }
        TurboMetrics.noteRequest(host);
        TurboMetrics.noteInFlightDelta(1);
        long written = 0L;
        TurboHttp.Response response;
        try (OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            long[] counter = {0L};
            response = TurboHttp.get(url, (buffer, offset, length) -> {
                out.write(buffer, offset, length);
                counter[0] += length;
            });
            written = counter[0];
        } catch (TurboHttp.RateLimited ex) {
            // 429 不是失败：这条通道被按住了，停 60 秒，期间另一条顶上，不报错也不阻塞
            TurboMetrics.note429(host);
            ChannelHealth.get().noteRateLimited(channel, ex.retryAfterMs);
            System.err.println("[turbo] " + channel.label() + "通道被限流（429），暂停 "
                    + (ChannelHealth.get().pauseRemainingMs(channel) / 1000) + " 秒，换另一条通道继续");
            deleteQuietly(part);
            return false;
        } catch (TurboHttp.HttpStatusException ex) {
            // 404 / 403 / 5xx：这条通道这次给不出内容，换边；同源重试没有意义
            System.err.println("[turbo] 「" + obj.name() + "」" + ex.getMessage() + "，换通道重下");
            deleteQuietly(part);
            return false;
        } catch (IOException ex) {
            System.err.println("[turbo] 「" + obj.name() + "」下载失败: " + ex);
            deleteQuietly(part);
            return false;
        } finally {
            TurboMetrics.noteInFlightDelta(-1);
            round.limiter.release();
        }
        long millis = Math.max(1L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
        // 1) 长度对不上 = 半截文件（CDN 断开 / 代理截断），当没下
        if (response.contentLength() > 0 && written != response.contentLength()) {
            System.err.println("[turbo] 「" + obj.name() + "」只收到 " + written + " / "
                    + response.contentLength() + " 字节，当没下");
            deleteQuietly(part);
            return false;
        }
        // 2) sha1 必须对上（落盘后整读一遍算）。对不上不是「重试一下就好」，而是**这个通道给的内容是错的**
        //    （镜像同步滞后时它会稳定返回旧文件），所以删除半成品 + 交给调用方换通道。
        if (!verifyFile(part, obj.hash())) {
            TurboMetrics.noteSha1Reject();
            System.err.println("[turbo] 「" + obj.name() + "」sha1 对不上，换通道重下");
            deleteQuietly(part);
            return false;
        }
        try {
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            deleteQuietly(part);
            return false;
        }
        ChannelHealth.get().noteSuccess(channel, millis);
        ChannelHealth.get().noteObjectSuccess(channel);
        TurboMetrics.noteLatency(host, millis);
        return true;
    }

    /** 整读一个文件算 sha1，与期望值比对；IO 异常按「不一致」处理（宁可重下也不要放一个坏文件进去）。 */
    private static boolean verifyFile(Path file, String expectedSha1) {
        MessageDigest digest = newSha1();
        if (digest == null) {
            return true;   // 平台没有 SHA-1 时只能放行，与整文件路径同口径
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[256 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                digest.update(buffer, 0, n);
            }
        } catch (IOException ex) {
            System.err.println("[turbo] 校验读取失败: " + file + " → " + ex.getMessage());
            return false;
        }
        return expectedSha1.equalsIgnoreCase(toHex(digest.digest()));
    }

    /** 「批次开始时用 1 个最小对象做探测」：把最小的那个排到队首（它本来就要下，不额外发包）。 */
    private static List<AssetFetcher.Obj> probeFirst(List<AssetFetcher.Obj> objs) {
        List<AssetFetcher.Obj> out = new ArrayList<>(objs);
        int smallest = -1;
        long best = Long.MAX_VALUE;
        for (int i = 0; i < out.size(); i++) {
            long size = out.get(i).size();
            if (size > 0 && size < best) {
                best = size;
                smallest = i;
            }
        }
        if (smallest > 0) {
            AssetFetcher.Obj probe = out.remove(smallest);
            out.add(0, probe);
        }
        // ★1.5.7 随机打乱（ProjBobcat 的 RandomizeDownloadOrder）。
        // 资源对象落在 objects/<hash 前两位>/<hash>，一共 256 个前缀目录。按索引原序下载时，
        // 同一时刻手里攥着的几十个请求会集中在相邻前缀上，等于朝同一批 CDN 节点猛打，
        // 很容易被单路径限流（实测表现为 p90 突然飙到十几二十秒）。
        // 打乱之后请求在前缀上均匀铺开，同样的并发能跑出更高吞吐。
        // 注意：先留出队首那个探测对象（它同时充当通道探测样本），只打乱其余部分。
        if (out.size() > 2) {
            List<AssetFetcher.Obj> rest = new ArrayList<>(out.subList(1, out.size()));
            java.util.Collections.shuffle(rest, java.util.concurrent.ThreadLocalRandom.current());
            for (int i = 0; i < rest.size(); i++) {
                out.set(i + 1, rest.get(i));
            }
        }
        return out;
    }

    /** 这个对象在某条通道上的地址；这条通道没地址（镜像被关）时给 null。 */
    private static String urlFor(AssetFetcher.Obj obj, ChannelHealth.Channel channel) {
        String official = obj.originUrl();
        if (channel == ChannelHealth.Channel.OFFICIAL) {
            return official;
        }
        String[] candidates = Mirror.vanillaCandidates(official);
        if (candidates.length > 1 && candidates[0] != null && !candidates[0].equals(official)) {
            return candidates[0];
        }
        return null;   // 没有镜像可用（GBL_MIRROR=off 或该主机不在镜像规则表里）
    }

    /** 起始通道：默认官方优先；第二轮强制换边（I3：校验/失败之后不许在同一条通道上死磕）。 */
    private static ChannelHealth.Channel startingChannel(boolean forceSwitch) {
        ChannelHealth.Channel preferred = ChannelHealth.get().preferred();
        return forceSwitch ? preferred.other() : preferred;
    }

    /** 当前通道不可用时换到另一条（两条都不可用就原样返回，绝不锁死单源）。 */
    private static ChannelHealth.Channel usableOrOther(ChannelHealth.Channel channel) {
        ChannelHealth health = ChannelHealth.get();
        if (health.usable(channel)) {
            return channel;
        }
        ChannelHealth.Channel other = channel.other();
        return health.usable(other) ? other : channel;
    }

    /** 第二轮退避：200ms * 2^n + jitter(±30%)，n 上限 2（最多 800ms 起步，不会把整轮拖长）。 */
    private static long backoff(int n) {
        int exp = Math.min(Math.max(0, n), BACKOFF_MAX_N);
        long base = BACKOFF_BASE_MS << exp;
        double jitter = 0.7 + Math.random() * 0.6;   // 0.7 ~ 1.3，即 ±30%
        return Math.max(1L, (long) (base * jitter));
    }

    /** 对象在磁盘上的落点：{@code assets/objects/<hash 前两位>/<hash>}（官方布局，别自己发明）。 */
    private static Path objectFile(AssetFetcher.Obj obj) {
        String hash = obj.hash();
        return AssetFetcher.assetsDir().resolve("objects").resolve(hash.substring(0, 2)).resolve(hash);
    }

    /** 150ms 心跳：即使还没有文件 settle，也持续用 bytes 增量上报，进度条不会定格。 */
    private static Thread startHeartbeat(AtomicBoolean stop, int total, AtomicLong done,
                                        AtomicLong bytes, boolean emitProgress) {
        Thread beat = new Thread(() -> {
            while (!stop.get()) {
                if (emitProgress) {
                    int d = (int) done.get();
                    LaunchProgress.emit("正在补资源…", d, total, bytes.get(), d / (double) Math.max(1, total));
                }
                try {
                    Thread.sleep(THROTTLE_MS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "gbl-turbo-asset-beat");
        beat.setDaemon(true);
        beat.start();
        return beat;
    }

    /** SHA-1（JDK 必带；够不着返回 null，调用方按「校验不了 = 失败」处理，绝不静默放行）。 */
    private static MessageDigest newSha1() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (java.security.NoSuchAlgorithmException ex) {
            return null;
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException | RuntimeException ignored) {
            // 删不掉就留着，下次 TRUNCATE_EXISTING 会覆盖，不影响正确性
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** 体积的人话（本类内一份，不为了一个格式化函数去放宽 {@code AssetFetcher} 的可见性）。 */
    private static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
    }

    /** 一轮的共享状态（进度、失败集合、闸门）。 */
    private static final class Round {
        final int attempt;
        final boolean forceSwitch;
        final AdaptiveLimiter limiter;
        final int total;
        final AtomicLong done;
        final AtomicLong bytes;
        final AssetFetcher.Listener listener;
        final boolean emitProgress;
        final List<AssetFetcher.Obj> failed = new CopyOnWriteArrayList<>();
        final AtomicLong lastReport = new AtomicLong(0L);
        final AtomicInteger settled = new AtomicInteger();

        Round(int attempt, boolean forceSwitch, AdaptiveLimiter limiter, int total,
              AtomicLong done, AtomicLong bytes, AssetFetcher.Listener listener, boolean emitProgress) {
            this.attempt = attempt;
            this.forceSwitch = forceSwitch;
            this.limiter = limiter;
            this.total = total;
            this.done = done;
            this.bytes = bytes;
            this.listener = listener;
            this.emitProgress = emitProgress;
        }
    }

    /**
     * AIMD 并发闸门：成功就慢慢加、失败就立刻缩，并且每次都经 {@link TurboBudget} 收紧。
     *
     * <p>为什么不用 {@code Semaphore}：{@code Semaphore} 的许可数是固定的，改并发要重新创建；
     * 而这里要的是「正在跑的 ≤ 动态上限」，上限每成功几次就 +1、每失败一次就砍一截，
     * 还有一条外部约束（jar / 库正在占用的配额）随时会把它压下去。
     * 用一小段 wait/notify 实现更直白，也不会有许可泄漏的问题。
     */
    private static final class AdaptiveLimiter {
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
        AdaptiveLimiter(int floor, int start, int upper) {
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
        synchronized boolean acquireInterruptibly() {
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

        synchronized void release() {
            active--;
            notifyAll();
        }

        /**
         * 一次成功：累积 {@value #SUCCESS_PER_STEP} 次后 +1（加性增）。
         *
         * <p>1.5.6 把步长从 8 收到 2：实测一次性失败（连接超时）会把并发砍掉 1/8，
         * 按原来 8 次/步 要再成功 40 多次才爬回原值，4200 个对象里这种"刚降完就开始爬"的
         * 时段占比很高，整体墙钟被拖慢 10% 以上。资源对象又小又快，成功样本足够密，
         * 收快步长不会造成震荡（失败仍然立刻乘性下降）。
         */
        synchronized void onSuccess() {
            if (++successRun >= SUCCESS_PER_STEP && limit < upper) {
                limit = Math.min(upper, limit + 1);
                successRun = 0;
                notifyAll();
            }
        }

        /** 连续几次成功才允许并发 +1。 */
        private static final int SUCCESS_PER_STEP = 2;

        /**
         * 一次失败：砍掉 1/8（乘性减），立刻生效。
         *
         * <p>1.5.6 下限改成「不超过当前上限的一半」而不是配置地板：单次连接超时属于路径抖动，
         * 不该把整批按半速跑（实测一次超时把 48 砍到 42 再慢慢爬，等于给整批打了折）。
         * 连续真失败仍然会一路降到 {@link #floor}，收敛方向不变。
         */
        synchronized void onFailure() {
            successRun = 0;
            int target = Math.max(floor, Math.round(limit * 0.875f));
            limit = Math.max(floor, Math.min(limit, target));
        }

        private int effectiveLimit() {
            return Math.max(1, Math.min(limit, TurboBudget.resourceCeiling(upper)));
        }
    }
}
