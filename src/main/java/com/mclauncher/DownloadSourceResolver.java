package com.mclauncher;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 1.8.1「自动选择下载源」的解析层：探官方 / BMCLAPI 谁更快，把结论缓存住。
 *
 * <p>{@link #effective()} 给 {@link SettingsStore} 的构造期用——{@link Mirror#currentSource()}
 * 写死读 {@code SettingsStore.load().downloadSource()} 且不允许改，所以「AUTO 解析成哪一路」
 * 必须发生在设置实例里（见 docs/ARCH-1.8.1-A.md §B2）。因此这里有一条硬约束：
 * <ul>
 *   <li>{@link #effective()} <b>永不阻塞、永不在调用线程发网络</b>：缓存新鲜就返回缓存，
 *       过期就返回旧值并踢一次后台探测（单飞 + daemon 线程）。</li>
 *   <li>探针用裸 {@link HttpClient}，不走 {@link ProxyRoute} / {@link RaceFetch}（那两个是红线，
 *       逐字不可改），也不回写 {@link SettingsStore#publish}（会自激）。</li>
 * </ul>
 *
 * <p>探针开销：两路各发一次 {@code Range: bytes=0-1023} 的 GET，读到首字节即关流。
 */
public final class DownloadSourceResolver {

    /** 成功判定的缓存时长：10 分钟内结论有效。 */
    private static final long TTL_OK_MS = 10 * 60 * 1000L;

    /** 两路都失败时的重试间隔：别把用户长时间锁在兜底值上。 */
    private static final long TTL_FAIL_MS = 60 * 1000L;

    /** 探针 URL：同一条路径只换 host，两路才可比。 */
    private static final String PROBE_OFFICIAL =
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String PROBE_BMCLAPI =
            "https://bmclapi2.bangbang93.com/mc/game/version_manifest_v2.json";

    /** 当前判定：恒为 OFFICIAL 或 BMCLAPI（AUTO 不会出现在这里）。 */
    private static volatile SettingsStore.DownloadSource decided = SettingsStore.DownloadSource.OFFICIAL;
    /** 上一次判定时刻（毫秒）；0 = 还没探过 → 第一次 {@link #effective()} 就踢一次探测。 */
    private static volatile long decidedAt = 0L;
    /** 上一次探测是否两路都失败（决定用哪条 TTL）。 */
    private static volatile boolean lastProbeFailed = true;
    /** 单飞闸：同时在飞的探测只允许一条。 */
    private static final AtomicBoolean PROBING = new AtomicBoolean();
    /** 最近一次探测的可读描述（诊断文本用）。 */
    private static volatile String lastNote = "(尚未探测)";

    private DownloadSourceResolver() {
    }

    /**
     * 生效源。**绝不阻塞、绝不在调用线程发网络**：缓存新鲜就返回缓存，
     * 过期就返回旧值并踢一次后台探测。
     */
    public static SettingsStore.DownloadSource effective() {
        long now = System.currentTimeMillis();
        long ttl = lastProbeFailed ? TTL_FAIL_MS : TTL_OK_MS;
        if (now - decidedAt >= ttl) {
            probeAsync();
        }
        return decided;
    }

    /** 用户刚切到 AUTO / 网络变了：把缓存作废并立刻重测。 */
    public static void invalidate() {
        decidedAt = 0L;
        probeAsync();
    }

    /** 后台探测（幂等 + 单飞；daemon 线程，不拦 JVM 退出）。 */
    public static void probeAsync() {
        if (!PROBING.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                probeNow();
            } catch (RuntimeException ex) {
                System.err.println("[source] 探测异常: " + ex);
            } finally {
                PROBING.set(false);
            }
        }, "gbl-source-probe");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 真探测（同步）：量两路的首字节延迟，取更快的；都探不通 → 官方（与 1.8 默认一致）。
     *
     * <p>只允许后台线程 / QA 调——在 FX 线程调会卡界面。
     */
    static void probeNow() {
        long official = probeOne(PROBE_OFFICIAL);
        long bmcl = probeOne(PROBE_BMCLAPI);
        if (official < 0 && bmcl < 0) {
            lastProbeFailed = true;
            decided = SettingsStore.DownloadSource.OFFICIAL;
            lastNote = "官方 / BMCLAPI 都没探通，先用官方";
        } else if (bmcl >= 0 && (official < 0 || bmcl < official)) {
            lastProbeFailed = false;
            decided = SettingsStore.DownloadSource.BMCLAPI;
            lastNote = "官方 " + msText(official) + " / BMCLAPI " + msText(bmcl) + " → BMCLAPI 镜像";
        } else {
            lastProbeFailed = false;
            decided = SettingsStore.DownloadSource.OFFICIAL;
            lastNote = "官方 " + msText(official) + " / BMCLAPI " + msText(bmcl) + " → 官方";
        }
        decidedAt = System.currentTimeMillis();
        System.out.println("[source] " + lastNote);
    }

    /**
     * 单路探测：GET 该 URL 并量到「首字节能读出来」为止；非 2xx / 超时 / 异常 → -1。
     *
     * <p>带 {@code Range: bytes=0-1023}：版本清单有 700 KB，只取 1 KB 免得把探针本身变成下载。
     */
    private static long probeOne(String url) {
        try {
            HttpClient c = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
            long t0 = System.nanoTime();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("User-Agent", GameDownloader.AGENT)
                    .header("Range", "bytes=0-1023")
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = c.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = resp.body()) {
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    return -1L;
                }
                in.read();   // 等到首字节就够，不等整份响应
                return (System.nanoTime() - t0) / 1_000_000L;
            }
        } catch (IOException | RuntimeException ex) {
            return -1L;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return -1L;
        }
    }

    /** 毫秒文本；探不通（-1）画成「—」。 */
    private static String msText(long ms) {
        return ms < 0 ? "—" : ms + "ms";
    }

    /** 诊断文本（设置页 / 诊断包用一行字）：最近一次结论 + 当前生效值。 */
    public static String describe() {
        return lastNote + "（当前：" + decided.label() + "）";
    }

    /** QA 钩子：直接注入判定结果，验证 UI / 持久化时不必依赖真实网络。 */
    public static void setDecidedForTests(SettingsStore.DownloadSource src) {
        decided = src == SettingsStore.DownloadSource.BMCLAPI
                ? SettingsStore.DownloadSource.BMCLAPI : SettingsStore.DownloadSource.OFFICIAL;
        lastProbeFailed = false;
        decidedAt = System.currentTimeMillis();
        lastNote = "QA 注入：" + decided.label();
    }
}
