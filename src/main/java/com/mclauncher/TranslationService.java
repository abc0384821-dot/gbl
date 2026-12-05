package com.mclauncher;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 1.4.3 简介翻译服务：零密钥、零第三方依赖，纯 JDK {@code java.net.http}。
 *
 * <p>1.4.3 相对 1.4.2 的核心变化：
 * <ol>
 *   <li>主端点反转为 MyMemory 直连 {@code autodetect|zh-CN}（实测 1.3~1.5s）；Google 降为末位备用，
 *       独立 2s 超时 + 进程级熔断（连续失败 2 次冷却 10 分钟）+ 同一次翻译最多打 1 次。</li>
 *   <li>三层预算：连接 3s / 单请求 3s / 单块 4.5s / 整次 10s；重试 1 次但剩余不足 800ms 不重试。</li>
 *   <li>块间并行（并发 4）：单块直接在当前后台线程跑，多块用 {@code invokeAll} 且返回顺序即提交顺序。</li>
 *   <li>显式 {@code NO_PROXY}：不读系统代理、不读 GBL 代理设置；用户开不开代理都走直连。</li>
 *   <li>额度四闸 + 强校验：英文警告绝不进正文；段落 {@code \n\n} 数不符即失败。</li>
 * </ol>
 *
 * <p>本类只产出 {@link Result}，绝不碰 JavaFX；超时、重试、失败一律返回明确状态，
 * 不向 UI 抛异常。文本落字、toast 都在调用方（{@code ShellView}）的 FX 线程完成。
 */
public final class TranslationService {

    /** 主端点：MyMemory 免密钥，直连可用（实测 1.3~1.5s），支持源语言自动识别。 */
    static final String MYMEMORY = "https://api.mymemory.translated.net/get?q=";
    /** MyMemory 的 langpair 尾串：源语言自动识别，目标固定简体中文。写死 en 即 FAIL。 */
    static final String LANGPAIR = "&langpair=autodetect%7Czh-CN";
    /** 备端点：Google 非官方网页端点。仅当 MyMemory 明确失败后、熔断放行时才试，单次 ≤2s。 */
    static final String GOOGLE =
            "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=zh-CN&dt=t&q=";

    /** 单块字符上限：MyMemory 匿名 500 字符限额内，GET URL 也安全。 */
    static final int CHUNK_CHARS = 450;
    /** 块数硬上限：超过即合并相邻最短块，绝不无限发请求。 */
    static final int MAX_CHUNKS = 12;
    /** 每块失败自动重试次数（最多 2 次尝试），但必须剩余预算 > 800ms 才允许重试。 */
    static final int RETRY = 1;
    /** 单请求超时（主端点）。 */
    static final Duration TIMEOUT = Duration.ofSeconds(3);
    /** 连接超时。 */
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    /** Google 备端点的独立超时，不与主请求共用。 */
    static final Duration GOOGLE_TIMEOUT = Duration.ofSeconds(2);
    /** 单块 deadline：从该块开始算，到点即判失败。 */
    static final int CHUNK_BUDGET_MS = 4500;
    /** 整次翻译硬预算：多块并行总上限。 */
    static final int TOTAL_BUDGET_MS = 10000;
    /** 重试所需的最小剩余预算，低于此值直接判失败。 */
    static final int RETRY_MIN_REMAIN_MS = 800;
    /** 块间并发上限。MyMemory 匿名接口有速率限制，超过 4 有 429 风险。 */
    static final int PARALLEL = 4;
    /** 汉字占比 ≥ 此值且拉丁占比 < {@link #LATIN_SHOW_RATIO} 视为中文简介。 */
    static final double ZH_HIDE_RATIO = 0.30;
    /** 拉丁字母（含扩展区）占比 ≥ 此值一律显示翻译入口。 */
    static final double LATIN_SHOW_RATIO = 0.20;
    /**
     * P1-4 预留开关：直连失败后借用系统代理再试一次。本期明确不实现，
     * 恒为 false 且代码中没有真实回退分支。
     */
    static final boolean PROXY_FALLBACK_ENABLED = false;

    /** Google 连续失败多少次进入冷却。 */
    private static final int GOOGLE_FAIL_LIMIT = 2;
    /** Google 冷却时长：10 分钟。 */
    private static final long GOOGLE_COOLDOWN_MS = 10L * 60L * 1000L;

    /** QA 桩口：注入后替代真实主端点传输；正常运行时为 null。仅测试进程内可见。 */
    static volatile Transport transport = null;
    /** QA 桩口：注入后替代真实 Google 传输；正常运行时为 null。 */
    static volatile Transport googleTransport = null;
    /** QA 整段译文桩：注入后直接返回定值译文（跳过分块与网络）；正常运行时为 null。 */
    public static volatile Function<String, String> translateStub = null;

    /** 直连客户端：显式关掉一切代理选择，不读系统设置 / 环境变量 / GBL 配置。 */
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    /** Google 备用客户端：同样直连，独立实例，不与主请求共用状态。 */
    private static final HttpClient GOOGLE_CLIENT = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    /** 块间并行池：daemon 线程，进程退出即死，不 shutdown。 */
    private static final ExecutorService POOL = Executors.newFixedThreadPool(PARALLEL, r -> {
        Thread t = new Thread(r, "gbl-translate-worker");
        t.setDaemon(true);
        return t;
    });

    /** Google 连续失败计数；达到阈值后进入 10 分钟冷却。 */
    private static final AtomicInteger GOOGLE_FAILS = new AtomicInteger();
    /** Google 冷却截止毫秒时间戳；0 表示未冷却。 */
    private static volatile long GOOGLE_COOLDOWN_UNTIL = 0L;

    /** 最近一次实际发出的请求（脱敏，只有 host + langpair，不含简介正文）。 */
    private static volatile String LAST_REQUEST_URL = "";
    /** 最近一次翻译结束时的原因码名。 */
    private static volatile String LAST_REASON = "OK";
    /** 最近一次翻译的诊断快照。 */
    private static volatile String LAST_DIAGNOSTICS = "chunks=0;parallel=4;elapsedMs=0;googleTried=false";

    /** 汉字（含扩展 A 区与兼容表意文字）。 */
    private static final Pattern HAN = Pattern.compile("[\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufaff]");
    /** 日文平假名 + 片假名。 */
    private static final Pattern HIRA_KATA = Pattern.compile("[\\u3040-\\u30ff]");
    /** 韩文音节 + 兼容字母。 */
    private static final Pattern HANGUL = Pattern.compile("[\\uac00-\\ud7af\\u1100-\\u11ff]");
    /** 拉丁字母 + 拉丁扩展 A/B（é / ñ / ü / ß 等，法德葡西必用）。 */
    private static final Pattern LATIN = Pattern.compile("[A-Za-z\\u00c0-\\u024f]");
    /** 句末切分点：英文句末标点 + 空白。 */
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?;])\\s+");
    /** 段落切分点：空行。 */
    private static final Pattern PARA_BREAK = Pattern.compile("\\n\\s*\\n");

    /** 专有名词（不翻译，翻前占位、翻后还原）。Java 只在独立词占位，避免拆坏 JavaScript。 */
    private static final String[] PROPER_NOUNS = {
            "NeoForge", "CurseForge", "Minecraft", "Modrinth", "OptiFine",
            "Fabric", "Forge", "Quilt", "Sodium", "Iris", "Java"
    };
    /** 占位符私用区基址。 */
    private static final char PH_BASE = '\uE000';

    /** 术语表：固定译法，只做可判定的安全替换（英文词边界）。 */
    private static final Object[][] GLOSSARY = {
            {"mods", "模组"}, {"mod", "模组"},
            {"modpacks", "整合包"}, {"modpack", "整合包"},
            {"resource packs", "资源包"}, {"resource pack", "资源包"},
            {"resourcepacks", "资源包"}, {"resourcepack", "资源包"},
            {"shaderpacks", "光影包"}, {"shaderpack", "光影包"},
            {"shaders", "光影"}, {"shader", "光影"},
            {"worlds", "世界"}, {"world", "世界"},
            {"saves", "存档"}, {"save", "存档"},
            {"datapacks", "数据包"}, {"datapack", "数据包"},
            {"loaders", "加载器"}, {"loader", "加载器"},
            {"dependencies", "前置"}, {"dependency", "前置"},
    };

    /** 误译回修表：机翻产物 → 正确说法。长词在前，避免被短词先吃掉。 */
    private static final Object[][] MISTRANSLATION = {
            {"国防部", "模组"}, {"改装", "模组"}, {"模组模式", "模组"},
            {"着色器", "光影"}, {"模组包", "整合包"}, {"模组整合包", "整合包"},
            {"依赖项", "前置"}, {"依赖关系", "前置"},
            {"装载机", "加载器"}, {"装载器", "加载器"},
            {"我的世界", "Minecraft"}, {"矿艺", "Minecraft"},
            {"织物", "Fabric"}, {"锻造", "Forge"},
            {"整合包们", "整合包"}, {"资源包们", "资源包"}, {"光影包们", "光影包"},
            {"模组们", "模组"}, {"光影们", "光影"}, {"世界们", "世界"}, {"存档们", "存档"},
            {"该整合包", "这个整合包"}, {"该内容", "这个内容"}, {"该版本", "这个版本"},
            {"该项目", "这个项目"}, {"该模组", "这个模组"}, {"其功能", "它的功能"},
    };

    /** 翻译失败原因分档。 */
    public enum Reason {
        /** 成功。 */
        OK,
        /** 服务没响应 / 网络不通。 */
        OFFLINE,
        /** 服务返回的格式不对。 */
        FORMAT,
        /** 免费额度用完或服务侧配额告警。 */
        QUOTA,
        /** 源语言与目标语言相同（MyMemory 403 同一语言对），原文已是中文、无需翻译。 */
        SAME_LANGUAGE,
        /** 译文被判定无效（回显 / 乱码 / 段落被压扁）。 */
        INVALID,
        /** 原文或译文为空。 */
        EMPTY
    }

    /** 简介主体语言。判定顺序为「先到先得」，不能互换。 */
    public enum DescLang {
        /** 纯中文（汉字占主导、无假名韩文、拉丁不足 20%）。 */
        ZH,
        /** 含平假名或片假名。 */
        JA,
        /** 含韩文音节或兼容字母。 */
        KO,
        /** 拉丁字母（含扩展区）占比 ≥ 20%。 */
        LATIN,
        /** 其它（俄文 / 泰文 / 阿拉伯文等）。 */
        OTHER
    }

    private TranslationService() {
        // 静态工具类
    }

    /**
     * 翻译结果。{@code ok=true} 时 {@code text} 为译文、{@code reason} 为空、{@code code=OK}；
     * 失败时 {@code text} 为空、{@code reason} 为中文原因。绝不用异常向 UI 传递失败。
     */
    public record Result(boolean ok, String text, String reason, Reason code) {
        /** 成功结果。 */
        public static Result success(String text) {
            return new Result(true, text == null ? "" : text, "", Reason.OK);
        }

        /** 带原因码的失败结果。 */
        public static Result fail(Reason code, String reason) {
            Reason c = code == null ? Reason.OFFLINE : code;
            return new Result(false, "", reason == null ? "翻译失败" : reason, c);
        }

        /** 兼容 1.4.2 三参调用：默认原因码 OFFLINE。 */
        public static Result fail(String reason) {
            return fail(Reason.OFFLINE, reason);
        }
    }

    /** 最小网络传输接口，供 QA 注入桩；timeout 由调用方按端点传入。 */
    public interface Transport {
        /** GET 指定 URL 返回响应体；失败抛 {@link IOException}。 */
        String get(String url, Duration timeout) throws IOException;
    }

    /** 单次网络请求：带随版本走的 UA、受限超时、非 2xx 视为失败；不打原文与译文。 */
    private static String fetch(HttpClient client, String url, Duration timeout) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("User-Agent", "GBL-Launcher/" + LauncherApp.VERSION)
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("翻译请求被中断");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("翻译服务返回 HTTP " + response.statusCode());
        }
        String body = response.body();
        if (body == null || body.isBlank()) {
            throw new IOException("翻译服务返回空响应");
        }
        return body;
    }

    /** 默认主端点传输：JDK HttpClient + 3s 单请求超时。 */
    private static final Transport HTTP = (url, timeout) -> fetch(CLIENT, url, timeout);
    /** 默认备用端点传输：独立 HttpClient + 2s 单请求超时。 */
    private static final Transport HTTP_GOOGLE = (url, timeout) -> fetch(GOOGLE_CLIENT, url, timeout);

    /** 当前生效的主端点传输：QA 桩优先，否则真实直连 HTTP。 */
    private static Transport activeTransport() {
        return transport != null ? transport : HTTP;
    }

    /** 当前生效的备用端点传输：QA 桩优先，否则真实直连 HTTP。 */
    private static Transport activeGoogleTransport() {
        return googleTransport != null ? googleTransport : HTTP_GOOGLE;
    }

    /** 一次翻译的运行上下文：Google 单次开关、请求轨迹、原因码与诊断数据。 */
    private static final class RunContext {
        final AtomicBoolean googleTried = new AtomicBoolean(false);
        final List<String> requests = Collections.synchronizedList(new ArrayList<>());
        volatile String reason = "OK";
        volatile String endpoint = "none";
        volatile int chunks = 0;
        volatile boolean googleAttempted = false;
    }

    /**
     * 翻译一段简介。全链路在调用线程同步执行（调用方放在后台线程）；
     * 任何失败都返回 {@link Result#fail(String)}，不抛异常。
     */
    public static Result translate(String src) {
        if (src == null || src.isBlank()) {
            LAST_REASON = "EMPTY";
            return Result.fail(Reason.EMPTY, "简介是空的");
        }
        Function<String, String> stub = translateStub;
        if (stub != null) {
            try {
                String zh = stub.apply(src);
                if (zh == null || zh.isBlank()) {
                    LAST_REASON = "EMPTY";
                    return Result.fail(Reason.EMPTY, "译文是空的");
                }
                String out = normalizeZh(zh);
                LAST_REASON = "OK";
                LAST_DIAGNOSTICS = "chunks=1;parallel=" + PARALLEL + ";elapsedMs=0;googleTried=false";
                return Result.success(out);
            } catch (Exception ex) {
                LAST_REASON = "OFFLINE";
                return Result.fail(Reason.OFFLINE, "翻译服务没响应");
            }
        }

        long began = System.nanoTime();
        RunContext ctx = new RunContext();

        // 1. 专有名词占位，避免被机翻改坏
        List<String> terms = new ArrayList<>();
        String protectedText = protectProperNouns(src, terms);

        // 2. 分块（保连接符）
        List<Piece> pieces = splitDetailed(protectedText);
        if (pieces.isEmpty()) {
            LAST_REASON = "EMPTY";
            return Result.fail(Reason.EMPTY, "简介是空的");
        }
        ctx.chunks = pieces.size();

        // 3. 逐块翻译：单块直跑，多块并行（返回顺序 = 提交顺序）
        List<String> translated = new ArrayList<>(pieces.size());
        if (pieces.size() == 1) {
            String one = translateOne(pieces.get(0).text, chunkDeadline(), ctx);
            if (one == null) {
                return failFromContext(ctx, began);
            }
            translated.add(one);
        } else {
            List<Callable<String>> tasks = new ArrayList<>(pieces.size());
            for (Piece piece : pieces) {
                final String text = piece.text;
                tasks.add(() -> translateOne(text, chunkDeadline(), ctx));
            }
            long totalDeadline = began + (long) TOTAL_BUDGET_MS * 1_000_000L;
            long waitMs = Math.max(1L, remainingMs(totalDeadline));
            List<Future<String>> futures;
            try {
                futures = POOL.invokeAll(tasks, waitMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                cancelAll(null);
                LAST_REASON = "OFFLINE";
                return failFromContext(ctx, began);
            }
            for (Future<String> future : futures) {
                if (future.isCancelled()) {
                    cancelAll(futures);
                    return failFromContext(ctx, began);
                }
                String one;
                try {
                    one = future.get();
                } catch (Exception ex) {
                    cancelAll(futures);
                    return failFromContext(ctx, began);
                }
                if (one == null) {
                    cancelAll(futures);
                    return failFromContext(ctx, began);
                }
                translated.add(one);
            }
        }

        // 4. 段数校验：译文块数必须与原文块数一致
        if (translated.size() != pieces.size()) {
            LAST_REASON = "INVALID";
            logTranslate(ctx, began);
            return Result.fail(Reason.INVALID, "译文段落对不上");
        }

        // 5. 按原连接符拼回
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < translated.size(); i++) {
            if (i > 0) {
                joined.append(pieces.get(i).prefix);
            }
            joined.append(translated.get(i));
        }
        String whole = stripDemonstrativeOpening(normalizeZh(restoreProperNouns(joined.toString(), terms)), src);

        // 6. 空译文 / 回显 / 乱码 / 段落被压扁：一律失败，不把垃圾塞给用户
        Result validation = validateWhole(whole, src);
        if (!validation.ok()) {
            LAST_REASON = validation.code().name();
            logTranslate(ctx, began);
            return validation;
        }

        LAST_REASON = "OK";
        logTranslate(ctx, began);
        return Result.success(whole);
    }

    /** 从当前时刻起一个块级 deadline。 */
    private static long chunkDeadline() {
        return System.nanoTime() + (long) CHUNK_BUDGET_MS * 1_000_000L;
    }

    /** 取消全部未完成的块 Future，保证不拼半截译文。 */
    private static void cancelAll(List<Future<String>> futures) {
        if (futures == null) {
            return;
        }
        for (Future<String> future : futures) {
            future.cancel(true);
        }
    }

    /** 根据运行上下文组装失败结果；原因码优先取 MyMemory 的明确判定。 */
    private static Result failFromContext(RunContext ctx, long began) {
        String why = ctx.reason;
        Reason code;
        if ("QUOTA".equals(why)) {
            code = Reason.QUOTA;
        } else if ("FORMAT".equals(why)) {
            code = Reason.FORMAT;
        } else if ("INVALID".equals(why) || "EMPTY".equals(why)) {
            code = "EMPTY".equals(why) ? Reason.EMPTY : Reason.INVALID;
        } else {
            code = Reason.OFFLINE;
        }
        LAST_REASON = code.name();
        logTranslate(ctx, began);
        return switch (code) {
            case QUOTA -> Result.fail(Reason.QUOTA, "今天的免费翻译额度用完了，明天再试；简介还是原文。");
            case FORMAT -> Result.fail(Reason.FORMAT, "翻译服务返回的格式不对；简介还是原文，可以再点一次「简介翻译」。");
            case INVALID -> Result.fail(Reason.INVALID, "这次译文没用上（服务没翻动或结果异常）；简介还是原文，可以再点一次「简介翻译」。");
            case EMPTY -> Result.fail(Reason.EMPTY, "译文是空的；简介还是原文，可以再点一次「简介翻译」。");
            default -> Result.fail(Reason.OFFLINE, "翻译服务没响应；简介还是原文，可以再点一次「简介翻译」。");
        };
    }

    /** 整段译文的最终校验：空 / 乱码 / 回显 / 额度警告 / 段落数。 */
    private static Result validateWhole(String whole, String src) {
        if (whole == null || whole.isBlank()) {
            return Result.fail(Reason.EMPTY, "译文是空的");
        }
        if (isQuotaWarning(whole)) {
            return Result.fail(Reason.QUOTA, "今天的免费翻译额度用完了，明天再试；简介还是原文。");
        }
        if (whole.indexOf('\uFFFD') >= 0) {
            return Result.fail(Reason.INVALID, "译文有乱码");
        }
        if (sameAsSource(whole, src)) {
            return Result.fail(Reason.INVALID, "翻译服务没翻动");
        }
        if (countBlankLinePairs(whole) != countBlankLinePairs(src)) {
            return Result.fail(Reason.INVALID, "段落结构被压扁");
        }
        if (looksLikeGarbage(whole, src)) {
            return Result.fail(Reason.INVALID, "这次译文没用上（服务没翻动或结果异常）");
        }
        return Result.success(whole);
    }

    /** 统计 {@code \n\n} 段落分隔数量。 */
    private static int countBlankLinePairs(String s) {
        if (s == null) {
            return 0;
        }
        int n = 0;
        for (int i = 0; i + 1 < s.length(); i++) {
            if (s.charAt(i) == '\n' && s.charAt(i + 1) == '\n') {
                n++;
                i++;
            }
        }
        return n;
    }

    /**
     * 单块翻译：MyMemory 永远是第一句；失败且熔断放行才试 Google（同一次翻译最多 1 次）。
     * 返回 null 表示该块彻底失败，具体原因写进 {@code ctx.reason}。
     */
    private static String translateOne(String chunk, long deadline) {
        return translateOne(chunk, deadline, new RunContext());
    }

    /** 带运行上下文的单块翻译（并行块由任务调用这个重载）。 */
    private static String translateOne(String chunk, long deadline, RunContext ctx) {
        for (int attempt = 0; attempt <= RETRY; attempt++) {
            long remain = remainingMs(deadline);
            if (remain <= 0) {
                break;
            }
            if (attempt > 0 && remain < RETRY_MIN_REMAIN_MS) {
                break;
            }
            try {
                String url = MYMEMORY + encode(chunk) + LANGPAIR;
                String body = activeTransport().get(url, TIMEOUT);
                LAST_REQUEST_URL = "https://api.mymemory.translated.net/get?langpair=autodetect%7Czh-CN";
                ctx.requests.add("mymemory");
                ctx.endpoint = "mymemory";
                Result parsed = translatedOfMyMemory(body);
                if (!parsed.ok()) {
                    // 1.4.4：源=目标（原文已是中文）不是故障，把原文作为本块译文直接返回，
                    // 这样中英混排里被 autodetect 判成中文的块原样保留，其余块照常翻译。
                    if (parsed.code() == Reason.SAME_LANGUAGE) {
                        return chunk;
                    }
                    ctx.reason = parsed.code().name();
                    // 额度告警是终局判定，不再走备用端点（否则英文警告可能被当成备用译文）
                    if (parsed.code() == Reason.QUOTA) {
                        return null;
                    }
                    continue;
                }
                String zh = parsed.text();
                if (zh.isBlank()) {
                    ctx.reason = "EMPTY";
                    continue;
                }
                // 形态兜底：原文含非 ASCII 正文但译文全 ASCII（典型英文警告回显）
                if (hasNonAsciiOutsidePlaceholders(chunk)
                        && !hasNonAsciiOutsidePlaceholders(zh)) {
                    ctx.reason = "INVALID";
                    continue;
                }
                return zh;
            } catch (Exception ex) {
                ctx.reason = "OFFLINE";
                // 剩余预算不够重试一次就直接判失败，绝不叠出 6s / 8s 空等
                if (remainingMs(deadline) < RETRY_MIN_REMAIN_MS) {
                    break;
                }
            }
        }
        return tryGoogle(chunk, deadline, ctx);
    }

    /** Google 末位备用：熔断放行 + 同次翻译最多 1 次 + 独立 2s 超时。 */
    private static String tryGoogle(String chunk, long deadline, RunContext ctx) {
        if (!googleAllowed()) {
            return null;
        }
        if (remainingMs(deadline) < RETRY_MIN_REMAIN_MS) {
            return null;
        }
        if (!ctx.googleTried.compareAndSet(false, true)) {
            return null;
        }
        ctx.googleAttempted = true;
        try {
            String url = GOOGLE + encode(chunk);
            String body = activeGoogleTransport().get(url, GOOGLE_TIMEOUT);
            LAST_REQUEST_URL = "https://translate.googleapis.com/translate_a/single?langpair=autodetect%7Czh-CN";
            ctx.requests.add("google");
            ctx.endpoint = "google";
            String zh = joinParts(allTranslatedOfGoogle(body));
            if (zh.isBlank()) {
                googleFailed();
                ctx.reason = "EMPTY";
                return null;
            }
            googleSucceeded();
            return zh;
        } catch (Exception ex) {
            googleFailed();
            ctx.reason = "OFFLINE";
            return null;
        }
    }

    /** Google 是否允许被打：冷却中不打、连续失败达阈值不打。 */
    private static boolean googleAllowed() {
        if (System.currentTimeMillis() < GOOGLE_COOLDOWN_UNTIL) {
            return false;
        }
        return GOOGLE_FAILS.get() < GOOGLE_FAIL_LIMIT;
    }

    /** Google 失败一次：计数达到阈值即进入 10 分钟冷却。 */
    private static void googleFailed() {
        int fails = GOOGLE_FAILS.incrementAndGet();
        if (fails >= GOOGLE_FAIL_LIMIT) {
            GOOGLE_COOLDOWN_UNTIL = System.currentTimeMillis() + GOOGLE_COOLDOWN_MS;
        }
    }

    /** Google 成功即清零熔断状态。 */
    private static void googleSucceeded() {
        GOOGLE_FAILS.set(0);
        GOOGLE_COOLDOWN_UNTIL = 0L;
    }

    /** 剩余预算（毫秒），不会为负。 */
    private static long remainingMs(long deadlineNanos) {
        long left = deadlineNanos - System.nanoTime();
        if (left <= 0L) {
            return 0L;
        }
        return left / 1_000_000L;
    }

    /** 性能自检日志：只记块数 / 并发 / 耗时 / 端点 / 原因，不打原文与译文。 */
    private static void logTranslate(RunContext ctx, long began) {
        LAST_DIAGNOSTICS = "chunks=" + ctx.chunks + ";parallel=" + PARALLEL
                + ";elapsedMs=" + ((System.nanoTime() - began) / 1_000_000L)
                + ";googleTried=" + ctx.googleAttempted;
        System.err.println("[translate] " + LAST_DIAGNOSTICS
                + " endpoint=" + ctx.endpoint + " reason=" + ctx.reason);
    }

    /** URL 编码（UTF-8）。 */
    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** 把 Google 一个块可能返回的多句译文拼成一段。 */
    private static String joinParts(List<String> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(p);
        }
        return sb.toString().trim();
    }

    /** 分块内部表示：{@code prefix} 是接在本块之前的连接符。 */
    private static final class Piece {
        final String text;
        final String prefix;

        Piece(String text, String prefix) {
            this.text = text;
            this.prefix = prefix;
        }
    }

    /**
     * 分块四步：段落（\n\n）→ 句子（空格）→ 硬切（无连接符）→ 合并到 ≤ 12 块。
     * 连接符逐块记录，翻完按原样拼回，保段落与换行结构。
     */
    static List<String> splitChunks(String src) {
        List<Piece> pieces = splitDetailed(src);
        List<String> out = new ArrayList<>();
        for (Piece p : pieces) {
            out.add(p.text);
        }
        return out;
    }

    /** 带连接符的分块（内部用）。 */
    private static List<Piece> splitDetailed(String src) {
        List<Piece> pieces = new ArrayList<>();
        String[] paras = PARA_BREAK.split(src, -1);
        boolean firstPara = true;
        for (String para : paras) {
            if (para.isEmpty()) {
                if (firstPara) {
                    firstPara = false;
                }
                continue;
            }
            String paraPrefix = firstPara ? "" : "\n\n";
            firstPara = false;

            String[] sentences = SENTENCE_END.split(para, -1);
            boolean firstSentInPara = true;
            for (String sentence : sentences) {
                if (sentence.isEmpty()) {
                    continue;
                }
                List<String> hards = hardSplit(sentence, CHUNK_CHARS);
                boolean firstHard = true;
                for (String hard : hards) {
                    String prefix;
                    if (firstSentInPara && firstHard) {
                        prefix = paraPrefix;
                    } else if (firstHard) {
                        prefix = " ";
                    } else {
                        prefix = "";
                    }
                    pieces.add(new Piece(hard, prefix));
                    firstHard = false;
                    firstSentInPara = false;
                }
            }
        }
        // 合并相邻最短块，直到块数 ≤ 上限（不丢字符，prefix 取前块的）
        while (pieces.size() > MAX_CHUNKS) {
            int best = -1;
            int bestLen = Integer.MAX_VALUE;
            for (int i = 0; i + 1 < pieces.size(); i++) {
                int len = pieces.get(i).text.length() + pieces.get(i + 1).text.length();
                if (len < bestLen) {
                    bestLen = len;
                    best = i;
                }
            }
            if (best < 0) {
                break;
            }
            Piece a = pieces.get(best);
            Piece b = pieces.get(best + 1);
            pieces.set(best, new Piece(a.text + b.prefix + b.text, a.prefix));
            pieces.remove(best + 1);
        }
        return pieces;
    }

    /** 按字符硬切；优先在最近空格处断开，不切断英文单词。 */
    private static List<String> hardSplit(String text, int limit) {
        List<String> out = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            if (text.length() - start <= limit) {
                out.add(text.substring(start));
                break;
            }
            int end = start + limit;
            int cut = end;
            for (int i = end; i > start + limit / 2; i--) {
                char c = text.charAt(i - 1);
                if (c == ' ' || c == '\t') {
                    cut = i;
                    break;
                }
            }
            if (cut <= start) {
                cut = end;
            }
            out.add(text.substring(start, cut).stripTrailing());
            start = cut;
            while (start < text.length() && text.charAt(start) == ' ') {
                start++;
            }
        }
        if (out.isEmpty()) {
            out.add("");
        }
        return out;
    }

    /** 专有名词占位：返回占位后的文本，并把原文名词按序写进 terms。 */
    static String protectProperNouns(String src, List<String> terms) {
        String out = src;
        for (String noun : PROPER_NOUNS) {
            Pattern p = Pattern.compile("(?<![A-Za-z])" + Pattern.quote(noun) + "(?![A-Za-z])");
            Matcher m = p.matcher(out);
            StringBuilder sb = new StringBuilder();
            int last = 0;
            while (m.find()) {
                sb.append(out, last, m.start());
                terms.add(noun);
                if (terms.size() - 1 <= 0x1FFF) {
                    sb.append(PH_BASE).append((char) (PH_BASE + terms.size() - 1));
                } else {
                    sb.append(noun);
                }
                last = m.end();
            }
            sb.append(out, last, out.length());
            out = sb.toString();
        }
        return out;
    }

    /** 还原专有名词占位符；占位被机翻吃掉时保持原样（误译回修表兜底）。 */
    static String restoreProperNouns(String zh, List<String> terms) {
        if (terms == null || terms.isEmpty()) {
            return zh;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < zh.length(); i++) {
            char c = zh.charAt(i);
            if (c == PH_BASE && i + 1 < zh.length()) {
                char idx = zh.charAt(i + 1);
                int n = idx - PH_BASE;
                if (n >= 0 && n < terms.size()) {
                    sb.append(terms.get(n));
                    i++;
                    continue;
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 术语保真 + 去机翻腔的纯函数。只做可判定的安全清理：
     * 术语表、复数直译回修、固定搭配「该/其」、全角标点、重复标点。
     * 不做全局「该/其/之」替换（会误伤正常句子）。
     */
    public static String normalizeZh(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw;
        // 1. 去翻译前缀
        s = s.replaceAll("^\\s*(翻译|译文|中文)\\s*[:：]\\s*", "");
        // 2. 术语表：英文词 → 固定中文（词边界，大小写不敏感）
        for (Object[] pair : GLOSSARY) {
            String en = (String) pair[0];
            String zh = (String) pair[1];
            s = Pattern.compile("(?<![A-Za-z])" + Pattern.quote(en) + "(?![A-Za-z])",
                    Pattern.CASE_INSENSITIVE).matcher(s).replaceAll(Matcher.quoteReplacement(zh));
        }
        // 3. 误译回修（长词先替换，避免「模组模式」被「模组」先吃掉）
        for (Object[] pair : MISTRANSLATION) {
            s = s.replace((String) pair[0], (String) pair[1]);
        }
        // 4. 重复字 / 重复标点
        s = s.replace("的的", "的").replace("了了", "了").replace("，，", "，")
                .replace("。。", "。").replace("！！", "！").replace("？？", "？")
                .replace("!!", "！").replace("??", "？").replace(";;", "；").replace("::", "：");
        // 5. 汉字之间的多余半角空格
        s = s.replaceAll("([\\u4e00-\\u9fff])\\s+([\\u4e00-\\u9fff])", "$1$2");
        // 6. 中文语境标点归位：汉字后的半角逗号 / 句点 / 分号 / 冒号 / 叹号 / 问号 → 全角
        s = s.replaceAll("([\\u4e00-\\u9fff]),\\s*", "$1，");
        s = s.replaceAll("([\\u4e00-\\u9fff])\\.\\s*(?=[\\u4e00-\\u9fff]|$)", "$1。");
        s = s.replaceAll("([\\u4e00-\\u9fff]);\\s*", "$1；");
        s = s.replaceAll("([\\u4e00-\\u9fff]):\\s*(?=[\\u4e00-\\u9fff]|$)", "$1：");
        s = s.replaceAll("([\\u4e00-\\u9fff])!\\s*", "$1！");
        s = s.replaceAll("([\\u4e00-\\u9fff])\\?\\s*", "$1？");
        // 7. 汉字语境的成对半角括号 → 全角
        s = s.replaceAll("\\(([^()]*[\\u4e00-\\u9fff][^()]*)\\)", "（$1）");
        return s.trim();
    }

    /**
     * 保守去「这是一个……」套句前缀：只有原文段首确实是 A / An / This is a(n)，
     * 且译文段首是「这是一个 / 这是一款」时才去；其余情况一个字不动。
     */
    public static String stripDemonstrativeOpening(String zh, String src) {
        if (zh == null) {
            return "";
        }
        if (src == null) {
            return zh;
        }
        String original = src.stripLeading();
        boolean article = Pattern.matches("(?i)^(A|An)\\s+.*", original)
                || Pattern.matches("(?i)^This is an?\\s+.*", original);
        if (!article) {
            return zh;
        }
        String out = zh.stripLeading();
        if (out.startsWith("这是一个的")) {
            return out.substring(5).stripLeading();
        }
        if (out.startsWith("这是一个") || out.startsWith("这是一款")) {
            return out.substring(4).stripLeading();
        }
        return zh;
    }

    /** CJK 字符占比（0.0~1.0），保留供历史探针兼容；不再用于入口显隐。 */
    public static double cjkRatio(String s) {
        if (s == null || s.isBlank()) {
            return 0.0;
        }
        int cjk = countMatches(HAN, s) + countMatches(HIRA_KATA, s) + countMatches(HANGUL, s);
        int total = nonBlankCount(s);
        return total == 0 ? 0.0 : (double) cjk / total;
    }

    /** 汉字占非空白字符的比例。 */
    public static double hanRatio(String s) {
        if (s == null || s.isBlank()) {
            return 0.0;
        }
        int total = nonBlankCount(s);
        return total == 0 ? 0.0 : (double) countMatches(HAN, s) / total;
    }

    /** 拉丁字母（含扩展区）占非空白字符的比例。 */
    public static double latinRatio(String s) {
        if (s == null || s.isBlank()) {
            return 0.0;
        }
        int total = nonBlankCount(s);
        return total == 0 ? 0.0 : (double) countMatches(LATIN, s) / total;
    }

    /** 假名数量。 */
    private static int kanaCount(String s) {
        return countMatches(HIRA_KATA, s);
    }

    /** 韩文字符数量。 */
    private static int hangulCount(String s) {
        return countMatches(HANGUL, s);
    }

    /** 非空白字符数：三个 ratio 共享同一分母，可相加比较。 */
    private static int nonBlankCount(String s) {
        int total = 0;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isWhitespace(s.charAt(i))) {
                total++;
            }
        }
        return total;
    }

    /** 正则命中次数。 */
    private static int countMatches(Pattern pattern, String s) {
        Matcher m = pattern.matcher(s);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    /**
     * 简介主体语言：判定顺序不可交换。
     * 假名 → JA；韩文 → KO；拉丁 ≥20% → LATIN；汉字 ≥30% 且拉丁 <20% → ZH；其余 → OTHER。
     */
    public static DescLang descLanguage(String s) {
        if (s == null || s.isBlank()) {
            return DescLang.OTHER;
        }
        if (kanaCount(s) > 0) {
            return DescLang.JA;
        }
        if (hangulCount(s) > 0) {
            return DescLang.KO;
        }
        double latin = latinRatio(s);
        if (latin >= LATIN_SHOW_RATIO) {
            return DescLang.LATIN;
        }
        if (hanRatio(s) >= ZH_HIDE_RATIO && latin < LATIN_SHOW_RATIO) {
            return DescLang.ZH;
        }
        return DescLang.OTHER;
    }

    /** 是否有占位符之外的非 ASCII 正文字符。 */
    private static boolean hasNonAsciiOutsidePlaceholders(String s) {
        if (s == null) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 127) {
                continue;
            }
            if (c >= PH_BASE && c <= 0xF8FF) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * MyMemory 匿名额度耗尽时是 HTTP 200，但 translatedText 里塞英文警告。
     * 命中任一特征词即判 QUOTA，绝不能当译文写进正文。
     */
    public static boolean isQuotaWarning(String text) {
        if (text == null) {
            return false;
        }
        String upper = text.toUpperCase(Locale.ROOT);
        return upper.contains("MYMEMORY WARNING")
                || upper.contains("USED ALL AVAILABLE FREE TRANSLATIONS")
                || upper.contains("NEXT AVAILABLE IN")
                || upper.contains("QUOTA")
                || upper.contains("EXCEEDED THE DAILY LIMIT");
    }

    /** UI 落字前的第四道闸：额度警告 / 乱码 / 原文回显一律不落字。 */
    public static boolean looksLikeGarbage(String zh, String src) {
        if (zh == null || zh.isBlank()) {
            return true;
        }
        if (isQuotaWarning(zh)) {
            return true;
        }
        if (zh.indexOf('\uFFFD') >= 0) {
            return true;
        }
        if (sameAsSource(zh, src)) {
            return true;
        }
        return false;
    }

    /**
     * Google 顶层数组的专用取串：从 {@code [[[} 后逐个扫句子对，取每对第一个 JSON 字符串。
     * 不改 {@link Json} 的能力边界（它只支持顶层对象）。
     */
    static List<String> allTranslatedOfGoogle(String body) throws IOException {
        List<String> out = new ArrayList<>();
        int at = body.indexOf("[[[");
        if (at < 0) {
            throw new IOException("返回格式不对");
        }
        int[] pos = {at + 1};
        expect(pos, body, '[');
        while (true) {
            skipWhitespace(pos, body);
            if (pos[0] >= body.length()) {
                break;
            }
            char c = body.charAt(pos[0]);
            if (c == ']') {
                pos[0]++;
                break;
            }
            if (c == ',') {
                pos[0]++;
                continue;
            }
            if (c != '[') {
                throw new IOException("返回格式不对");
            }
            pos[0]++;
            skipWhitespace(pos, body);
            if (pos[0] >= body.length() || body.charAt(pos[0]) != '"') {
                throw new IOException("返回格式不对");
            }
            int[] strPos = {pos[0]};
            String translated = readString(body, strPos);
            out.add(translated);
            pos[0] = strPos[0];
            skipPairRest(pos, body);
        }
        if (out.isEmpty()) {
            throw new IOException("返回格式不对");
        }
        return out;
    }

    /** 兼容旧调用：Google 顶层数组的第一个译文串。 */
    static String firstTranslatedOfGoogle(String body) throws IOException {
        List<String> parts = allTranslatedOfGoogle(body);
        return parts.isEmpty() ? "" : parts.get(0);
    }

    /** 跳到句子对的结尾 ']' 之后（字符串感知）。 */
    private static void skipPairRest(int[] pos, String body) throws IOException {
        while (pos[0] < body.length()) {
            char c = body.charAt(pos[0]);
            if (c == '"') {
                int[] p = {pos[0]};
                readString(body, p);
                pos[0] = p[0];
                continue;
            }
            if (c == ']') {
                pos[0]++;
                return;
            }
            pos[0]++;
        }
        throw new IOException("返回格式不对");
    }

    /** 解析一个 JSON 字符串（pos 指向开头双引号），返回解码值，pos 移到结束引号后。 */
    private static String readString(String body, int[] pos) throws IOException {
        if (pos[0] >= body.length() || body.charAt(pos[0]) != '"') {
            throw new IOException("返回格式不对");
        }
        pos[0]++;
        StringBuilder sb = new StringBuilder();
        while (pos[0] < body.length()) {
            char c = body.charAt(pos[0]++);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\') {
                if (pos[0] >= body.length()) {
                    throw new IOException("返回格式不对");
                }
                char e = body.charAt(pos[0]++);
                switch (e) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos[0] + 4 > body.length()) {
                            throw new IOException("返回格式不对");
                        }
                        String hex = body.substring(pos[0], pos[0] + 4);
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException ex) {
                            throw new IOException("返回格式不对");
                        }
                        pos[0] += 4;
                    }
                    default -> sb.append(e);
                }
            } else {
                sb.append(c);
            }
        }
        throw new IOException("返回格式不对");
    }

    /** 断言当前字符是指望值并前移。 */
    private static void expect(int[] pos, String body, char want) throws IOException {
        if (pos[0] >= body.length() || body.charAt(pos[0]) != want) {
            throw new IOException("返回格式不对");
        }
        pos[0]++;
    }

    /** 跳过空白。 */
    private static void skipWhitespace(int[] pos, String body) {
        while (pos[0] < body.length() && Character.isWhitespace(body.charAt(pos[0]))) {
            pos[0]++;
        }
    }

    /**
     * MyMemory 响应解析：顶层对象 → responseStatus 闸 → responseData.translatedText。
     * 返回 {@link Result}，额度告警 / 格式异常 / 空译文都带明确原因码，绝不抛给 UI。
     */
    static Result translatedOfMyMemory(String body) {
        if (body == null || body.isBlank()) {
            return Result.fail(Reason.FORMAT, "翻译服务返回的格式不对");
        }
        try {
            Object parsed = Json.parse(body);
            if (!(parsed instanceof Map<?, ?> root)) {
                return Result.fail(Reason.FORMAT, "翻译服务返回的格式不对");
            }
            // 1.4.4：先取 responseDetails，非 200 时按 details 分档，绝不一律 QUOTA。
            Object detailObj = root.get("responseDetails");
            String details = detailObj instanceof String ds ? ds : "";
            int statusCode = 200;
            Object status = root.get("responseStatus");
            if (status instanceof Number number) {
                statusCode = number.intValue();
            } else if (status instanceof String rawStatus) {
                try {
                    statusCode = Integer.parseInt(rawStatus.trim());
                } catch (NumberFormatException ex) {
                    return Result.fail(Reason.FORMAT, "翻译服务返回的格式不对");
                }
            }
            if (statusCode != 200) {
                // 额度特征优先：含 QUOTA / FREE TRANSLATIONS / DAILY LIMIT / MYMEMORY WARNING 等。
                if (isQuotaWarning(details)) {
                    return Result.fail(Reason.QUOTA, "今天的免费翻译额度用完了，明天再试；简介还是原文。");
                }
                // 源=目标：MyMemory 拒绝同语言对，原文已是中文，无需翻译，绝不是额度问题。
                String upper = details.toUpperCase(Locale.ROOT);
                if (upper.contains("PLEASE SELECT TWO DISTINCT LANGUAGES")
                        || upper.contains("TWO DISTINCT LANGUAGES")
                        || upper.contains("SAME LANGUAGE")) {
                    return Result.fail(Reason.SAME_LANGUAGE, "源语言与目标语言相同，原文已是中文，无需翻译");
                }
                // 其它非 200（无效语言对 / 服务临时错误）：按格式错误处理，绝不误报额度。
                return Result.fail(Reason.FORMAT, "翻译服务返回状态 " + statusCode
                        + (details.isEmpty() ? "" : "：" + details));
            }
            Object data = root.get("responseData");
            if (!(data instanceof Map<?, ?> dataMap)) {
                return Result.fail(Reason.FORMAT, "翻译服务返回的格式不对");
            }
            Object text = dataMap.get("translatedText");
            if (!(text instanceof String s)) {
                return Result.fail(Reason.FORMAT, "翻译服务返回的格式不对");
            }
            String zh = unescapeHtml(s.trim());
            if (isQuotaWarning(zh)) {
                return Result.fail(Reason.QUOTA, "今天的免费翻译额度用完了，明天再试；简介还是原文。");
            }
            if (zh.isEmpty()) {
                return Result.fail(Reason.EMPTY, "译文是空的");
            }
            return Result.success(zh);
        } catch (IllegalArgumentException ex) {
            return Result.fail(Reason.FORMAT, "翻译服务返回的格式不对");
        }
    }

    /** 解 MyMemory 常见的 HTML 实体。 */
    private static String unescapeHtml(String s) {
        return s.replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }

    /**
     * 判「译文是否等于原文回显」：忽略大小写与标点差异，仅比较字母数字与 CJK 序列。
     * 完全一致视为没翻动，按失败处理。
     */
    private static boolean sameAsSource(String zh, String src) {
        String a = signature(zh);
        String b = signature(src);
        return !a.isEmpty() && a.equals(b);
    }

    /** 提取字母数字与 CJK 作为比较签名。 */
    private static String signature(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ QA 钩子（1.4.3）
    // 命名一律带 143 后缀，绝不复用 1.4.2 的历史名字（历史重名会静默漏跑）。

    /** QA：端点顺序 + 三个超时值。 */
    public static String endpointOrderForTests143() {
        return "mymemory→google;connect=" + CONNECT_TIMEOUT.toMillis()
                + "ms;request=" + TIMEOUT.toMillis()
                + "ms;google=" + GOOGLE_TIMEOUT.toMillis() + "ms";
    }

    /** QA：三层预算与并发口径。 */
    public static String translateBudgetForTests143() {
        return "chunk=" + CHUNK_BUDGET_MS + "ms;total=" + TOTAL_BUDGET_MS
                + "ms;retry=" + RETRY + ";parallel=" + PARALLEL;
    }

    /** QA：最近一次请求的脱敏 URL（host + langpair，不含简介正文）。 */
    public static String lastRequestUrlForTests143() {
        return LAST_REQUEST_URL;
    }

    /** QA：简介语言判定。 */
    public static String descLanguageForTests143(String s) {
        return descLanguage(s).name();
    }

    /** QA：纯函数显隐判定。 */
    public static boolean shouldShowDescForLanguageForTests143(String s) {
        return descLanguage(s) != DescLang.ZH;
    }

    /** QA：注入主端点传输桩。 */
    public static void setTransportForTests143(Transport t) {
        transport = t;
    }

    /** QA：注入备用端点传输桩。 */
    public static void setGoogleTransportForTests143(Transport t) {
        googleTransport = t;
    }

    /** QA：完整配置快照。 */
    public static String configSnapshotForTests143() {
        return configForTests() + ";" + translateBudgetForTests143() + ";"
                + endpointOrderForTests143();
    }

    /** QA：实际发出的 User-Agent。 */
    public static String userAgentForTests143() {
        return "GBL-Launcher/" + LauncherApp.VERSION;
    }

    /** QA：喂指定 MyMemory JSON，返回该次翻译的原因码名。 */
    public static String dispatchMyMemoryBodyForTests143(String raw, String body) {
        Transport previous = transport;
        Transport previousGoogle = googleTransport;
        Function<String, String> previousStub = translateStub;
        try {
            translateStub = null;
            transport = (url, timeout) -> body;
            googleTransport = (url, timeout) -> {
                throw new IOException("QA stub: no fallback");
            };
            translate(raw);
            return LAST_REASON;
        } finally {
            transport = previous;
            googleTransport = previousGoogle;
            translateStub = previousStub;
        }
    }

    /** QA：最近一次失败 / 成功原因码名。 */
    public static String lastTranslateReasonForTests143() {
        return LAST_REASON;
    }

    /** QA：性能与「Google 只打一次」诊断。 */
    public static String translateDiagnosticsForTests143() {
        return LAST_DIAGNOSTICS;
    }

    /** QA：金样本五个信息点命中数（0~5）。 */
    public static int goldSampleKeywordsForTests143(String zh) {
        if (zh == null) {
            return 0;
        }
        String[][] groups = {
                {"轻量", "轻巧", "轻负载"},
                {"模块化", "模块"},
                {"钩子", "hook"},
                {"互通", "互操作", "兼容互通"},
                {"Fabric"},
        };
        int hit = 0;
        for (String[] group : groups) {
            for (String word : group) {
                if (zh.contains(word)) {
                    hit++;
                    break;
                }
            }
        }
        return hit;
    }

    /** QA：质量清理纯函数结果。 */
    public static String normalizeSampleForTests143(String zh) {
        return normalizeZh(zh);
    }

    /** QA：供 QA 重置桩与熔断状态。 */
    public static void resetForTests() {
        transport = null;
        googleTransport = null;
        translateStub = null;
        GOOGLE_FAILS.set(0);
        GOOGLE_COOLDOWN_UNTIL = 0L;
        LAST_REQUEST_URL = "";
        LAST_REASON = "OK";
    }

    // ------------------------------------------------------------------ QA 钩子（1.4.4）
    // 命名一律带 144 后缀，绝不复用历史名字（历史重名会静默漏跑）。

    /**
     * QA：直接把 MyMemory JSON 喂给解析层，返回原因码名。不触发任何网络与备用端点。
     * 用于证明「非 200 按 responseDetails 分流」而非一律 QUOTA：
     * 同一语言对错误返回 SAME_LANGUAGE，额度警告返回 QUOTA，其它错误返回 FORMAT。
     */
    public static String myMemoryReasonForTests144(String body) {
        return translatedOfMyMemory(body).code().name();
    }

    /** QA：喂指定 MyMemory JSON 走完整 translate，返回本次原因码名。 */
    public static String dispatchMyMemoryBodyForTests144(String raw, String body) {
        Transport previous = transport;
        Transport previousGoogle = googleTransport;
        Function<String, String> previousStub = translateStub;
        try {
            translateStub = null;
            transport = (url, timeout) -> body;
            googleTransport = (url, timeout) -> {
                throw new IOException("QA stub: no fallback");
            };
            translate(raw);
            return LAST_REASON;
        } finally {
            transport = previous;
            googleTransport = previousGoogle;
            translateStub = previousStub;
        }
    }

    /** 供 QA 检查当前块数上限与超时配置（只读快照，历史 1.4.2 探针保留）。 */
    static String configForTests() {
        return "chunks=" + MAX_CHUNKS + ",chars=" + CHUNK_CHARS
                + ",retry=" + RETRY + ",timeout=" + TIMEOUT.toSeconds() + "s";
    }
}
