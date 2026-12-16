package com.mclauncher;

import com.mclauncher.turbo.TurboConfig;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 1.7 下载中心：网络诊断与镜像测速。
 *
 * <p>不是「测速网站」那种只看带宽的工具：它按 GBL 当前的实际线路（{@link ProxyRoute#forUrl}，
 * 含下载中心里手动配置的代理 / 直连）去连官方清单、BMCLAPI、Modrinth、CurseForge、GitHub、Gitee、
 * 官网，量「连得上吗 / 首字节多久 / 实际拿到多少 KB/s / HTTP 状态码」，用来区分：
 * <ul>
 *   <li>连不上 / 超时：可能被当前网络（如校园网）拦截，或本机代理没开 / 配错；</li>
 *   <li>能连上但极慢：线路拥堵，适合换镜像或代理；</li>
 *   <li>能连上且快：这条线路正常。</li>
 * </ul>
 * 只做只读 GET（最多读前 256KB 就断开），不登录、不改任何设置、不写盘。
 */
public final class NetDiagnostics {

    /** 一条探测结果。code=0 表示连接阶段就失败；latencyMs=-1 表示没量到。 */
    public record Row(String name, String url, boolean ok, int code, long latencyMs,
                      long bytes, long speedBps, String note) {

        /** 人话：连接状态 + 延迟 + 速度。 */
        public String summary() {
            if (code <= 0) {
                return note == null || note.isBlank() ? "连不上" : note;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP ").append(code);
            if (latencyMs >= 0) {
                sb.append(" · 延迟 ").append(latencyMs).append(" ms");
            }
            if (speedBps > 0) {
                sb.append(" · ").append(speedText(speedBps));
            }
            if (note != null && !note.isBlank()) {
                sb.append(" · ").append(note);
            }
            return sb.toString();
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 6_000;
    private static final int READ_TIMEOUT_MS = 8_000;
    private static final int MAX_BYTES = 256 * 1024;
    private static final long PROBE_BUDGET_MS = 6_000;

    private static final String[] NAMES = {
            "Mojang 官方版本清单",
            "BMCLAPI 镜像",
            "Modrinth API",
            "CurseForge API",
            "GitHub",
            "Gitee",
            "GBL 官网",
    };

    private static final String[] URLS = {
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json",
            "https://bmclapi2.bangbang93.com/mc/game/version_manifest_v2.json",
            "https://api.modrinth.com/v2/project/sodium",
            "https://api.curseforge.com/v1/mods/1",
            "https://github.com/",
            "https://gitee.com/",
            "https://gbl-website.pages.dev/version.json",
    };

    private static final String OFFICIAL_MANIFEST = URLS[0];
    private static final String BMCLAPI_MANIFEST = URLS[1];

    private NetDiagnostics() {
    }

    /** 是否能用 {@code HTTP 200} 这类正常状态说明线路通（3xx 也算通，4xx/5xx 说明能连上但被拒）。 */
    private static boolean reachable(int code) {
        return code >= 200 && code < 400;
    }

    /**
     * 跑全部 7 个探测点（并发，最坏约 6~8 秒返回）。不会抛异常；单点失败变成一条「连不上」结果。
     */
    public static List<Row> runAll() {
        return runConcurrent(NAMES, URLS, MAX_BYTES);
    }

    /**
     * 镜像测速：官方清单 vs BMCLAPI，读前 512KB 量实际吞吐，供下载中心「一键选最快源」。
     * 返回顺序固定 [官方, BMCLAPI]。
     */
    public static List<Row> benchMirrors() {
        return runConcurrent(new String[]{"官方源（Mojang）", "BMCLAPI 镜像"},
                new String[]{OFFICIAL_MANIFEST, BMCLAPI_MANIFEST}, 512 * 1024);
    }

    private static List<Row> runConcurrent(String[] names, String[] urls, int maxBytes) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, urls.length), r -> {
            Thread t = new Thread(r, "gbl-netdiag");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<Row>> futures = new ArrayList<>();
            for (int i = 0; i < urls.length; i++) {
                final String name = names[i];
                final String url = urls[i];
                futures.add(pool.submit(() -> probe(name, url, maxBytes)));
            }
            List<Row> out = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                try {
                    out.add(futures.get(i).get(15, TimeUnit.SECONDS));
                } catch (Exception ex) {
                    out.add(new Row(names[i], urls[i], false, 0, -1, 0, 0, "探测超时"));
                }
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 单个点：GET 读一小段，量首字节延迟与吞吐。 */
    public static Row probe(String name, String url, int maxBytes) {
        long start = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            Proxy proxy = ProxyRoute.forUrl(url);
            conn = (HttpURLConnection) new URL(url).openConnection(
                    proxy == null ? Proxy.NO_PROXY : proxy);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", GameDownloader.AGENT);
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Range", "bytes=0-" + Math.max(0, maxBytes - 1));
            long t0 = System.currentTimeMillis();
            int code = conn.getResponseCode();
            long firstByte = System.currentTimeMillis() - t0;
            String note = "";
            if (code >= 400) {
                note = code == 403 || code == 401 ? "能连上，接口要求密钥或拒绝匿名访问" : "能连上，但服务端返回错误";
            }
            long read = 0;
            if (code >= 200 && code < 400) {
                long deadline = System.currentTimeMillis() + PROBE_BUDGET_MS;
                try (InputStream in = conn.getInputStream()) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while (read < maxBytes && System.currentTimeMillis() < deadline
                            && (n = in.read(buf)) > 0) {
                        read += n;
                    }
                }
            }
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            long speed = read > 0 && code >= 200 && code < 400 ? read * 1000L / Math.max(1L, elapsed) : 0L;
            return new Row(name, url, reachable(code), code, firstByte, read, speed, note);
        } catch (IOException | RuntimeException ex) {
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            String lower = msg.toLowerCase(java.util.Locale.ROOT);
            String note;
            if (lower.contains("timed out") || lower.contains("timeout") || msg.contains("超时")) {
                note = "连接超时（可能被当前网络拦截或线路不通）";
            } else if (lower.contains("refused") || msg.contains("拒绝")) {
                note = "连接被拒绝（代理没开或端口不对？）";
            } else if (lower.contains("unknownhost") || lower.contains("名称")) {
                note = "域名解析失败（DNS 被拦或没网）";
            } else {
                note = "连不上：" + msg;
            }
            return new Row(name, url, false, 0, -1, 0, 0, note);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 当前线路的说明（复用 ProxyRoute.describe，界面上给一句总览）。 */
    public static String routeSummary() {
        return ProxyRoute.describe() + " · 超时 " + (TurboConfig.CONNECT_TIMEOUT_MS / 1000) + "s / "
                + (TurboConfig.READ_TIMEOUT_MS / 1000) + "s";
    }

    /** 速度文本（与界面其余处 KB/MB 口径一致）。 */
    public static String speedText(long bytesPerSec) {
        if (bytesPerSec <= 0) {
            return "—";
        }
        if (bytesPerSec >= 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.2f MB/s", bytesPerSec / 1048576.0);
        }
        return String.format(java.util.Locale.ROOT, "%.0f KB/s", bytesPerSec / 1024.0);
    }
}
