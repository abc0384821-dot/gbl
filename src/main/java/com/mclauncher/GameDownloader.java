package com.mclauncher;

import com.mclauncher.turbo.BadNet;
import com.mclauncher.turbo.SegmentStore;
import com.mclauncher.turbo.ThroughputMeter;
import com.mclauncher.turbo.TurboBudget;
import com.mclauncher.turbo.TurboNet;
import com.mclauncher.turbo.TurboScheduler;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 真下载器：把官方清单里每条版本的客户端 jar 拉到 {@code .minecraft/versions/<id>/}。
 *
 * <p>和界面彻底分开——界面只调 {@link #submit} / {@link #cancel}，拿 {@link Item} 渲染进度，
 * 既不拼路径、也不自己碰 {@code HttpClient}。五个刻意的选择：
 *
 * <ul>
 * <li><b>多段并发。</b>一个 jar 切成 {@value #SEGMENTS} 段、每段自己开一条 HTTP Range 请求
 * 写文件的不同位置，骗的是带宽而不是单条连接的限速（v0.4 说「下载速度快点」）。
 * 服务端不认 Range（不给 {@code Content-Length}）时自动退回单线程流式下载，进度照样有。</li>
 * <li><b>同时最多 {@value #MAX_ACTIVE} 个下载。</b>队列不是摆设：排在第 4 个以后的等着，
 * 不一起开——十几个连接打一个 CDN 谁都快不起来，也容易直接被限流。</li>
 * <li><b>失败就是失败，不假装成功。</b>一段连续失败 {@value #RETRY} 次才整任务判 FAILED。
 * 1.4.9 起失败<b>不再删</b> {@code .part}：半成品连同「每段写到哪儿」的状态文件一起留着，
 * 下次点「重试」用 HTTP {@code Range} 从已完成字节接着下，不从零来
 * （源变了 / 总长变了 / 段数变了就把半成品作废重来，绝不接错数据）。</li>
 * <li><b>下完就落 {@code version.json}。</b>{@code GameScanner} 扫的是 {@code versions} 下
 * 的目录加里面的 {@code version.json}，把类型、发行日、jar 相对路径写进去，
 * 扫盘那头不用为「GBL 下过的游戏」开后门——下完自动出现在游戏列表里。</li>
 * <li><b>总长拿不到就说拿不到。</b>HEAD 拿不到 {@code Content-Length} 时 {@code totalBytes} 给 -1，
 * 界面进度条走不确定态，不编一个「87%」出来。</li>
 * </ul>
 */
public final class GameDownloader {

    /** 一个任务最多切几段。再多对单个文件没好处，只是多一堆请求头。 */
    public static final int SEGMENTS = 6;
    /** 同时真正在下的任务数，其余排队等（0.9.2 r4：3→6，有界线程池不变）。 */
    public static final int MAX_ACTIVE = 6;
    /**
     * 一段连续失败几次才交给收尾处理。1.6.9 垃圾网：2 → 5（对齐 HMCL FetchTask.DEFAULT_RETRY=5），
     * 段文件是追加写的，每次重试从已写偏移接着要 Range，不会重下整段。
     */
    private static final int RETRY = BadNet.MAX_ATTEMPTS;
    /** 1.6.9：整轮下载失败后自动保留断点重试的次数（不再只靠用户再点一次）。 */
    private static final int MAX_FULL_RETRIES = 2;
    /** 1.6.9：元信息拉取失败（校园网抖动）时的尝试次数。 */
    private static final int META_RETRY = 3;
    /** 进度每 {@value #PROBE_MS} 毫秒往外吐一次：更密会让界面每帧重画进度条。 */
    private static final int PROBE_MS = 220;
    /** 0.9.2 r4：分段读超时 15s。1.6.9 垃圾网放宽到 25s，高延迟丢包链路不再频繁断流重来。 */
    private static final Duration CHUNK_TIMEOUT = Duration.ofSeconds(25);

    /** 0.9.2 r4 双源竞速预算（毫秒）：连接 6s；0.9.3 把首字节从 8s 放宽到 12s，
     *  直连慢线 / 单源 client.jar（piston-data 302 链）不再被首字节预算误杀。
     *  0.9.3 起改为 public：{@link FileFetch} 的双源竞速首字节预算复用同一常量，避免两处硬编码漂移。 */
    private static final int RACE_CONNECT_MS = 10_000;
    public static final int RACE_FIRST_BYTE_MS = 18_000;
    /**
     * 对外 UA（下载、拉元信息都用它，Mojang 那边看得到是哪个启动器在跑）。
     *
     * <p>v0.7.0 起引用 {@link LauncherApp#VERSION} 拼接：改版本只改 LauncherApp 一处，
     * 不再两处硬编码（v0.6.1 及以前这里写死过 {@code "GBL-Minecraft-Launcher/0.6.1"}）。
     */
    public static final String AGENT = "GBL-Minecraft-Launcher/" + LauncherApp.VERSION;

    /** 元信息（version.json）里客户端下载地址。只取这一个字段，正则够用。 */
    private static final Pattern CLIENT_URL =
            Pattern.compile("\"client\"\\s*:\\s*\\{[^{}]*?\"url\"\\s*:\\s*\"([^\"]+)\"",
                    Pattern.DOTALL);

    /** 一个任务现在什么状态。界面上那句话就是照着它写的，不做第二种口径。 */
    public enum State {
        /** 排在后面等位置。 */
        QUEUED,
        /** 正在下。 */
        DOWNLOADING,
        /** 下完落盘了。 */
        DONE,
        /** 重试到头还是失败。 */
        FAILED,
        /** 被「移出」/「清空」掉。 */
        CANCELLED
    }

    /** 交给界面的一个任务快照，每 {@value #PROBE_MS} 换一份新的，界面整行重画。 */
    public record Item(String id, VersionManifest.Kind kind, Instant released, State state,
                       long doneBytes, long totalBytes, long bytesPerSecond, String note) {
        /** 0~100 的整数百分比；总长未知时给 -1，界面走不确定态。 */
        public int percent() {
            return totalBytes <= 0 ? -1
                    : (int) Math.min(100L, doneBytes * 100 / totalBytes);
        }
    }

    /** 进度出口。回调发生在下载线程上——接的人要自己往 FX 线程送。 */
    public interface Sink {
        void onUpdate(Item item);
    }

    /** 一个任务的全部可变状态。界面只读 {@link Item}，这些字段全在下载线程上动。 */
    private static final class Job {
        final String id;
        final VersionManifest.Kind kind;
        final Instant released;
        /** 清单给的「版本元信息」地址（version.json 那份）。 */
        final String url;
        /**
         * 真正下的是哪个地址；{@code run()} 开头从元信息里抠 {@code client.url}。
         *
         * <p>0.9.2 r4：初值是 {@link Mirror#rewriteVanilla} 恒镜像改写（保留指纹），
         * {@link #attemptDownload} 双源竞速后会覆盖成<b>胜出线路</b>；
         * 竞速的官方候选来自 {@link #jarUrlOfficial}。
         */
        volatile String jarUrl;
        /** 改写前的官方地址：{@link #attemptDownload} 用它经 {@link Mirror#vanillaCandidates} 生成双源候选。 */
        volatile String jarUrlOfficial;
        /** 已经整体重跑过没有——只兜底重试一次，别在竞速↔重跑之间绕圈。 */
        volatile boolean triedOfficial;
        /** 1.6.9 垃圾网：整轮自动重试计数（保留段级断点，最多 {@link #MAX_FULL_RETRIES} 次）。 */
        volatile int fullRetries;
        State state = State.QUEUED;
        final AtomicLong done = new AtomicLong();
        volatile long total;
        volatile long bps;
        volatile String note = "";
        /** 取消是跨线程给的：段线程每读一段都要问一句。 */
        final AtomicBoolean cancelled = new AtomicBoolean();
        /** 速率探针的自停开关。任务一收尾就得关，不然探针线程赖着不走。 */
        volatile AtomicBoolean probeStop;
        /**
         * 0.8.6：{@link #resolveJarUrl} 拉到的**官方完整 version.json 原文**。
         * 落盘时顺手写进 {@code ~/.gbl/cache/versions/<id>.json}，让「下载完」= 元信息齐，
         * 干净机器第一次启动不必再靠网络补元信息。
         */
        volatile String metaJson;
        /**
         * 0.9.3：{@link #fetchText} 拉元信息时记录的双源竞速失败原因（空串 = 没失败 / 没拉过）。
         * {@link #resolveJarUrl} 据此把「双源竞速拉元信息失败」与「JSON 真没 client.url」分流，
         * 前者转交 {@link #vanillaBackoff} 直连官方重拉，不再误判成「官方没给客户端地址」。
         */
        volatile String metaStatus = "";
        /**
         * 1.6：元信息里 {@code downloads.client.sha1}（小写 hex，拿不到为 null）。
         *
         * <p>段级续传的<b>身份凭据</b>：{@link SegmentStore#open} 的 {@code validator} 传 null（不信
         * ETag），能判「磁盘上那半份还是不是这个 jar」的就只剩它——两边都有值且一致才敢续，
         * 没有它（精简版 json / 老清单）就只能整份重下。落盘时同一个值交给
         * {@link SegmentStore#commit} 校验，等于把「下完的 jar 对不对」也钉在同一份元信息上。
         */
        volatile String jarSha1;
        /**
         * 1.4.9 断点续传：本轮各段「下一个待写字节」的绝对偏移（下标 = 段号）。
         *
         * <p>只由段线程在写状态文件时读写，段线程之间写的是不同下标，收尾判定靠
         * {@code AtomicLong alive} 的减计数建立 happens-before，不需要额外锁。
         */
        volatile long[] segmentOffsets;
        /** 1.4.9：本轮切了几段（与状态文件里的 {@code segs} 对齐校验）。 */
        volatile int segmentCount;
        /** 1.4.9：本轮的总长（段线程写断点状态时要用，避免层层传参）。 */
        volatile long resumeTotal;
        /** 1.4.9：状态文件写盘的互斥锁——多个段线程同时收尾，绝不并发写同一份状态。 */
        final Object resumeLock = new Object();

        Job(String id, VersionManifest.Kind kind, Instant released, String url) {
            this.id = id;
            this.kind = kind;
            this.released = released;
            this.url = url;
            this.jarUrl = url;   // run() 开头会换成真的客户端地址；换不到就判失败，不拿元信息充数
        }
    }

    /** {@link #resolveJarUrl} 的结果：成功带客户端地址，失败带原因以便 {@link #run} 分流。 */
    private static final class Resolution {
        /** 成功：客户端 jar 地址。 */
        final String clientUrl;
        /** 失败原因：是否「元信息双源竞速失败」（而不是 JSON 真没有 client.url）。 */
        final boolean metaRaceFailed;
        /** 双源竞速失败时的状态描述（来自 RaceFetch 的两路状态）。 */
        final String metaStatus;

        Resolution(String clientUrl) {
            this.clientUrl = clientUrl;
            this.metaRaceFailed = false;
            this.metaStatus = "";
        }

        Resolution(boolean metaRaceFailed, String metaStatus) {
            this.clientUrl = null;
            this.metaRaceFailed = metaRaceFailed;
            this.metaStatus = metaStatus == null ? "" : metaStatus;
        }
    }

    /**
     * 1.6：段残渣的一次性清理闸门——每进程只扫一次（见 {@link #GameDownloader()}）。
     *
     * <p>必须 {@code static} 且声明在 {@link #DEFAULT} <b>之前</b>：{@link #DEFAULT} 的静态初始化
     * 会调构造器，构造器里要读它；声明在后面，那一刻它还是 {@code null}。
     */
    private static final AtomicBoolean SWEPT = new AtomicBoolean();

    /** 全局这一个。界面、自测都走它，省得 instance 到处传。 */
    public static final GameDownloader DEFAULT = new GameDownloader();

    /**
     * 队列的静态影子，给自测看。和 {@code queuedVersions} 那套一个道理：
     * {@code Snapshot} 的任务是枚举常量，碰不到实例字段，必须在 {@code buildPages()} 指一次。
     */
    static Map<String, Job> jobs = new LinkedHashMap<>();

    /** 每个任务一把速率探针，跟着任务生命周期开关。 */
    private static final Map<String, Thread> PROBES = new LinkedHashMap<>();

    private final LinkedHashMap<String, Job> list = new LinkedHashMap<>();
    private Sink sink;
    /**
     * 1.6：本类<b>不再持有线程池</b>——所有任务（任务本体、分段、失败换源重跑）都提交到
     * {@link TurboScheduler} 的 jar 车道。原来这里是一个 {@code MAX_ACTIVE × SEGMENTS = 36} 的固定池，
     * 36 个线程本身就是「全仓在途」里最大的一个黑洞：它自己知道开了几条，别人不知道，加起来也没人数。
     *
     * <p>线程仍然是 daemon（统一池保证），{@code Platform.exit()} 之后 JVM 不会被下载线程吊住
     * （v0.4 自测 420 秒才被按树杀的那个坑）。
     */
    /**
     * 1.6：分段续发与竞速共用全仓唯一的 {@link TurboNet#client()}
     * （HTTP/1.1 + {@code ProxyRoute.selector()} + {@code Redirect.NEVER} + 6s 连接超时）。
     *
     * <p>重定向策略从 {@code NORMAL} 换成 {@code NEVER} 不影响功能：正常路径上
     * {@link #attemptDownload} 已经把 {@code job.jarUrl} 换成 {@link RaceFetch} 跟完 302 之后的
     * <b>最终直链</b>，分段请求打的就是那个地址；真的再遇到 3xx 时，这里会诚实地判失败并
     * 走 {@link #fail} 的「换官方地址整体重跑一次」兜底，而不是悄悄跟随一条出海慢线。
     */
    private static HttpClient client() {
        return TurboNet.client();
    }

    /** 竞速专用 client：与 {@link #client()} 是同一个实例（全仓唯一，不另建连接池）。 */
    private static HttpClient raceClient() {
        return TurboNet.client();
    }

    private GameDownloader() {
        // 单例在 DEFAULT
        // 1.6：入口的一次性清理——扫掉「目标已在却留着账本」「账本超过 7 天」的段残渣
        // （见 SegmentStore#sweep）。放在单例初始化里：DEFAULT 只建一次，清理也就只跑一次；
        // 且此处 Platform.minecraftDir() 只读系统属性，不依赖 JavaFX / 图形初始化，随时可算。
        if (SWEPT.compareAndSet(false, true)) {
            try {
                // 1.6.5：jar 残渣在 .minecraft/versions/<id>/，非递归扫 .minecraft 根一个都看不到；
                // 改成从 versions 往下扫一层（SegmentStore#sweepTree）。
                com.mclauncher.turbo.SegmentStore.sweepTree(com.mclauncher.GameScanner.versionsDir(), 1);
            } catch (RuntimeException ignore) {
                // 清理是尽力而为：目录不存在 / 无权限都不该让下载器起不来
            }
        }
    }

    /** {@code Snapshot} 用的静态影子，必须在 {@code buildPages()} 里指一次。 */
    public static Set<String> jobIds() {
        return jobs.keySet();
    }

    /** 装进度出口；给 null 就是不再要（退出前用）。 */
    public synchronized void setSink(Sink sink) {
        this.sink = sink;
    }

    /**
     * 把一个版本排进下载队列：有空位就立刻下，否则排队。
     *
     * @return 这个任务现在的样子，界面可以马上画一行「排队中」
     */
    public synchronized Item submit(String id, VersionManifest.Kind kind, Instant released, String url) {
        Job job = new Job(id, kind, released, url);
        list.put(id, job);
        jobs = list;
        pump();
        return item(id);
    }

    /** 队列里所有任务（按排入顺序）。 */
    public synchronized List<Item> items() {
        List<Item> out = new ArrayList<>();
        for (Job job : list.values()) {
            out.add(snapshotOf(job));
        }
        return out;
    }

    /** 指定任务现在什么样；排过队才有，没排过给 null。 */
    public synchronized Item item(String id) {
        Job job = list.get(id);
        return job == null ? null : snapshotOf(job);
    }

    /** 这个版本装了没有：目录在、jar 也在，就不用再下一遍。 */
    public static boolean installed(String id) {
        Path dir = GameScanner.versionsDir().resolve(id);
        return Files.isRegularFile(dir.resolve(id + ".jar"));
    }

    /**
     * 移出队列。正在下的先掐断（下载线程自己收尾），这一项就没了。
     *
     * @return 之前是不是真在排着
     */
    public synchronized boolean remove(String id) {
        Job job = list.remove(id);
        jobs = list;
        if (job != null) {
            job.cancelled.set(true);
            job.state = State.CANCELLED;
            stopProbe(job);   // 1.7：任务已移出，速率探针立刻收掉；之后重排同一 id 能重新起探针
            emit(snapshotOf(job));
            pump();
        }
        return job != null;
    }

    /**
     * 1.7 下载中心：重试一个失败 / 已取消的原版下载任务。
     *
     * <p>新建同 id 的 Job 重新排队，盘上的段文件与断点账本（{@code SegmentStore}）原样保留，
     * 续传由它自己从已写字节接着要 Range，不重下整份。
     */
    public synchronized boolean retry(String id) {
        Job old = list.get(id);
        if (old == null || (old.state != State.FAILED && old.state != State.CANCELLED)) {
            return false;
        }
        old.cancelled.set(true);
        stopProbe(old);
        list.remove(id);
        Job fresh = new Job(old.id, old.kind, old.released, old.url);
        list.put(id, fresh);
        jobs = list;
        pump();
        return true;
    }

    /** 1.7 下载中心：把已失败 / 已取消的任务行移出队列；返回移走数量。 */
    public synchronized int clearFinished() {
        int n = 0;
        for (String id : new ArrayList<>(list.keySet())) {
            Job job = list.get(id);
            if (job != null && (job.state == State.FAILED || job.state == State.CANCELLED)) {
                if (remove(id)) {
                    n++;
                }
            }
        }
        return n;
    }

    /** 清空队列：每一个都按「移出」处理，正在下的也掐掉。 */
    public synchronized void clear() {
        for (String id : new ArrayList<>(list.keySet())) {
            remove(id);
        }
    }

    /** 队列里还有几个在排 / 在下。 */
    public synchronized int active() {
        int n = 0;
        for (Job job : list.values()) {
            if (job.state == State.QUEUED || job.state == State.DOWNLOADING) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ 调度

    /** 有空位就把排在前面的拉起来。队列每次变动都调一次。 */
    private synchronized void pump() {
        int running = 0;
        for (Job job : list.values()) {
            if (job.state == State.DOWNLOADING) {
                running++;
            }
        }
        for (Job job : list.values()) {
            if (job.state != State.QUEUED) {
                continue;
            }
            if (running >= MAX_ACTIVE) {
                break;   // 前面堵着，后面的乖等着——这就是「队列」和「一次性全开」的区别
            }
            running++;
            job.state = State.DOWNLOADING;
            TurboScheduler.execute(TurboScheduler.Lane.JAR, () -> run(job));
        }
    }

    /** 一个任务的完整生命周期：探长度 → 分段下 → 落盘 → 收尾。 */
    private void run(Job job) {
        // [turbo-transport:begin] jar 阶段标记：让配额与诊断知道「大文件正在跑」，
        // 资源/元数据车道据此让路（口径见 TurboBudget#resourceCeiling）。
        TurboScheduler.begin(TurboScheduler.Lane.JAR);
        Path dir = GameScanner.versionsDir().resolve(job.id);
        // 1.6：落盘目标就是最终 jar 本身。段文件 / 账本由 SegmentStore 放在它旁边
        // （<id>.jar.part.0 .. .5 与 <id>.jar.part.json），合并与原子改名也在它里面做。
        Path target = dir.resolve(job.id + ".jar");
        startProbe(job);
        try {
            Files.createDirectories(dir);
            // 1.6.5：本版本目录里「目标已在却留着账本 / 过期段残渣」先收掉。放在 installed() 早退
            // 之前：以前这里直接 finish 交差，段残渣永远没人接手（QUIET 静默窗口保证不误删活跃段）。
            com.mclauncher.turbo.SegmentStore.sweep(dir);
            if (installed(job.id)) {
                // 1.4.9：已经装好了就别碰半成品——以前这里会把残留的 .part 挪成 .jar
                // （finish 见 part 存在就 move），等于拿半个文件盖掉一个装好的游戏。
                // 1.6：旧单文件 .part 与 .part.state 一并清掉（段残渣由 SegmentStore 管，这里不碰）。
                discardPart(legacyPart(target));
                finish(job, dir, null, "已经装好了");
                return;
            }
            // 清单里那个 url 是「版本元信息的地址」，不是 jar 本体——照它下下来的是 40 KB 的
            // version.json（v0.4 首跑就这么装出俩假游戏）。真正的客户端地址在元信息的
            // {@code client.url} 里，先抠出来再分段下。
            Resolution res = resolveJarUrl(job);
            if (res == null) {
                // 清单没给元信息地址 / JSON 真没有 client.url → 诚实地判失败
                // （以前是「退回按元信息地址下」——下下来 40 KB version.json 被当成装好的游戏）。
                fail(job, "官方这个版本没给客户端下载地址");
                return;
            }
            if (res.metaRaceFailed) {
                // (b) 元信息双源竞速失败：不是「官方没给客户端地址」，而是元信息本身没拉下来。
                // 直连官方元信息重拉一次，避免把「元数据没拉下来」误判成「没客户端」而永久 FAILED。
                System.err.println("[download] 「" + job.id + "」0.9.3 元信息双源竞速失败："
                        + res.metaStatus);
                vanillaBackoff(job, target);
                return;
            }
            // 官方地址留着（作为竞速的官方候选 + 失败兜底重试），jarUrl 先按恒镜像改写（保留 rewriteVanilla 指纹）。
            // 0.9.2 r4：attemptDownload 会改用 vanillaCandidates(jarUrlOfficial) 一次双源竞速，
            // 胜出线路覆盖 jarUrl；piston-data（client.jar）按规则表不改写、退化为单源，
            // 不再有「先镜像、等超时、再回落官方」的串行链。
            // 0.9.3：jarUrlOfficial 在 attemptDownload 之前就赋值，确保后续若失败，
            // fail() 的官方兜底重试路径也能正确触发。
            job.jarUrlOfficial = res.clientUrl;
            job.jarUrl = Mirror.rewriteVanilla(res.clientUrl);
            attemptDownload(job, target);
        } catch (IOException | RuntimeException ex) {
            System.err.println("[download] 「" + job.id + "」失败: " + ex);
            fail(job, describe(ex));
        } finally {
            // 1.4.9：这里**不再** stopProbe / 删半成品。
            // 分段下载是异步的（downloadSegmented 提交完就返回），run() 走到这里时各段可能还在下：
            // 早停速率探针会让队列行的「X MB/s」从第一秒就冻住；删残片更会把正在写的文件抽走。
            // 速率探针改由收尾口停（finish / fail 的终态分支），残片由 SegmentStore 自己收
            // （commit / discard），这里只清 1.4.9 遗留的 .part.state。
            keepOrDropResume(job, target);
            // [turbo-transport:end] 与上面的 begin 严格配对：无论成功 / 失败 / 异常都要落回标记
            TurboScheduler.end();
        }
    }

    /**
     * 1.4.9：收尾时决定半成品留还是删。
     *
     * <p>规则只有三条，宁可信「没下完」也不删用户已经花流量换来的字节：
     * <ul>
     *   <li>已经装好（{@code <id>.jar} 在）或本轮 DONE → 删 .part 与状态文件，磁盘干净；</li>
     *   <li>文件本来就不在 → 什么都不用做；</li>
     *   <li>其余（失败 / 取消）→ <b>留着</b>，下次点「重试」用 Range 从已完成字节续。</li>
     * </ul>
     */
    /**
     * 1.6：任务收尾时的旧残渣处理。
     *
     * <p>1.4.9 那套「一个 {@code <id>.jar.part} 写到底 + {@code .part.state} 记每段偏移」已经整条被
     * {@link SegmentStore} 取代：段文件 {@code <id>.jar.part.N} 与账本 {@code <id>.jar.part.json}
     * 由它自己的 {@code fresh()} / {@code discard()} / {@code commit()} 收干净，这里只删
     * {@code .part.state} ——本版 {@code validator=null}，旧残片一律不认、直接重下，
     * 留着这份偏移表只会让下一轮排查误以为还有断点可续。
     */
    private static void keepOrDropResume(Job job, Path target) {
        if (target == null) {
            return;
        }
        Path legacy = legacyPart(target);
        if (legacy != null && Files.isRegularFile(legacy)) {
            System.out.println("[download] 「" + job.id + "」1.4.9 遗留半成品 "
                    + legacy.getFileName() + " 不再复用（1.6 改走段级续传，旧残片下一轮 open 时清掉）");
        }
        clearResumeState(legacy);
    }

    /**
     * 1.4.9 的单文件残片路径 {@code <id>.jar.part}。
     *
     * <p>1.6 起这个名字只剩两个用途：①清掉老版本留下的残渣 ②{@link SegmentStore#singlePart()} 的
     * 合并中转名（服务端不认 Range 时的整文件模式、以及分段合并的临时文件）。真正的「写到哪儿」
     * 全在 {@code <id>.jar.part.N} 的 size 里。
     */
    private static Path legacyPart(Path target) {
        return target == null ? null
                : target.resolveSibling(target.getFileName().toString() + ".part");
    }

    // ------------------------------------------------------- 1.4.9 断点续传状态

    /**
     * 断点状态文件路径：与 {@code <id>.jar.part} 同目录的 {@code <id>.jar.part.state}。
     *
     * <p>为什么另开一个文件而不是把状态塞进 .part 末尾：.part 的每个字节都必须是真的游戏 jar
     * 内容（最后直接 move 成 .jar），往里掺元数据就把文件本身污染了。
     */
    private static Path resumeStatePath(Path part) {
        return part == null ? null
                : part.resolveSibling(part.getFileName().toString() + ".state");
    }

    /** 续传身份里的「源」：官方客户端地址（镜像只是同一份文件的另一条线路，不参与判定）。 */
    private static String resumeSource(Job job) {
        return job.jarUrlOfficial != null && !job.jarUrlOfficial.isBlank()
                ? job.jarUrlOfficial : job.jarUrl;
    }

    /**
     * 写断点状态：源地址 + 总长 + 段数 + 每段的「下一个待写字节」。
     *
     * <p>先写临时文件再原子 move：进程被杀在写状态的中途时，绝不会留下一份半截状态被下次误认。
     * 写完状态失败只打日志——磁盘不让写也不该把一次成功的下载判成失败。
     */
    private static void saveResumeState(Job job, Path part, long total, long[] next) {
        if (part == null || next == null || total <= 0) {
            return;
        }
        String source = resumeSource(job);
        if (source == null || source.isBlank()) {
            return;
        }
        StringBuilder sb = new StringBuilder(96 + next.length * 12);
        sb.append("GBLPART1\n")
                .append("url=").append(source).append('\n')
                .append("total=").append(total).append('\n')
                .append("segs=").append(next.length).append('\n')
                .append("next=");
        for (int i = 0; i < next.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(next[i]);
        }
        sb.append('\n');
        Path state = resumeStatePath(part);
        synchronized (job.resumeLock) {
            try {
                Path tmp = state.resolveSibling(state.getFileName().toString() + ".tmp");
                Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
                Files.move(tmp, state, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException | RuntimeException ex) {
                System.err.println("[download] 「" + job.id + "」断点状态写不进（不影响本次下载）: " + ex);
            }
        }
    }

    /** 删掉断点状态（不分段 / 装好 / 源作废时用）。 */
    private static void clearResumeState(Path part) {
        deleteQuietly(resumeStatePath(part));
    }

    /**
     * 读断点状态并算出「每段从哪儿接着写」；只要有一项对不上就返回 {@code null}（= 从头下）。
     *
     * <p>校验项（任一不符即作废，绝不把上一份文件的数据接到新文件上）：
     * <ol>
     *   <li>状态文件版本头 {@code GBLPART1}；</li>
     *   <li>源地址与本次一致（镜像 ↔ 官方切换不算变源，两边同一份文件）；</li>
     *   <li>总长、段数与本次一致（总长变了就是另一个文件）；</li>
     *   <li>每段偏移落在本段字节区间内，且不超过 .part 实际落盘大小
     *       ——超出说明状态比文件新（掉电 / 强杀），只认磁盘上真有的字节。</li>
     * </ol>
     *
     * @return 长度 = 段数的偏移数组（每段下一个待写字节的绝对位置）；不可续传返回 null
     */
    private static long[] loadResumeOffsets(Job job, Path part, long total, int segments) {
        if (part == null || segments <= 0 || total <= 0 || !Files.isRegularFile(part)) {
            return null;
        }
        Path state = resumeStatePath(part);
        if (state == null || !Files.isRegularFile(state)) {
            return null;
        }
        long fileSize;
        try {
            fileSize = Files.size(part);
        } catch (IOException ex) {
            return null;
        }
        if (fileSize <= 0L) {
            return null;
        }
        String source = null;
        long stateTotal = -1L;
        int stateSegs = -1;
        long[] stateNext = null;
        try {
            List<String> lines = Files.readAllLines(state, StandardCharsets.UTF_8);
            if (lines.isEmpty() || !"GBLPART1".equals(lines.get(0).trim())) {
                return null;   // 不是我们的格式（旧版本 / 手改 / 残留空文件）
            }
            for (int i = 1; i < lines.size(); i++) {
                String line = lines.get(i);
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String value = line.substring(eq + 1).trim();
                switch (key) {
                    case "url" -> source = value;
                    case "total" -> stateTotal = parseLongOr(value, -1L);
                    case "segs" -> stateSegs = (int) parseLongOr(value, -1L);
                    case "next" -> stateNext = parseOffsets(value);
                    default -> {
                        // 未知键忽略：以后加字段不会让老状态整份作废
                    }
                }
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("[download] 「" + job.id + "」断点状态读不了，按从头下: " + ex);
            return null;
        }
        if (!Objects.equals(source, resumeSource(job))
                || stateTotal != total
                || stateSegs != segments
                || stateNext == null
                || stateNext.length != segments) {
            return null;
        }
        long[] next = new long[segments];
        long already = 0L;
        for (int i = 0; i < segments; i++) {
            long from = total * i / segments;
            long to = total * (i + 1) / segments - 1;
            long offset = stateNext[i];
            if (offset < from || offset > to + 1) {
                return null;   // 状态坏了：宁可整份重下，也不接错位置的数据
            }
            // 状态可能比磁盘新（写完状态后被强杀，页缓存还没落盘）：只信真在文件里的字节
            if (offset > fileSize) {
                offset = Math.max(from, fileSize);
            }
            next[i] = offset;
            already += offset - from;
        }
        return already > 0L ? next : null;   // 一个字节都没续上就不算续传
    }

    /** 解析 long，失败给默认值（状态文件坏掉时整份作废，不抛异常）。 */
    private static long parseLongOr(String text, long fallback) {
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    /** 解析「1,2048,4096」这种偏移列表，任何一格不合法就整份作废。 */
    private static long[] parseOffsets(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String[] cells = text.split(",");
        long[] out = new long[cells.length];
        for (int i = 0; i < cells.length; i++) {
            long value = parseLongOr(cells[i], -1L);
            if (value < 0L) {
                return null;
            }
            out[i] = value;
        }
        return out;
    }

    /**
     * 0.9.2 r4：双源竞速选线 + 从 Winner 拿长度 / 分片标志，<b>不再发每文件 HEAD probe</b>。
     * 镜像与官方同时发 GET、取最快 2xx；{@code w.contentLength()} 作 total（缺失 -1），
     * {@code w.acceptRanges()} 决定要不要分片，{@code w.close()} 放 finally。
     * 大 jar 且服务端认 Range 时改用胜出线路分段并发，其余直接从 {@code w.stream()} 单流灌到底。
     * 两路全失败时 {@code RaceFetch} 的 {@code IOException} 带两路状态，交由 {@link #fail} 记日志，不静默吞。
     */
    private void attemptDownload(Job job, Path target) {
        String official = job.jarUrlOfficial != null ? job.jarUrlOfficial : job.jarUrl;
        String[] c = Mirror.vanillaCandidates(official);
        RaceFetch.Winner w = null;
        try {
            w = RaceFetch.race(c[0], c.length > 1 ? c[1] : null,
                    RACE_CONNECT_MS, RACE_FIRST_BYTE_MS, raceClient());
            long total = w.contentLength();       // 缺失 -1
            boolean ranges = w.acceptRanges();
            job.jarUrl = w.url();                 // 记住胜出线路，分段续发用
            job.done.set(0);                      // 本轮从零计（续传时下面会按已完成字节补回来）
            job.total = total;
            emit(snapshotOf(job));
            if (ranges && total > 4 * 1024 * 1024L) {
                // 大 jar + 服务端认 Range：关掉竞速流，用胜出线路走段级并发（每段一个文件，可断点续传）
                w.close();
                w = null;
                downloadSegmented(job, target, total);
            } else {
                // 要么文件小、要么服务端不认 Range：只能一条流从头灌到底（整文件模式，半成品不可续）
                clearResumeState(legacyPart(target));
                streamWinner(job, target, w, total);
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("[download] 「" + job.id + "」竞速 / 下载失败: " + ex);
            if (!autoRetry(job, describe(ex))) {
                fail(job, describe(ex));
            }
        } finally {
            if (w != null) {
                try {
                    w.close();
                } catch (IOException ignored) {
                    // 关闭失败不影响结果
                }
            }
        }
    }

    /**
     * 0.9.2 r4：从竞速胜出的 {@code w.stream()} 单流灌进落盘文件，边读边记字节数。
     *
     * <p>1.4.9：这条路径<b>不可续传</b>（一条流没有分段锚点），所以每次都从头写，绝不把这次的内容
     * 接到上次的残渣后面。1.6：落盘改成 {@link SegmentStore} 的整文件模式（{@code markSingle()}），
     * 合并 / 校验 / 原子改名 / 清账本全由 {@code commit()} 一次做完。
     */
    private void streamWinner(Job job, Path target, RaceFetch.Winner w, long total) throws IOException {
        String identity = job.jarUrlOfficial != null && !job.jarUrlOfficial.isBlank()
                ? job.jarUrlOfficial : job.jarUrl;
        SegmentStore store = SegmentStore.open(identity, target, Math.max(0L, total),
                SEGMENTS, job.jarSha1, null);
        try {
            store.markSingle();   // 整文件模式：删掉可能残留的段文件，账本改记 single
            try (OutputStream out = Files.newOutputStream(store.singlePart(),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING);
                 InputStream in = w.stream()) {
                pumpInto(job, out, in, new AtomicLong(), -1L);
            }
        } catch (IOException | RuntimeException ex) {
            store.discard();
            throw ex;
        }
        settle(job, store, total);
    }

    /**
     * 文件大小：HEAD 拿 {@code Content-Length}。
     *
     * <p><b>0.9.2 r4 起停用（保留方法，不再调用）：</b>长度改由
     * {@link #attemptDownload} 从竞速 {@code Winner.contentLength()} 直接取，
     * 不再为每个文件多发一次 HEAD、也不再为慢线白等一个超时。
     * 拿不到（CDN 不理 HEAD，或者给了 chunked）就返回 -1，调用方退回流式下载——
     * 总长未知不编一个数字出来。
     */
    /**
     * 元信息里那个 {@code client.url} 才是客户端 jar；抠不到返回 null（调用方判失败）。
     *
     * <p>0.9.3：把「双源竞速拉元信息失败」与「JSON 真没 client.url」两种 null 情况分开返回——
     * 前者（{@code metaRaceFailed=true}）交给 {@link #run} 转 {@link #vanillaBackoff} 直连官方重拉，
     * 不再误判成「官方这个版本没给客户端下载地址」而永久 FAILED。</p>
     */
    private Resolution resolveJarUrl(Job job) {
        if (job.url == null || job.url.isBlank()) {
            return null;
        }
        String text = fetchText(job);
        if (text == null || text.isBlank()) {
            // 两种 null 情况在此分流：
            //  (b) 元信息双源竞速失败 / 内容为空（metaStatus 非空）→ 交给 run() 转 vanillaBackoff；
            //  (a) 元信息拿到了但 JSON 里没有 client.url（metaStatus 仍为空）→ 真没地址，诚实判失败。
            if (job.metaStatus != null && !job.metaStatus.isBlank()) {
                return new Resolution(true, job.metaStatus);
            }
            return null;
        }
        // 0.8.6：这份就是官方完整版元信息，留着 finish 时写缓存（见 cacheFullMeta）
        job.metaJson = text;
        job.jarSha1 = clientSha1(text);
        Matcher hit = CLIENT_URL.matcher(text);
        if (!hit.find()) {
            System.err.println("[download] 「" + job.id + "」的元信息里没有 client.url");
            return null;
        }
        return new Resolution(hit.group(1));
    }

    /**
     * 从版本元信息里取 {@code downloads.client.sha1}（1.6 段级续传的身份凭据）。
     *
     * <p>用 {@link Json} 真解析而不是正则：一份 version.json 里 libraries / assetIndex 各有一堆
     * {@code sha1}，只有 {@code downloads.client} 这个才是客户端 jar 的。取不到（精简版 json、
     * 老清单、字段被手改）就返回 null —— 那样 {@link SegmentStore#open} 会 fresh() 从头下，
     * 绝不用「猜的哈希」去认一份可能不是同一个文件。
     */
    private static String clientSha1(String metaJson) {
        if (metaJson == null || metaJson.isBlank()) {
            return null;
        }
        try {
            Object parsed = Json.parse(metaJson);
            if (parsed instanceof Map<?, ?> root
                    && root.get("downloads") instanceof Map<?, ?> downloads
                    && downloads.get("client") instanceof Map<?, ?> client
                    && client.get("sha1") instanceof String sha1
                    && sha1.matches("[0-9a-fA-F]{40}")) {
                return sha1.toLowerCase(Locale.ROOT);
            }
        } catch (RuntimeException ex) {
            System.err.println("[download] 元信息解析不出 client.sha1（续传退化为整份重下）: " + ex);
        }
        return null;
    }

    /**
     * 拉一份纯文本（版本 JSON 全文，0.9.2 r2 起要整份落盘，不只是抠 {@code client.url}）。
     *
     * <p>0.9.2 r4：改 {@link Mirror#vanillaCandidates} 双源候选一次竞速——镜像与官方同时发 GET、
     * 取最快 2xx，不再「先镜像、失败再串行回落官方」；{@code w.close()} 放 finally。
     * 两路全失败时 {@code RaceFetch} 的 {@code IOException} 已含两路状态，记日志不静默吞。
     */
    /**
     * 拉一份纯文本（版本 JSON 全文，0.9.2 r2 起要整份落盘，不只是抠 {@code client.url}）。
     *
     * <p>0.9.2 r4：改 {@link Mirror#vanillaCandidates} 双源候选一次竞速——镜像与官方同时发 GET、
     * 取最快 2xx，不再「先镜像、失败再串行回落官方」。0.9.3：竞速失败时把两路状态写进
     * {@link Job#metaStatus}，供 {@link #resolveJarUrl} 区分「竞速失败」与「JSON 没 client.url」。</p>
     */
    private String fetchText(Job job) {
        String[] c = Mirror.vanillaCandidates(job.url);
        // 1.6.9 垃圾网：元信息也吃抖动，最多试 META_RETRY 次（指数退避），别一次超时就整轮判死
        for (int attempt = 0; attempt < META_RETRY; attempt++) {
            RaceFetch.Winner w = null;
            try {
                w = RaceFetch.race(c[0], c.length > 1 ? c[1] : null,
                        RACE_CONNECT_MS, RACE_FIRST_BYTE_MS, raceClient());
                String text = new String(w.stream().readAllBytes(), StandardCharsets.UTF_8);
                if (!text.isBlank()) {
                    return text;
                }
                job.metaStatus = "元信息内容为空";
                System.err.println("[download] 「" + job.url + "」元信息内容为空");
            } catch (IOException | RuntimeException ex) {
                // RaceFetch 抛出的 IOException 已含两路状态，原样记进 metaStatus 供上层透传
                job.metaStatus = "元信息双源竞速失败（" + ex.getMessage() + "）";
                System.err.println("[download] 「" + job.url + "」第 " + (attempt + 1)
                        + " 次元信息双源竞速失败: " + ex);
            } finally {
                if (w != null) {
                    try {
                        w.close();
                    } catch (IOException ignored) {
                        // 关闭失败不影响结果
                    }
                }
            }
            if (attempt + 1 < META_RETRY) {
                sleepQuietly(BadNet.backoffMs(attempt));
            }
        }
        return null;
    }

    /**
     * 0.9.3：元信息双源竞速失败后的官方兜底——直连（不走镜像）官方版本元信息地址重拉一次，
     * 抠出 {@code client.url} 后整轮重跑。镜像那一路竞速失败时，官方源往往还能正常拿到元信息，
     * 避免把「元数据没拉下来」误判成「官方这个版本没给客户端下载地址」而永久 FAILED。
     *
     * <p>只重试一次：成功就走正常 {@link #attemptDownload}；仍失败则诚实地 fail
     * （此时确属拿不到元信息）。调用前会先把 {@code jarUrlOfficial} 置为官方客户端地址，
     * 保证后续若仍失败，{@link #fail} 的官方兜底重试路径也能正确触发（带 0.9.3 指纹）。</p>
     *
     * @param job 当前任务
     * @param target 落盘目标（最终 jar；段文件与账本由 SegmentStore 放在它旁边）
     */
    private void vanillaBackoff(Job job, Path target) {
        String text = fetchOfficialMeta(job.url);
        if (text == null || text.isBlank()) {
            // 官方元信息也拉不下来：确属拿不到，诚实判失败（带 0.9.3 指纹 + 双源状态，便于排查竞速失败）
            fail(job, "0.9.3 元信息双源竞速失败" + "：" + job.metaStatus);
            return;
        }
        job.metaJson = text;
        job.jarSha1 = clientSha1(text);
        Matcher hit = CLIENT_URL.matcher(text);
        if (!hit.find()) {
            System.err.println("[download] 「" + job.id + "」官方元信息里也没有 client.url");
            fail(job, "官方这个版本没给客户端下载地址");
            return;
        }
        String clientUrl = hit.group(1);
        // 先置官方候选，再竞速：后续失败兜底（fail 的官方重跑）也能正确落到官方源
        job.jarUrlOfficial = clientUrl;
        job.jarUrl = Mirror.rewriteVanilla(clientUrl);
        attemptDownload(job, target);
    }

    /**
     * 0.9.3：直连官方版本元信息（单源、跟随 302，兼容 piston-data 跳转链），不走镜像双源竞速。
     * 用于 {@link #vanillaBackoff} 在镜像竞速失败后的官方兜底重拉。
     *
     * @param url 官方版本元信息地址（即清单给的 {@code job.url}）
     * @return 元信息全文；任何失败（连接 / 超时 / 空内容）返 null
     */
    private String fetchOfficialMeta(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        // 1.6.9：官方元信息直连也按垃圾网重试 META_RETRY 次
        for (int attempt = 0; attempt < META_RETRY; attempt++) {
            RaceFetch.Winner w = null;
            try {
                // secondary=null → RaceFetch 退化为单源，手动跟随 3xx（含 piston-data 302 链）
                w = RaceFetch.race(url, null, RACE_CONNECT_MS, RACE_FIRST_BYTE_MS, raceClient());
                String text = new String(w.stream().readAllBytes(), StandardCharsets.UTF_8);
                if (!text.isBlank()) {
                    return text;
                }
            } catch (IOException | RuntimeException ex) {
                System.err.println("[download] 「" + url + "」第 " + (attempt + 1)
                        + " 次官方元信息直连失败: " + ex);
            } finally {
                if (w != null) {
                    try {
                        w.close();
                    } catch (IOException ignored) {
                        // 关闭失败不影响结果
                    }
                }
            }
            if (attempt + 1 < META_RETRY) {
                sleepQuietly(BadNet.backoffMs(attempt));
            }
        }
        return null;
    }

    private long probeLength(Job job) {
        if (job.jarUrl == null || job.jarUrl.isBlank()) {
            return -1;
        }
        try {
            HttpRequest head = HttpRequest.newBuilder(URI.create(job.jarUrl))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", AGENT)
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<Void> response =
                    client().send(head, HttpResponse.BodyHandlers.discarding());
            String len = response.headers().firstValue("content-length").orElse(null);
            if (len != null) {
                try {
                    return Long.parseLong(len.trim());
                } catch (NumberFormatException ignored) {
                    // 给的串解析不了就当不知道，别让整条任务挂在这儿
                }
            }
            return -1;
        } catch (IOException | InterruptedException | RuntimeException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            System.err.println("[download] 「" + job.id + "」探长度失败，按不确定长度下: " + ex);
            return -1;
        }
    }

    /**
     * 段级下：每段一条 Range 请求、<b>各写各的文件</b>，段数收完才算这段结束。
     *
     * <p><b>1.6 落盘契约：</b>段文件是 {@code <id>.jar.part.0 .. <id>.jar.part.5}（{@link #SEGMENTS}
     * 段固定），「这段写到哪儿」= 段文件的 size，不需要任何偏移表；账本
     * {@code <id>.jar.part.json} 只记 url / 总长 / 段数 / sha1。
     * <ul>
     *   <li>开跑：{@code SegmentStore.open(..., validator=null)} —— 1.4.9 的旧 {@code <id>.jar.part}
     *       一律不认，{@code fresh()} 清干净后从头下（宁可重下，也不拼一份错的 jar）；</li>
     *   <li>每段从 {@code start(i)+have(i)} 发 Range，body 追加进 {@code append(i)}；</li>
     *   <li>收尾：全段齐 → {@code commit()} 合并 / 校验 / 原子改名 / 删段 / 删账本；
     *       失败 / 取消 / 超时 → {@code discard()}，不留 {@code *.part*}。</li>
     * </ul>
     * 段与段之间各写各的文件、各截各的段长（见 {@link #copyInto}），绝不会写重叠字节。
     */
    private void downloadSegmented(Job job, Path target, long total) {
        SegmentStore store;
        try {
            // 段数固定 SEGMENTS（=6）：段数一变，段的边界就变，账本对不上，只能整份重下。
            // 1.6.9：sidecar 的 url 用「官方客户端地址」做稳定身份——竞速胜出源可能这次镜像下次官方，
            // 用胜出 URL 会让断点在换线后作废；实际 Range 请求仍走 job.jarUrl 胜出线路。
            String identity = job.jarUrlOfficial != null && !job.jarUrlOfficial.isBlank()
                    ? job.jarUrlOfficial : job.jarUrl;
            store = SegmentStore.open(identity, target, total, SEGMENTS, job.jarSha1, null);
        } catch (IOException | RuntimeException ex) {
            System.err.println("[download] 「" + job.id + "」段账本建不起来: " + ex);
            fail(job, describe(ex));
            return;
        }
        long already = store.bytesHave();
        job.done.set(already);
        job.total = total;
        if (already > 0L) {
            job.note = "从断点继续（已下 " + already + " / " + total + " 字节）";
            System.out.println("[download] 「" + job.id + "」段级续传：段文件里已有 "
                    + already + " / " + total + " 字节，只补剩余部分");
        }
        emit(snapshotOf(job));
        int segments = store.parts();
        AtomicLong alive = new AtomicLong(segments);
        AtomicBoolean rangeIgnored = new AtomicBoolean();
        // 段间并行（与历史行为一致，只是每段自己从「段文件已有的字节」接着要）。
        // 万一哪个段发现服务端实际不认 Range，收尾时整体退化成单流整下——
        // 那条路径先 markSingle() 把段文件全删，绝不留一份「一半按段写、一半按整文件写」的脏数据。
        for (int i = 0; i < segments; i++) {
            final long start = store.start(i);
            final long from = start + store.have(i);   // 这一段下一个待写字节的绝对偏移
            final long to = store.end(i);
            final int index = i;
            if (to < from) {
                alive.decrementAndGet();   // 段已写完（或这段本来就空）：不发请求
                continue;
            }
            TurboScheduler.execute(TurboScheduler.Lane.JAR, () -> {
                try {
                    fetchRange(job, store, index, from, to);
                } catch (RangeIgnoredException ex) {
                    rangeIgnored.set(true);
                    System.err.println("[download] 「" + job.id + "」服务端不认 Range，退回单流整下");
                } catch (IOException | RuntimeException ex) {
                    System.err.println("[download] 「" + job.id + "」第 "
                            + start + " 段没下下来: " + ex);
                } finally {
                    if (alive.decrementAndGet() == 0) {
                        if (rangeIgnored.get()) {
                            // 整份作废，退化成一条流从头灌（服务端不支持分段就没别的选择）
                            downloadStreaming(job, store);
                            return;
                        }
                        settle(job, store, total);
                    }
                }
            });
        }
        if (alive.get() == 0L) {
            // 所有段本来就齐（理论上走不到：进这里说明 total > 4 MB，6 段都非空）——直接提交
            settle(job, store, total);
        }
    }

    /** 服务端不认 Range：一条连接往下灌（整文件模式），写完看实际字节数。 */
    private void downloadStreaming(Job job, SegmentStore store) {
        try {
            store.markSingle();   // 段文件全删，账本改记 single
            job.done.set(0);
            Path single = store.singlePart();
            Files.createDirectories(single.toAbsolutePath().getParent());
            try (OutputStream out = Files.newOutputStream(single,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                AtomicLong mine = new AtomicLong();
                copyInto(job, out, 0, -1, mine);
            }
            settle(job, store, -1);
        } catch (IOException | RuntimeException ex) {
            store.discard();
            System.err.println("[download] 「" + job.id + "」下载失败: " + ex);
            fail(job, describe(ex));
        }
    }

    /**
     * 1.4.9：把某一段「现在已经写到哪儿」落进断点状态。
     *
     * <p>成功、失败都要调：断流失败时这一段已经落盘的那截也是有效前缀，
     * 记下来下次就不用从段首重下（{@link #loadResumeOffsets} 只认 &lt;= 文件实际大小 的值）。
     */
    private static void publishProgress(Job job, Path part, int index, long next) {
        long[] offsets = job.segmentOffsets;
        if (offsets == null || index < 0 || index >= offsets.length || job.resumeTotal <= 0L) {
            return;
        }
        if (next > offsets[index]) {
            offsets[index] = next;
        }
        saveResumeState(job, part, job.resumeTotal, offsets);
    }

    /**
     * 写好一段（闭区间 {@code [start, end]}），失败自动重试。
     *
     * <p>重试放在这一段里，不用把别的段一起拖下水。每次重试前把这段已经计入的字节退回去，
     * 否则进度条会越跳越远（v0.4 自测就盯着进度不会乱跳）。
     *
     * <p><b>1.6：</b>段文件是追加流（{@link SegmentStore#append(int)}），重试不再从段首重来——
     * 已经落盘的那截就留在段文件里，下一次从「{@code start + have(i)}」接着要 Range
     * （{@code have(i)} 就是段文件的 size，跨进程也成立，不需要偏移状态文件）。
     * 远端是同一条线路的同一份文件，同一区间内容逐字节相同，接着写既省流量又不会重下。
     *
     * @param index 段号
     * @return 这一段写到的绝对位置（下一个待写字节 = 正常时就是 {@code end + 1}）
     */
    private long fetchRange(Job job, SegmentStore store, int index, long start, long end)
            throws IOException {
        long next = start;
        IOException last = null;
        for (int attempt = 0; attempt < RETRY; attempt++) {
            if (job.cancelled.get()) {
                return next;
            }
            AtomicLong mine = new AtomicLong();
            try (OutputStream out = store.append(index)) {
                copyInto(job, out, next, end, mine);
                return next + mine.get();
            } catch (RangeIgnoredException ex) {
                job.done.addAndGet(-mine.get());   // 这段没下成，别把它算进进度
                throw ex;                          // 不是「慢」而是「不支持」，重试也没用
            } catch (IOException | RuntimeException ex) {
                job.done.addAndGet(-mine.get());   // 这段没下完，别把它算进进度
                next += mine.get();                // 落盘了的部分留着，下次从这儿接着要
                last = ex instanceof IOException io ? io : new IOException(describe(ex), ex);
                if (attempt == RETRY - 1) {
                    break;
                }
                System.err.println("[download] 「" + job.id + "」第 " + index
                        + " 段（偏移 " + next + "）第 " + (attempt + 1)
                        + " 次失败，从段文件落盘处续试: " + ex);
                sleepQuietly(BadNet.backoffMs(attempt));
            }
        }
        throw last != null ? last : new IOException("这一轮没能把第 " + index + " 段下完");
    }

    /**
     * 发一条（带 Range 的）GET，把响应体灌进这一段的追加流。
     *
     * <p>1.4.9 两条硬规矩（1.6 原样保留，只是落盘从「随机写一个 .part」换成「追加进本段文件」）：
     * <ol>
     *   <li>带 {@code end} 的段请求要把响应体<b>截断在段长以内</b>（{@link #pumpInto} 的 limit）
     *       ——服务端多吐的字节一个都不许写，否则相邻两段就会各写各的、字节错位；</li>
     *   <li>{@code start > 0} 却收到 {@code HTTP 200}（整文件）→ 说明服务端根本没认 Range，
     *       照写会把整个文件从段偏移处灌进本段文件里。这里抛
     *       {@link RangeIgnoredException}，让上层退化成单流整下。</li>
     * </ol>
     */
    private void copyInto(Job job, OutputStream out, long start, long end, AtomicLong mine)
            throws IOException {
        // 1.6：这条 Range 请求就是一条真实在飞的连接 → 先取一个 jar 车道名额（拿不到就等，
        // 不占用提交线程）。名额只包住「发请求 + 读完 body」，不包住父任务等子任务的等待。
        TurboScheduler.Ticket slot = TurboScheduler.acquire(TurboScheduler.Lane.JAR);
        long before = mine.get();
        long startedNanos = System.nanoTime();
        try {
            copyIntoLocked(job, out, start, end, mine);
        } finally {
            slot.close();
        }
        // 1.6：这一段真读完 → 记一笔吞吐（jar 车道；限速链路上单连接 KB/s 就是靠它算出来的）
        long got = mine.get() - before;
        if (got > 0) {
            ThroughputMeter.note(got, System.nanoTime() - startedNanos, TurboScheduler.Lane.JAR);
        }
    }

    /** {@link #copyInto} 的实现体（名额已由外层持有，这里只管发请求与灌字节）。 */
    private void copyIntoLocked(Job job, OutputStream out, long start, long end,
                                AtomicLong mine) throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(job.jarUrl))
                .timeout(CHUNK_TIMEOUT)
                .header("User-Agent", AGENT)
                .header("Accept", "application/octet-stream")
                .header("Accept-Encoding", "identity");
        if (end >= 0 && end >= start) {
            // 段请求：明确闭区间（end == start 时也要写成 a-a，绝不能落进下面那条开区间）
            request.header("Range", "bytes=" + start + "-" + end);
        } else if (start > 0) {
            request.header("Range", "bytes=" + start + "-");
        }
        HttpResponse<InputStream> response;
        try {
            response = client().send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("下载被中断", ex);
        }
        int code = response.statusCode();
        if (code == 200 && start > 0) {
            // 服务端把 Range 无视了：这条连接给的是从文件头开始的整份内容
            response.body().close();
            throw new RangeIgnoredException("服务端忽略 Range（HTTP 200）");
        }
        if (code >= 200 && code < 300) {
            long limit = end >= 0 ? Math.max(0L, end - start + 1) : -1L;
            pumpInto(job, out, response.body(), mine, limit);
            return;
        }
        if (code == 416) {
            // 1.6.9：断点偏移服务端不认（换了文件或 CDN 分片）→ 整份作废走单流重下，别在原偏移上死磕
            throw new RangeIgnoredException("服务端不认这个断点（HTTP 416）");
        }
        throw new IOException("官方服务器返回 HTTP " + code);
    }

    /** 「服务端不认 Range」专用异常：重试无意义，上层据此退化为单流整下。 */
    private static final class RangeIgnoredException extends IOException {
        private static final long serialVersionUID = 1L;

        RangeIgnoredException(String message) {
            super(message);
        }
    }

    /**
     * 边读边写边记数。{@code end < 0} 由 pumpInto 自己决定读到哪。
     *
     * <p>1.4.9：{@code limit >= 0} 时最多写这么多个字节（= 本段长度），多出来的直接丢弃并收流。
     * 1.6：落盘目标是 {@link SegmentStore#append(int)} 给的追加流（整文件模式是
     * {@code singlePart()} 的流），只追加、不定位——写到哪儿全由段文件的 size 决定。
     */
    private void pumpInto(Job job, OutputStream out, InputStream in, AtomicLong mine,
                          long limit) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long written = 0L;
        try (InputStream source = in) {
            int n;
            while ((n = source.read(buffer)) > 0) {
                if (job.cancelled.get()) {
                    return;
                }
                com.mclauncher.turbo.BandwidthLimit.throttle(n);   // 1.7 下载中心：全局限速
                int toWrite = n;
                if (limit >= 0) {
                    long left = limit - written;
                    if (left <= 0L) {
                        break;              // 段已经满了：剩下的字节不属于这一段
                    }
                    if (n > left) {
                        toWrite = (int) left;
                    }
                }
                out.write(buffer, 0, toWrite);
                written += toWrite;
                mine.addAndGet(toWrite);
                job.done.addAndGet(toWrite);
                if (limit >= 0 && written >= limit) {
                    break;
                }
            }
        }
    }

    /**
     * 段全回来了、或者流式也读完了：总长对得上（或压根不知道）才算数，然后交给
     * {@link SegmentStore#commit} 合并 / 校验 / 原子改名 / 清段 / 清账本。
     *
     * <p>1.4.9：长度校验看「磁盘上真有那么多字节」而不是只看计数器——
     * 计数器只反映本轮。1.6：真相从段文件读（{@code bytesHave()} 是各段 size 之和；
     * 整文件模式下读 {@code singlePart()} 的 size），跨进程也成立。
     */
    private synchronized void settle(Job job, SegmentStore store, long total) {
        if (job.cancelled.get()) {
            store.discard();   // 取消：段与账本全清，不留 *.part*
            return;
        }
        boolean single = "single".equals(store.mode());
        long onDisk = single ? fileSize(store.singlePart()) : store.bytesHave();
        long want = total > 0 ? total : (single ? -1L : store.size());
        if (want > 0 && onDisk != want) {
            // 1.6.9 垃圾网：少收不等于全废——段文件里已落盘的是同一份文件的有效前缀，
            // 保留 sidecar + 段文件并自动重试，下一轮只补剩余 Range（HMCL 的 resume 同口径）。
            if (onDisk < want) {
                String why = "只收到 " + (onDisk < 0 ? job.done.get() : onDisk)
                        + " / " + want + " 字节";
                if (autoRetry(job, why)) {
                    return;
                }
                fail(job, why + "（断点已保留，再点一次下载可续传）");
                return;
            }
            // 超出应有长度（写错位 / 文件被换掉）才是真脏数据，必须整份作废
            store.discard();
            fail(job, "收到的字节比应有长度多（" + onDisk + " / " + want + "）");
            return;
        }
        if (want <= 0 && onDisk <= 0L && job.done.get() <= 0L) {
            store.discard();
            fail(job, "一个字节都没下下来");
            return;
        }
        try {
            // 合并 → 校 sha → 原子改名 → 删段 → 最后删账本，全在 SegmentStore 一次做完。
            // 校验用的是元信息里 downloads.client.sha1（见 Job#jarSha1）：段齐 + 总长对 + 逐字节对；
            // 拿不到 sha1（精简版 json）时 commit 只信长度，不编一个哈希出来。
            if (!store.commit(job.jarSha1, null)) {
                fail(job, "下载内容校验没通过");
                return;
            }
        } catch (IOException | RuntimeException ex) {
            store.discard();
            System.err.println("[download] 「" + job.id + "」合并落盘失败: " + ex);
            fail(job, describe(ex));
            return;
        }
        job.state = State.DONE;
        finish(job, GameScanner.versionsDir().resolve(job.id), null, "");
        // 1.8.1：新装实例落盘完成，按当前隔离策略决定是否打标记（已装好的短路分支不挂）
        InstanceIsolation.applyPolicyForNewInstance(job.id);
    }

    /** 文件大小；不存在 / 读不到给 -1。 */
    private static long fileSize(Path file) {
        if (file == null) {
            return -1L;
        }
        try {
            return Files.isRegularFile(file) ? Files.size(file) : -1L;
        } catch (IOException ex) {
            return -1L;
        }
    }

    /** 落盘：挪走 .part、写 version.json 与 <id>.json，让 GameScanner 扫得到。 */
    private synchronized void finish(Job job, Path dir, Path part, String note) {
        if (job.cancelled.get()) {
            return;
        }
        try {
            Path jar = dir.resolve(job.id + ".jar");
            Files.createDirectories(dir);
            if (part != null && Files.exists(part)) {
                if (Files.exists(jar)) {
                    Files.delete(jar);
                }
                Files.move(part, jar);
            }
            // 0.9.2 r2：versionJson() 现在返回下载时拿到的官方完整 version.json 全文
            // （拿不到才退回精简版），两个文件写同一份，让补依赖前移直接读本地完整版
            String json = versionJson(job);
            Files.writeString(dir.resolve("version.json"), json, StandardCharsets.UTF_8);
            // <id>.json 才是官方 launcher 认的版本定义，version.json 只是它的一份副本
            Files.writeString(dir.resolve(job.id + ".json"), json, StandardCharsets.UTF_8);
            // 0.8.6：把下载时已经拿到的官方完整版元信息写进缓存，
            // 启动阶段 VersionJson.raw() 直接命中，不再只留 146 字节精简版等现场联网补齐
            cacheFullMeta(job);
            job.state = State.DONE;
            job.note = note.isEmpty() ? ("装好了 · " + GameScanner.sizeText(Files.size(jar)))
                    : note;
            // 1.4.9：装好了，断点状态使命结束（.part 已被 move 成 .jar），速率探针也到此为止
            clearResumeState(part);
            stopProbe(job);
            emit(snapshotOf(job));
        } catch (IOException | RuntimeException ex) {
            System.err.println("[download] 「" + job.id + "」落盘失败: " + ex);
            fail(job, describe(ex));
        }
    }

    /**
     * 把下载时拿到的官方完整 version.json 写进 {@code ~/.gbl/cache/versions/<id>.json}
     * （复用 {@link VersionJson#cache} 的落盘逻辑）。
     *
     * <p>只缓存完整版：精简 / 缺 libraries / 缺 assetIndex 的响应不写，免得污染缓存让启动
     * 直接撞上「元信息不完整」。这一步纯兜底增强，失败不影响 jar 已经装好这个事实。
     */
    private void cacheFullMeta(Job job) {
        String text = job.metaJson;
        if (text == null || text.isBlank()) {
            return;   // 例如「已经装好了」那条短路，压根没去拉元信息
        }
        try {
            Object parsed = Json.parse(text);
            if (!(parsed instanceof Map<?, ?> raw)) {
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) raw;
            if (!(map.get("libraries") instanceof List) || !(map.get("assetIndex") instanceof Map)) {
                return;
            }
            VersionJson.cache(job.id, map);
        } catch (RuntimeException ex) {
            System.err.println("[download] 「" + job.id
                    + "」完整元信息缓存失败（启动时会自动补齐）: " + ex);
        }
    }

    /**
     * 「装好的游戏」落盘的 version.json / <id>.json 内容。
     *
     * <p>0.9.2 r2：优先写 {@link Job#metaJson}（下载时已从官方/镜像拿到的<b>完整 version.json 全文</b>），
     * 让安装阶段就把 libraries / assetIndex / downloads 等启动必需字段落到版本目录——
     * ShellView 新增的「补依赖前移」调用 {@code VersionJson.loadResolved(id)} 时，
     * {@code raw()} 判它不是精简版、直接返回本地，不必现场联网三级补齐。
     * 没拿到完整版（如「已经装好了」短路没拉元信息）就退回原来的 5 字段精简版，别抛异常。
     */
    private String versionJson(Job job) {
        if (job.metaJson != null && !job.metaJson.isBlank()) {
            return job.metaJson;
        }
        String type = job.kind == VersionManifest.Kind.SNAPSHOT ? "snapshot"
                : job.kind == VersionManifest.Kind.APRIL ? "april"
                : job.kind == VersionManifest.Kind.LEGACY ? "old_beta" : "release";
        String when = job.released == null ? "" : job.released.toString();
        return "{\n"
                + "  \"id\": \"" + job.id + "\",\n"
                + "  \"type\": \"" + type + "\",\n"
                + "  \"time\": \"" + when + "\",\n"
                + "  \"mainClass\": \"net.minecraft.client.main.Main\",\n"
                + "  \"jar\": \"./" + job.id + ".jar\"\n"
                + "}\n";
    }

    /**
     * 1.6.9：整轮下载失败后的自动续传重试。保留盘上的段文件与账本，退避后重走
     * {@link #attemptDownload}；最多 {@link #MAX_FULL_RETRIES} 次，仍失败才交 {@link #fail}。
     */
    private boolean autoRetry(Job job, String why) {
        if (job.cancelled.get() || job.fullRetries >= MAX_FULL_RETRIES) {
            return false;
        }
        job.fullRetries++;
        job.state = State.DOWNLOADING;
        job.note = "网络不稳，已保留断点，自动重试第 " + job.fullRetries + " 次";
        System.err.println("[download] 「" + job.id + "」" + why + " → 保留断点自动重试（"
                + job.fullRetries + "/" + MAX_FULL_RETRIES + "）");
        emit(snapshotOf(job));
        final int round = job.fullRetries;
        TurboScheduler.execute(TurboScheduler.Lane.JAR, () -> {
            sleepQuietly(BadNet.backoffMs(round));
            if (job.cancelled.get()) {
                return;
            }
            attemptDownload(job, GameScanner.versionsDir().resolve(job.id).resolve(job.id + ".jar"));
        });
        return true;
    }

    private synchronized void fail(Job job, String why) {
        if (job.cancelled.get()) {
            return;
        }
        // 这一轮整体没成（竞速两路全失败 / 落盘校验失败）：换官方地址再触发一次
        // attemptDownload（它会重新双源竞速），只重试一次。注意这不是 r2「先镜像、等超时、
        // 再回落官方」的串行链——竞速本身已同时打了镜像与官方，这里只是失败后的一次整体重跑兜底。
        // 只在「当前地址确实不是官方地址」且没重跑过时触发——官方源下两者相同，不会绕圈；
        // 抠不到 client.url 那种失败（jarUrlOfficial 还没设）也不该触发
        if (!job.triedOfficial && job.jarUrlOfficial != null
                && !job.jarUrlOfficial.equals(job.jarUrl)) {
            job.triedOfficial = true;
            job.jarUrl = job.jarUrlOfficial;
            job.done.set(0);          // 进度归零：这一轮是重新下一遍，别接着镜像那截算
            job.state = State.DOWNLOADING;
            job.note = "镜像没下下来，已换官方地址重试";
            System.err.println("[download] 「" + job.id + "」镜像失败（" + why
                    + "），换官方地址整体重跑一次");
            emit(snapshotOf(job));
            // 1.4.9：换源不删半成品——两个源给的是同一份 jar（同一官方地址、同一总长），
            // 断点状态里的「源」记的正是官方地址，所以这一轮照样能从已完成字节续；
            // 若身份对不上（拿不到官方地址时以实际地址为身份），loadResumeOffsets 会判定作废、
            // 由 downloadSegmented 自己 discardPart 从头下，不存在接错数据的可能。
            // 1.6：段级残片按「段文件 size」续，换源重跑时由 SegmentStore.open(..., validator=null)
            // 的 fresh() 清一遍再下——本版不吃旧残片，宁可重下也不拼错文件。
            TurboScheduler.execute(TurboScheduler.Lane.JAR, () -> attemptDownload(job,
                    GameScanner.versionsDir().resolve(job.id).resolve(job.id + ".jar")));
            return;
        }
        job.state = State.FAILED;
        job.note = why;
        // 1.4.9：任务到终态才停速率探针（run() 的 finally 停得太早，异步分段还在下就把表停了）
        stopProbe(job);
        emit(snapshotOf(job));
    }

    /** 每 {@value #PROBE_MS} 量一次速率，界面上那句「1.4 MB/s」靠它。 */
    private void startProbe(Job job) {
        if (job.id == null || PROBES.containsKey(job.id)) {
            return;
        }
        AtomicBoolean stop = new AtomicBoolean();
        job.probeStop = stop;
        Thread thread = new Thread(() -> {
            long lastDone = job.done.get();
            long lastAt = System.currentTimeMillis();
            long lastBytesAt = lastAt;
            while (!stop.get() && !job.cancelled.get()) {
                long now = System.currentTimeMillis();
                long delta = job.done.get() - lastDone;
                if (delta > 0 && now > lastAt) {
                    // 1.4.9：0.3 权重的指数平滑——瞬时值在界面上就是跳字（8 MB/s ↔ 300 KB/s）
                    long instant = delta * 1000L / (now - lastAt);
                    job.bps = job.bps <= 0L ? instant : (job.bps * 7L + instant * 3L) / 10L;
                    lastBytesAt = now;
                } else if (now - lastBytesAt > 5000L) {
                    job.bps = 0L;   // 5 秒一个字节都没来：别继续显示一个过期的速率
                }
                lastDone = job.done.get();
                lastAt = now;
                try {
                    Thread.sleep(PROBE_MS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "gbl-probe-" + job.id);
        thread.setDaemon(true);
        PROBES.put(job.id, thread);
        thread.start();
    }

    private void stopProbe(Job job) {
        AtomicBoolean stop = job.probeStop;
        if (stop != null) {
            stop.set(true);
        }
        Thread thread = PROBES.remove(job.id);
        if (thread != null) {
            thread.interrupt();
        }
    }

    private static void emit(Item item) {
        Sink sink = DEFAULT.sink;
        if (sink != null) {
            sink.onUpdate(item);
        }
    }

    private static Item snapshotOf(Job job) {
        return new Item(job.id, job.kind, job.released, job.state,
                job.done.get(), job.total, job.bps, job.note);
    }

    private static void deleteQuietly(Path file) {
        try {
            if (file != null && Files.exists(file)) {
                Files.delete(file);
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("[download] 清半成品失败（不影响使用）: " + ex);
        }
    }

    /** 1.4.9：把不可续的半成品连同断点状态一起作废（源变了 / 服务端不认 Range / 从头下）。 */
    private static void discardPart(Path part) {
        deleteQuietly(part);
        clearResumeState(part);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String describe(Exception ex) {
        return ex.getMessage() == null || ex.getMessage().isBlank()
                ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    /**
     * 收尾用的：等正在下的那些真的停了（退出 / 自测关窗口前调一下）。
     *
     * <p>1.6：池是<b>全仓共享</b>的，这里绝不能 {@code shutdownNow()}——那会把资源、库、
     * 整合包一起打死，而它们可能正在被别的界面流程用着。改成「等 jar 车道的在途自然归零」，
     * 最多等 2 秒，超时就打一行日志（线程是 daemon，进程照样退得掉）。
     */
    public void shutdown() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (TurboBudget.inFlight(TurboScheduler.Lane.JAR) > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (TurboBudget.inFlight(TurboScheduler.Lane.JAR) > 0) {
            System.err.println("[download] jar 车道 2 秒内没收干净（统一池不关，进程退出不依赖它）");
        }
    }
}
