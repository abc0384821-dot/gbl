package com.mclauncher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 1.4.6：外置皮肤站（CSL / LittleSkin）按玩家名取皮肤的单一入口。
 *
 * <p>1.4.7 冻结：删「离线账号皮肤来源」时本类一行不动 —— 房间玩家列表按名取皮肤
 * （1.3.1 老功能）靠 {@link #fetchByCslName}；勿随皮肤来源一起删。
 *
 * <p>约定抄 HMCL {@code Skin.Type.LITTLE_SKIN} 与 GBL 原 {@code RoomSkinCache.loadFromCsl}：
 * {@code GET <base>/csl/<玩家名>.json} → 取 {@code textures.default.hash}（没有则
 * {@code textures.slim.hash}）→ {@code GET <base>/textures/<hash>} 拿 PNG。
 * 4 秒超时、纹理 4MB 上限、跟随重定向；断网 / 超时 / JSON 形状不符一律静默返回 null，
 * 不抛异常、不把英文异常类名甩到界面。
 *
 * <p>{@link RoomSkinCache}（房间头像）、{@link SkinStore}（外置站来源）、{@code ShellView}
 * （3D 预览）三处共用这一个入口，避免 CSL 约定在多处漂移。
 * 根地址默认 {@link #CSL_DEFAULT}，系统属性 {@code -Dgbl.room.csl} 可覆盖；
 * 内存缓存 key = {@code base|name.trim().toLowerCase(Locale.ROOT)}。
 */
public final class CslSkinSource {

    /** 默认 CSL 根（与 AuthlibInjector.YGGDRASIL_URL 同生态）。 */
    public static final String CSL_DEFAULT = "https://littleskin.cn";
    /** 连接 / 读取超时（毫秒）。 */
    public static final int TIMEOUT_MS = 4000;
    /** 纹理字节上限：4MB，防畸形响应把内存打爆。 */
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    /** profile JSON 的读取上限，远小于纹理。 */
    private static final int JSON_MAX_BYTES = 128 * 1024;
    /** 来源词，与用户可见文案统一。 */
    private static final String SOURCE_LABEL = "外置皮肤站同名角色";

    /** 一次成功取皮肤的结果：PNG 字节 + 模型 + 来源词。 */
    public record CslResult(byte[] png, String model, String sourceLabel) {
    }

    /** 成功结果缓存（失败不缓存，交给调用方各自的 ATTEMPTED / 兜底逻辑）。 */
    private static final ConcurrentHashMap<String, CslResult> CACHE = new ConcurrentHashMap<>();

    private CslSkinSource() {
        // 纯静态服务，禁止实例化
    }

    /** 规范化玩家名：trim + 小写（Locale.ROOT，避开土耳其语 i 问题）。 */
    private static String normalizeName(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    /** 规范化根地址：去空白与尾部斜杠，保证 URL 拼出来只有一个 /。 */
    private static String normalizeBase(String base) {
        String b = (base == null || base.isBlank()) ? CSL_DEFAULT : base.trim();
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        return b.isEmpty() ? CSL_DEFAULT : b;
    }

    /** 缓存键：base + "|" + 小写玩家名。 */
    private static String cacheKey(String base, String name) {
        return normalizeBase(base) + "|" + normalizeName(name);
    }

    /**
     * QA 钩子（1.4.6）：拼 CSL 名字查询 URL 的纯函数，不发网络。
     * URL 形状必须为 {@code <base>/csl/<URLEncoder(name,UTF-8)>.json}（注意是 /csl/，不是 /skin/）。
     */
    public static String cslUrlForTests146(String name, String base) {
        String who = name == null ? "" : name.trim();
        return normalizeBase(base) + "/csl/"
                + URLEncoder.encode(who, StandardCharsets.UTF_8) + ".json";
    }

    /** 纹理 URL：{@code <base>/textures/<hash>}。 */
    private static String textureUrl(String base, String hash) {
        return normalizeBase(base) + "/textures/" + hash;
    }

    /**
     * 按玩家名取外置站同名角色皮肤。失败（断网 / 超时 / 404 / 畸形 JSON）一律返回 null。
     *
     * @param name 玩家名（与皮肤站上的角色名同名）
     * @param base CSL 根地址，null / 空串回 {@link #CSL_DEFAULT}
     * @return 成功结果或 null；绝不抛异常
     */
    public static CslResult fetchByCslName(String name, String base) {
        String key = cacheKey(base, name);
        CslResult hit = CACHE.get(key);
        if (hit != null) {
            return hit;
        }
        HttpURLConnection jsonConn = null;
        HttpURLConnection texConn = null;
        try {
            jsonConn = open(cslUrlForTests146(name, base));
            if (jsonConn == null) {
                return null;
            }
            byte[] body = readLimit(jsonConn.getInputStream(), JSON_MAX_BYTES);
            Object parsed = Json.parse(new String(body, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?> root)) {
                return null;
            }
            Object texturesObj = root.get("textures");
            if (!(texturesObj instanceof Map<?, ?> textures)) {
                return null;
            }
            String hash = layerHash(textures, "default");
            String model = "classic";
            if (hash == null || hash.isBlank()) {
                hash = layerHash(textures, "slim");
                model = "slim";
            }
            if (hash == null || hash.isBlank()) {
                return null;
            }
            texConn = open(textureUrl(base, hash));
            if (texConn == null) {
                return null;
            }
            byte[] png = readLimit(texConn.getInputStream(), MAX_BYTES);
            if (png == null || png.length == 0) {
                return null;
            }
            CslResult result = new CslResult(png, model, SOURCE_LABEL);
            CACHE.put(key, result);
            return result;
        } catch (Throwable ignored) {
            // 断网 / 超时 / JSON 形状不符：静默兜底，绝不把异常抛到调用线程（可能是 FX 线程）。
            return null;
        } finally {
            if (texConn != null) {
                texConn.disconnect();
            }
            if (jsonConn != null) {
                jsonConn.disconnect();
            }
        }
    }

    /** 从 textures 里取某一层的 hash；形状不对返回 null。 */
    private static String layerHash(Map<?, ?> textures, String layer) {
        Object o = textures.get(layer);
        if (!(o instanceof Map<?, ?> layerMap)) {
            return null;
        }
        Object hash = layerMap.get("hash");
        return hash == null ? null : String.valueOf(hash);
    }

    /** 打开一个 GET 连接；非 200 返回 null。4 秒超时 + 跟随重定向。 */
    private static HttpURLConnection open(String url) throws IOException {
        // URL(String) 只抛 MalformedURLException（IOException 子类），无受检 URISyntaxException。
        HttpURLConnection conn = (HttpURLConnection) new java.net.URL(url).openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestMethod("GET");
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "GBL/1.4.6 CslSkin");
        return conn.getResponseCode() == 200 ? conn : null;
    }

    /** 带上限读取，避免畸形响应把内存打爆。 */
    private static byte[] readLimit(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (bos.size() + n > limit) {
                break;
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /** 清缓存：换账号 / 手动重试时调用，避免旧皮肤卡住。 */
    public static void clearCache() {
        CACHE.clear();
    }

    /**
     * QA 钩子（1.4.6）：注入一张假 PNG 与模型，绕过网络直接命中缓存。
     * fakePng 为 null 时移除该 key 的缓存并返回 null。
     */
    public static CslResult fetchByCslNameForTests146(
            String name, String base, byte[] fakePng, String fakeModel) {
        String key = cacheKey(base, name);
        if (fakePng == null) {
            CACHE.remove(key);
            return null;
        }
        CslResult result = new CslResult(fakePng,
                "slim".equals(fakeModel) ? "slim" : "classic", SOURCE_LABEL);
        CACHE.put(key, result);
        return result;
    }
}
