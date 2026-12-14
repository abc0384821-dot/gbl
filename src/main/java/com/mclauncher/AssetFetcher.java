package com.mclauncher;

import com.mclauncher.turbo.AssetEngine;
import com.mclauncher.turbo.TurboConfig;
import com.mclauncher.turbo.TurboNet;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 补下载一个版本缺的**资源**（assets，v0.4.9）。
 *
 * <p>为什么需要它：客户端 jar 里只有代码，贴图/音效/语言/主界面背景全在
 * {@code assets/objects/}，得按资源索引（{@code assets/indexes/<id>.json}）一个个捞。
 * 启动器以前只在启动前「数一数缺多少」然后提醒一句，可从来不会真去下——
 * 磁盘上只有 {@code 32.json} / {@code 34.json}，1.20.1 要的 {@code 5.json} 压根没有，
 * 于是 3598 个资源一个不在：主界面背景是黑的、菜单中文变成一堆方块、
 * 日志里几百行 {@code Missing sound for event}，玩一会儿还会崩在资源加载上（v0.4.9 用户实测）。
 *
 * <p>资源对象和依赖库不一样：**特别小**（大部分几 KB，最大的也就几百 KB）、
 * 名字是内容的 sha1，所以不切段、不分段，{@link #PARALLEL} 条连接直接并发拉就行。
 *
 * <p>布局照抄官方：{@code assets/indexes/<id>.json} 是索引，
 * {@code assets/objects/<hash 前两位>/<hash>} 是对象本体——游戏自己也是这么找的，
 * 别自己发明一套目录。
 *
 * <p><b>1.5.6 起下载动作搬到了 {@code com.mclauncher.turbo.AssetEngine}：</b>
 * 本类保留「索引 / 缺什么 / essentials 划分 / 失败文案」这些<b>语义</b>，
 * 只有 {@link #fetch} 内部改成分发——默认交给新引擎，总闸关掉时走本类里原样保留的旧实现。
 * 这样调用方（{@code GameLauncher}）一行都不用改，回退也不需要改调用点。
 */
public final class AssetFetcher {

    /**
     * 0.9.2 r4 双源竞速预算（毫秒）：连接 6s / 首字节 8s，慢线当场淘汰。
     *
     * <p>1.6：本类<b>不再持有线程池，也不再自建 client</b>——下载动作整段在
     * {@code com.mclauncher.turbo.AssetEngine}（唯一池 + 车道配额），
     * 索引竞速用全仓单例 {@code TurboNet.client()}。这里只剩「索引 / 缺什么 / essentials /
     * 失败文案」这些语义，调用方一行都不用改。
     */
    private static final int RACE_CONNECT_MS = 6000;
    private static final int RACE_FIRST_BYTE_MS = 8000;

    /** 官方资源 CDN：对象地址是 {@code <前两位>/<hash>}。 */
    private static final String OBJECT_CDN = "https://resources.download.minecraft.net/";

    /** 一个待补的资源对象。 */
    public record Obj(String name, String hash, long size) {

        /**
         * 对象地址：官方 CDN 经 {@link Mirror#rewriteVanilla} 恒改写到 BMCLAPI（0.9.2 r2 起）。
         *
         * <p>0.9.2 r4：实际下载已整段搬到 {@code AssetEngine}，它用 {@link Mirror#vanillaCandidates}
         * 双源竞速，本方法保留供兼容 / 指纹；{@code GBL_MIRROR=off} 时它是恒等函数、返回官方地址。
         */
        public String url() {
            return Mirror.rewriteVanilla(OBJECT_CDN + hash.substring(0, 2) + "/" + hash);
        }

        /** 官方原址：{@code AssetEngine} 用它经 {@link Mirror#vanillaCandidates} 生成双源竞速候选。 */
        public String originUrl() {
            return OBJECT_CDN + hash.substring(0, 2) + "/" + hash;
        }
    }

    /** 补资源的进度/结果。回调发生在下载线程上，接的人自己往 FX 线程送。 */
    public interface Listener {
        default void onStart(int total) {
        }

        default void onSettled(Obj obj, boolean ok) {
        }

        default void onProgress(int done, int total, long doneBytes) {
        }
    }

    private AssetFetcher() {
        // 静态工具类
    }

    public static Path assetsDir() {
        return Platform.minecraftDir().resolve("assets");
    }

    /** 资源索引落盘位置。 */
    public static Path indexPath(String indexId) {
        return assetsDir().resolve("indexes").resolve(indexId + ".json");
    }

    /**
     * 确保资源索引在本地（没有就按 {@code assetIndex.url} 下一份）。
     *
     * <p>0.9.2 r4：改为 {@link Mirror#vanillaCandidates} 双源候选一次竞速——镜像与官方
     * 同时发 GET、取最快 2xx。不再走 r2 的「先镜像、失败再串行回落官方」（那会为每个慢索引
     * 白等一个超时）。{@code GBL_MIRROR=off} 时候选退化为单元素，secondary 传 null，语义不变。
     *
     * @return 索引文件；拿不到给 {@code null}
     */
    public static Path ensureIndex(String indexId, String indexUrl) {
        Path local = indexPath(indexId);
        if (Files.isRegularFile(local) && sizeOf(local) > 2) {
            return local;
        }
        if (indexUrl == null || indexUrl.isBlank()) {
            return null;
        }
        String[] c = Mirror.vanillaCandidates(indexUrl);
        if (downloadIndex(c[0], c.length > 1 ? c[1] : null, local)) {
            return local;
        }
        return null;
    }

    /**
     * 从双源候选竞速拉一份资源索引落盘；{@code w.close()} 放 finally。
     * 两路全失败时 {@code RaceFetch} 的 {@code IOException} 已含两路状态，记日志不静默吞。
     */
    private static boolean downloadIndex(String primary, String secondary, Path local) {
        RaceFetch.Winner w = null;
        try {
            w = RaceFetch.race(primary, secondary,
                    RACE_CONNECT_MS, RACE_FIRST_BYTE_MS, TurboNet.client());
            byte[] body = w.stream().readAllBytes();
            if (body.length < 2) {
                System.err.println("[asset] 资源索引内容异常（空体）");
                return false;
            }
            Files.createDirectories(local.getParent());
            Path part = local.resolveSibling(local.getFileName() + ".part");
            Files.write(part, body);
            Files.move(part, local, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException | RuntimeException ex) {
            System.err.println("[asset] 资源索引双源竞速失败: " + ex);
            return false;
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
     * 这个版本还缺哪些资源对象。
     *
     * @param indexId 资源索引 id（{@code version.json} 的 {@code assetIndex.id}）
     */
    public static List<Obj> missing(String indexId) {
        return missing(indexId, false);
    }

    /**
     * 0.8.6：完整性校验版（HMCL ①）。文件「在」之外还验大小；
     * 上次异常退出（{@code forceFull}）时再逐个验 sha1（对象名本身就是内容的 sha1）。
     *
     * <p>正常启动**不算 sha1**：资源动辄上万个小文件，全量读一遍会把首屏拖慢；
     * 大小校验已经能挡住 0 字节 / 半截 / 错误页，字段缺失就跳过。
     */
    public static List<Obj> missing(String indexId, boolean forceFull) {
        return scan(indexId, forceFull, !forceFull);
    }

    /**
     * 1.6 T5：脏退出后的<b>后台补校</b>口径——信台账，只对「台账里没有 / 变了」的对象重算 sha1。
     *
     * <p>与 {@link #missing(String, boolean)} 的唯一区别就是信不信台账：用户点「手动校验」
     * 时不信（要重新算一遍），自动补校时信。461 MB 里通常只有零星几个对象需要真读盘。
     */
    public static List<Obj> missingTrusting(String indexId) {
        return scan(indexId, true, true);
    }

    private static List<Obj> scan(String indexId, boolean forceFull, boolean trustLedger) {
        List<Obj> out = new ArrayList<>();
        Path index = indexPath(indexId);
        if (!Files.isRegularFile(index)) {
            return out;
        }
        Object parsed;
        try {
            parsed = Json.parse(Files.readString(index, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException ex) {
            System.err.println("[asset] 资源索引读不了: " + ex);
            return out;
        }
        if (!(parsed instanceof Map<?, ?> root) || !(root.get("objects") instanceof Map<?, ?> objects)) {
            return out;
        }
        Path objectsDir = assetsDir().resolve("objects");
        int reported = 0;
        for (Object[] entry : objects.entrySet().stream()
                .map(e -> new Object[]{e.getKey(), e.getValue()}).toList()) {
            if (!(entry[1] instanceof Map<?, ?> item)) {
                continue;
            }
            Object hashRaw = item.get("hash");
            if (!(hashRaw instanceof String hash) || hash.length() < 2) {
                continue;
            }
            Obj obj = new Obj(String.valueOf(entry[0]), hash, sizeOf(item.get("size")));
            Path file = objectsDir.resolve(hash.substring(0, 2)).resolve(hash);
            if (!Files.isRegularFile(file)) {
                out.add(obj);
                continue;
            }
            String problem = verifyExisting(file, obj, forceFull, trustLedger);
            if (problem != null) {
                if (reported++ < 20) {
                    System.err.println("[asset] 「" + obj.name() + "」" + problem + "，重新下");
                }
                out.add(obj);
            }
        }
        return out;
    }

    /**
     * 返回 null 表示这个资源文件能用，否则一句人话说明坏在哪；异常一律容错。
     *
     * <p>0.9.2 r4 V3 快速放行：正常启动只按 size 判（在 + 非 0 + 与期望一致即放行），
     * <b>不逐个重算 SHA-1</b>——资源动辄 5221 个小对象，全量读一遍会把补资源拖死；
     * {@code forceFull}（异常退出 / 手动重校）才补一道 sha1。首次下载仍由
     * {@code AssetEngine} 边下边算 sha1（落盘后整读），完整性校验不丢。
     */
    private static String verifyExisting(Path file, Obj obj, boolean forceFull, boolean trustLedger) {
        try {
            long actual = Files.size(file);
            if (actual == 0) {
                return "是个 0 字节空壳";
            }
            if (obj.size() > 0 && actual != obj.size()) {
                return "大小对不上（" + actual + " / " + obj.size() + "）";
            }
            // 1.6 T5：后台补校判过坏的对象，size 恰好对得上也不放行（否则永远修不掉）
            if (VerifyLedger.quarantineHit(file)) {
                return "上次全量校验判定损坏（" + VerifyLedger.quarantineReason(file) + "）";
            }
            if (forceFull) {
                long stamp = Files.getLastModifiedTime(file).toMillis();
                // 台账命中 = 上次真的算过 sha1 且文件没变；只有「手动校验」才强制重算
                if (trustLedger && VerifyLedger.trusted(file, actual, stamp, obj.hash())) {
                    return null;
                }
                if (!obj.hash().equalsIgnoreCase(sha1Of(file))) {
                    // 1.6 T5：真算过 sha1 才判坏 → 记进隔离单，下次启动不许按 size 快速放行
                    VerifyLedger.quarantine(file, "sha1 对不上");
                    return "sha1 对不上";
                }
                VerifyLedger.record(file, actual, stamp, obj.hash());
            }
            return null;
        } catch (IOException | RuntimeException ex) {
            return "读不到（" + ex + "）";
        }
    }

    /**
     * 排「启动必需」的那批资源，**其余排在后面**。
     *
     * <p>为什么分两拨：中文和主界面背景是用户一睁眼就要看见的（没它们等于白启动），
     * 音效/字体/材质包量大但可以随后补。分两拨是为了让「等不到」的时候也有个能看的界面，
     * 而不是卡在黑屏 loading 上。
     *
     * <p>注意 {@code minecraft:include/unifont}（{@code minecraft/font/} 开头）也在必胜》里：
     * 少了它中文会渲染不出来，日志报 {@code Unable to load font 'minecraft:include/unifont'}。
     */
    public static List<Obj> pickStartupEssentials(List<Obj> all) {
        // ★1.5.9：改成**反向定义**——默认全部是「非有不可」，只有音效一类可以后台补。
        //
        // 1.5.6 的错误在于正向定义（只认 lang / gui-title / font）：那三类对 26.4 的
        // 5404 个对象只覆盖 157 个，剩下 5247 个（含 textures / models / blockstates）全被丢
        // 到后台，结果图集建不完，游戏卡死。正向定义的根本问题是「漏一个就崩」，
        // 而你永远不知道 Minecraft 下一个版本会不会多出一种必需目录。
        //
        // 反向定义的好处：新目录自动归入「必需」，宁可多等几秒，不会因为漏算而把游戏弄坏。
        //
        // 为什么只把音效放后台：26.4 实测 462.9 MB 里 sounds/ 占 366.4 MB / 79.1%，
        // 而缺音效的后果只是「没声音」（SoundEngine 会跳过找不到的音效），
        // 不会拖住渲染管线。这一条是可以安全并行的判断。
        List<Obj> must = new ArrayList<>();
        List<Obj> rest = new ArrayList<>();
        for (Obj obj : all) {
            String name = obj.name();
            boolean deferrable = name.startsWith("minecraft/sounds/");
            (deferrable ? rest : must).add(obj);
        }
        List<Obj> out = new ArrayList<>(must.size() + rest.size());
        out.addAll(must);
        out.addAll(rest);
        return out;
    }

    /** 这一批里有多少是「非有不可」的（用来决定等不等剩下的）。 */
    public static int essentialCount(List<Obj> objs) {
        // ★1.5.9：这里必须与 {@link #pickStartupEssentials} 同一套口径。
        //
        // 单测直接抓出过一次不一致：pickStartupEssentials 已改成反向定义
        // （只把 sounds/ 放后台），而这里还是旧的正向三类判定，
        // 结果「必需数」算出 2 而实际前 6 个都是必需——两者错位会让
        // 资源车道把引擎/模型当成「可后台」丢掉，重现 1.5.6 那次卡死。
        //
        // 现在两边共用同一条判据：不是 minecraft/sounds/ 就是必需。
        int n = 0;
        for (Obj obj : objs) {
            if (!obj.name().startsWith("minecraft/sounds/")) {
                n++;
            }
        }
        return n;
    }

    /**
     * 并发补下载，返回**没下下来的**那几个（空列表 = 齐了）。
     *
     * <p>1.6：<b>只有一条路</b>——{@link AssetEngine}（官方优先 + 镜像兜底、一个对象只发一个 GET、
     * AIMD 并发、全仓唯一的池）。1.5.x 那个「总闸关掉就回退到逐对象双源竞速」的分支连同它的
     * 线程池一起删掉了：它每个对象要发两个 GET（请求数翻倍、keep-alive 全废），
     * 在 1.5.6 之后的实测里从来没有比新引擎快过，留着只会让「回退」这条路自己先坏掉。
     * 现场要救火仍然有 {@code GBL_TURBO=off}——但它现在只关掉流水线编排，不动资源下载路径。
     *
     * @param objs     待补对象
     * @param listener 进度回调，可空
     */
    public static List<Obj> fetch(List<Obj> objs, Listener listener) {
        if (objs == null || objs.isEmpty()) {
            return List.of();
        }
        return AssetEngine.fetch(objs, listener);
    }

    /**
     * 同 {@link #fetch}，但<b>不推数值进度</b>（{@link LaunchProgress} 一帧都不发）。
     *
     * <p>给「essentials 已放行、其余后台补」用：游戏已经在启动了，后台再往进度条推资源帧，
     * 用户看到的是启动进度倒退回去——那比不显示更让人心里没底。
     */
    public static List<Obj> fetchQuiet(List<Obj> objs, Listener listener) {
        if (objs == null || objs.isEmpty()) {
            return List.of();
        }
        return AssetEngine.fetch(objs, listener, false);
    }

    /** 进度文案（给界面直接显示）。 */
    public static String progressText(int done, int total, long bytes) {
        return "正在补资源…（" + done + "/" + total + "，" + humanSize(bytes) + "）";
    }

    /** 缺资源的人话。 */
    public static String failedText(List<Obj> failed) {
        if (failed == null || failed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int shown = Math.min(3, failed.size());
        for (int i = 0; i < shown; i++) {
            sb.append(i > 0 ? "、" : "").append(failed.get(i).name());
        }
        if (failed.size() > shown) {
            sb.append(" 等 ").append(failed.size()).append(" 个");
        }
        return sb.toString();
    }

    static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
    }

    /** SHA-1（JDK 必带，够不着返回 null = 不校验）。 */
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
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static String sha1Of(Path file) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (java.security.NoSuchAlgorithmException ex) {
            return "";
        }
        VerifyLedger.noteSha1();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                digest.update(buffer, 0, n);
            }
        } catch (IOException ex) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static long sizeOf(Object raw) {
        return raw instanceof Number number ? number.longValue() : 0L;
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException ex) {
            return 0L;
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
