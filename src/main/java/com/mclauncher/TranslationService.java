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
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 1.4.2 简介翻译服务：零密钥、零第三方依赖，纯 JDK {@code java.net.http}。
 *
 * <p>主端点 Google {@code translate_a/single}（非官方网页端点），备端点 MyMemory；
 * 两者都不需要用户填 key。只发送简介正文，不发送项目名 / 作者 / 路径 / 账号 / 设备信息。
 *
 * <p>本类只产出 {@link Result}，绝不碰 JavaFX；超时、重试、失败一律返回明确状态，
 * 不向 UI 抛异常。文本落字、toast 都在调用方（{@code ShellView}）的 FX 线程完成。
 */
public final class TranslationService {

    /** Google 非官方网页翻译端点。返回顶层 JSON 数组，必须用专用取串函数解析。 */
    static final String GOOGLE =
            "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=zh-CN&dt=t&q=";
    /** MyMemory 免密钥端点。返回顶层 JSON 对象，可用自带 {@link Json#parse(String)}。 */
    static final String MYMEMORY =
            "https://api.mymemory.translated.net/get?q=";
    /** MyMemory 的 langpair 尾串。 */
    private static final String MYMEMORY_LANG = "&langpair=en%7Czh-CN";

    /** 单块字符上限：MyMemory 匿名 500 字符限额内，Google GET URL 也安全。 */
    static final int CHUNK_CHARS = 450;
    /** 块数硬上限：超过即合并相邻最短块，绝不无限发请求。 */
    static final int MAX_CHUNKS = 12;
    /** 每块失败自动重试次数（共 2 次尝试），主端点两次都挂再换备端点。 */
    static final int RETRY = 1;
    /** 单次请求超时。 */
    static final Duration TIMEOUT = Duration.ofSeconds(8);

    /** QA 桩口：注入后替代真实网络传输；正常运行时为 null。仅测试进程内可见。 */
    static volatile Transport transport = null;
    /** QA 整段译文桩：注入后直接返回定值译文（跳过分块与网络）；正常运行时为 null。 */
    public static volatile Function<String, String> translateStub = null;

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** CJK 字符正则：汉字 + 日文假名 + 韩文，用于「中文简介不显示入口」。 */
    private static final Pattern CJK = Pattern.compile(
            "[\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufaff\\u3040-\\u30ff\\uac00-\\ud7af]");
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
            {"shaderpacks", "光影包"}, {"shaderpack", "光影包"},
            {"shaders", "光影"}, {"shader", "光影"},
            {"worlds", "世界"}, {"world", "世界"},
            {"saves", "存档"}, {"save", "存档"},
            {"datapacks", "数据包"}, {"datapack", "数据包"},
            {"loaders", "加载器"}, {"loader", "加载器"},
            {"dependencies", "前置"}, {"dependency", "前置"},
    };

    /** 误译回修表：机翻产物 → 正确说法。MC 语境下这些词是明确该修的。 */
    private static final Object[][] MISTRANSLATION = {
            {"国防部", "模组"}, {"改装", "模组"}, {"模组模式", "模组"},
            {"着色器", "光影"}, {"模组包", "整合包"}, {"模组整合包", "整合包"},
            {"依赖项", "前置"}, {"依赖关系", "前置"},
            {"装载机", "加载器"}, {"装载器", "加载器"},
            {"我的世界", "Minecraft"}, {"矿艺", "Minecraft"},
            {"织物", "Fabric"}, {"锻造", "Forge"},
    };

    private TranslationService() {
        // 静态工具类
    }

    /**
     * 翻译结果。{@code ok=true} 时 {@code text} 为译文、{@code reason} 为空；
     * 失败时 {@code text} 为空、{@code reason} 为中文原因。绝不用异常向 UI 传递失败。
     */
    public record Result(boolean ok, String text, String reason) {
        /** 成功结果。 */
        public static Result success(String text) {
            return new Result(true, text, "");
        }

        /** 失败结果。 */
        public static Result fail(String reason) {
            return new Result(false, "", reason == null ? "翻译失败" : reason);
        }
    }

    /** 最小网络传输接口，供 QA 注入桩。 */
    public interface Transport {
        /** GET 指定 URL 返回响应体；失败抛 {@link IOException}。 */
        String get(String url) throws IOException;
    }

    /** 默认传输实现：JDK HttpClient，8 秒超时，非 2xx 视为失败。 */
    private static final Transport HTTP = url -> {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(TIMEOUT)
                .header("User-Agent", "GBL-Launcher/1.4.2")
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
    };

    /** 当前生效的传输：QA 桩优先，否则真实 HTTP。 */
    private static Transport activeTransport() {
        return transport != null ? transport : HTTP;
    }

    /**
     * 翻译一段简介。全链路在调用线程同步执行（调用方放在后台线程）；
     * 任何失败都返回 {@link Result#fail(String)}，不抛异常。
     */
    public static Result translate(String src) {
        if (src == null || src.isBlank()) {
            return Result.fail("简介是空的");
        }
        Function<String, String> stub = translateStub;
        if (stub != null) {
            try {
                String zh = stub.apply(src);
                if (zh == null || zh.isBlank()) {
                    return Result.fail("译文是空的");
                }
                return Result.success(normalizeZh(zh));
            } catch (Exception ex) {
                return Result.fail("翻译服务没响应");
            }
        }

        // 1. 专有名词占位，避免被机翻改坏
        List<String> terms = new ArrayList<>();
        String protectedText = protectProperNouns(src, terms);

        // 2. 分块（保连接符）
        List<Piece> pieces = splitDetailed(protectedText);
        if (pieces.isEmpty()) {
            return Result.fail("简介是空的");
        }

        // 3. 逐块翻译（每块重试 1 次，主挂换备）
        List<String> translated = new ArrayList<>();
        long began = System.nanoTime();
        for (Piece piece : pieces) {
            String one = translateOne(piece.text);
            if (one == null) {
                return Result.fail("翻译服务没响应");
            }
            translated.add(one);
        }
        // 日志只记段数与耗时，不打原文与译文
        System.err.println("[translate] chunks=" + pieces.size()
                + " ms=" + ((System.nanoTime() - began) / 1_000_000));

        // 4. 段数校验：译文段数必须与原文块数一致，防止机翻丢段 / 加段
        if (translated.size() != pieces.size()) {
            return Result.fail("译文段落对不上");
        }

        // 5. 按原连接符拼回
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < translated.size(); i++) {
            if (i > 0) {
                joined.append(pieces.get(i).prefix);
            }
            joined.append(translated.get(i));
        }
        String whole = restoreProperNouns(joined.toString(), terms);
        whole = normalizeZh(whole);

        // 6. 空译文 / 英文回显 / 乱码：一律失败，不把垃圾塞给用户
        if (whole.isBlank()) {
            return Result.fail("译文是空的");
        }
        if (whole.indexOf('\uFFFD') >= 0) {
            return Result.fail("译文有乱码");
        }
        if (sameAsSource(whole, src)) {
            return Result.fail("翻译服务没翻动");
        }
        return Result.success(whole);
    }

    /**
     * 单块翻译：主端点尝试 {@code RETRY + 1} 次，全挂再走备端点 1 次；
     * 返回 null 表示该块彻底失败。
     */
    private static String translateOne(String chunk) {
        for (int i = 0; i <= RETRY; i++) {
            try {
                String body = activeTransport().get(GOOGLE + encode(chunk));
                List<String> parts = allTranslatedOfGoogle(body);
                String zh = joinParts(parts);
                if (!zh.isBlank()) {
                    return zh;
                }
            } catch (Exception ignored) {
                // 主端点失败，下面重试 / 换备
            }
        }
        try {
            String body = activeTransport().get(MYMEMORY + encode(chunk) + MYMEMORY_LANG);
            String zh = translatedOfMyMemory(body);
            if (!zh.isBlank()) {
                return zh;
            }
        } catch (Exception ignored) {
            // 备端点也失败，交给上层判失败
        }
        return null;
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
     * 术语保真 + 去机翻腔的纯函数：QA 用它离线核对术语表 100% 命中、机翻特征零命中。
     * 只做可判定的安全清理，不批量删「该/其/之」（会误伤句子）。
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
        s = s.replace("的的", "的").replace("了了", "了").replace("，，", "，");
        // 5. 汉字之间的多余半角空格
        s = s.replaceAll("([\\u4e00-\\u9fff])\\s+([\\u4e00-\\u9fff])", "$1$2");
        // 6. 中文语境标点归位：汉字后的半角逗号 / 句点 → 全角
        s = s.replaceAll("([\\u4e00-\\u9fff]),\\s*", "$1，");
        s = s.replaceAll("([\\u4e00-\\u9fff])\\.\\s*(?=[\\u4e00-\\u9fff]|$)", "$1。");
        return s.trim();
    }

    /** CJK 字符占比（0.0~1.0）。占比 ≥ 0.30 视为中文简介，不显示翻译入口。 */
    public static double cjkRatio(String s) {
        if (s == null || s.isBlank()) {
            return 0.0;
        }
        int cjk = 0;
        int total = 0;
        Matcher m = CJK.matcher(s);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            total++;
        }
        m.reset();
        while (m.find()) {
            cjk++;
        }
        return total == 0 ? 0.0 : (double) cjk / total;
    }

    /**
     * Google 顶层数组的专用取串：从 {@code [[[} 后逐个扫句子对，取每对第一个 JSON 字符串。
     * 处理反斜杠转义的引号、反斜杠、斜杠以及 u+四位十六进制 等转义；扫不到抛 IOException。
     * 不改 {@link Json} 的能力边界（它只支持顶层对象）。
     */
    static List<String> allTranslatedOfGoogle(String body) throws IOException {
        List<String> out = new ArrayList<>();
        int at = body.indexOf("[[[");
        if (at < 0) {
            throw new IOException("返回格式不对");
        }
        int[] pos = {at + 1}; // [[[ 的最后一个 [ 是「句子对数组」的开括号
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
            // 句子对：取第一个 JSON 字符串为译文
            pos[0]++;
            skipWhitespace(pos, body);
            if (pos[0] >= body.length() || body.charAt(pos[0]) != '"') {
                throw new IOException("返回格式不对");
            }
            int[] strPos = {pos[0]};
            String translated = readString(body, strPos);
            out.add(translated);
            pos[0] = strPos[0];
            // 跳过该句子对剩余的值，落到配对 ']' 之后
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

    /** MyMemory 的 translatedText：顶层对象，用自带 Json.parse；顺带解常见 HTML 实体。 */
    static String translatedOfMyMemory(String body) throws IOException {
        try {
            Object parsed = Json.parse(body);
            if (!(parsed instanceof Map<?, ?> root)) {
                throw new IOException("返回格式不对");
            }
            Object data = root.get("responseData");
            if (!(data instanceof Map<?, ?> dataMap)) {
                throw new IOException("返回格式不对");
            }
            Object text = dataMap.get("translatedText");
            if (!(text instanceof String s)) {
                throw new IOException("返回格式不对");
            }
            return unescapeHtml(s.trim());
        } catch (IllegalArgumentException ex) {
            throw new IOException("返回格式不对");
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

    /** 供 QA 重置桩：把 transport 与 translateStub 同时清空。 */
    public static void resetForTests() {
        transport = null;
        translateStub = null;
    }

    /** 供 QA 检查当前块数上限与超时配置（只读快照）。 */
    static String configForTests() {
        return "chunks=" + MAX_CHUNKS + ",chars=" + CHUNK_CHARS
                + ",retry=" + RETRY + ",timeout=" + TIMEOUT.toSeconds() + "s";
    }
}
