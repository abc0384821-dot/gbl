package com.mclauncher.turbo;

import com.mclauncher.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 段级断点续传的落盘契约（1.6 T4）。
 *
 * <p><b>为什么不是「一个 .part 写到底」：</b>0.9.x 的 {@code .part} 是按绝对偏移随机写的，
 * 一个文件里分不出「第 3 段到 47%」这种信息，崩了只能整份重下。这里改成
 * <b>一段一个文件</b>（{@code <t>.part.0 .. <t>.part.N-1}）：谁写完了谁的 size 就是证据，
 * 恢复时按 size 续 {@code Range}，不需要记任何偏移表。
 *
 * <p><b>sidecar 是唯一的真相</b>（{@code <t>.part.json}）：
 * {@code {"v":1,"size","parts","mode":"range|single","url","etag","lastModified","sha1","startedAt"}}。
 * 恢复前必须三项全对才敢续：①目标文件不存在 ②每段 size ≤ 段长 ③服务端
 * {@code Range: bytes=0-0} 回 206 且 ETag/Last-Modified 与 sidecar 一致（没有 ETag 时比 Content-Length）。
 * 任一不满足 → {@link #discard()} 全清重来。<b>宁可重下，也不拼出一份错的 jar。</b>
 *
 * <p><b>提交顺序</b>：合并 → 校 sha → {@code Files.move} 到目标 → 删 {@code part.*} → <b>最后</b>删 sidecar。
 * 崩在任何一步都无害：目标已在 = 下次 sweep 把 sidecar 当孤儿清掉；目标不在 = 按 part 续。
 */
public final class SegmentStore {

    /** 段数上限（N ∈ [0,7]，与 {@link TurboConfig#SEGMENT_PARTS} 对齐）。 */
    public static final int MAX_PARTS = 8;

    private static final String PART_SUFFIX = ".part";
    private static final String SIDECAR_SUFFIX = ".part.json";
    private static final int FORMAT = 1;

    /** 超过这个时长的 sidecar 视为孤儿（7 天没人动过）。 */
    private static final Duration STALE = Duration.ofDays(7);

    private final Path target;
    private final Path sidecar;
    private final Path[] parts;
    private final long size;
    private final int count;
    private final long[] starts;
    private final long[] ends;
    private String url;
    private String etag;
    private String lastModified;
    private String sha1;
    private String mode;

    private SegmentStore(Path target, long size, int count, String mode) {
        this.target = target;
        this.size = Math.max(0, size);
        this.count = Math.max(1, Math.min(MAX_PARTS, count));
        this.mode = mode;
        this.sidecar = target.resolveSibling(target.getFileName() + SIDECAR_SUFFIX);
        this.parts = new Path[this.count];
        this.starts = new long[this.count];
        this.ends = new long[this.count];
        for (int i = 0; i < this.count; i++) {
            parts[i] = target.resolveSibling(target.getFileName() + PART_SUFFIX + "." + i);
            starts[i] = this.size * i / this.count;
            ends[i] = this.size * (i + 1) / this.count - 1;   // 末段兜余
        }
    }

    /**
     * 规划（或恢复）一次分段下载。
     *
     * @param url       资源地址（写进 sidecar，恢复时比对，防止同名的两个 URL 串台）
     * @param target    最终文件
     * @param size      总长度（服务端给的，必须 >0）
     * @param count     期望段数（≤ {@link #MAX_PARTS}）
     * @param sha1      期望 SHA-1（小写 hex，可为空）。记进 sidecar，作为「同一份文件」的第二种凭据
     * @param validator 服务端校验器（ETag / Last-Modified / Content-Length）；{@code null} =
     *                  本次没拿到 ETag，此时只能靠 {@code sha1} 判可否续——两者都空就不复用残片
     */
    public static SegmentStore open(String url, Path target, long size, int count,
                                    String sha1, Validator validator) throws IOException {
        SegmentStore store = new SegmentStore(target, size, count, "range");
        store.url = url;
        store.sha1 = sha1 == null ? "" : sha1.toLowerCase(Locale.ROOT);
        if (validator != null) {
            store.etag = validator.etag();
            store.lastModified = validator.lastModified();
        }
        // 「有凭据才敢续」：ETag/Last-Modified 与 sha1 至少有一个，用来判「磁盘上那半份还是不是
        // 这个文件的」。一个都没有就当作没残片（{@link #fresh()} 会清干净），宁可重下也不拼错文件。
        if (!blank(store.etag) || !blank(store.lastModified) || !blank(store.sha1)) {
            if (store.restore()) {
                return store;
            }
        }
        store.fresh();
        return store;
    }

    /** 服务端给出的复用凭据。 */
    public record Validator(String etag, String lastModified, long size) {
    }

    // ------------------------------------------------------------------ 状态

    /** 段数。 */
    public int parts() {
        return count;
    }

    /** 总长度。 */
    public long size() {
        return size;
    }

    /** 本段起始偏移。 */
    public long start(int i) {
        return starts[i];
    }

    /** 本段结束偏移（含）。 */
    public long end(int i) {
        return ends[i];
    }

    /** 本段已有字节数（没有文件 = 0）。 */
    public long have(int i) {
        return sizeOf(parts[i]);
    }

    /** 本段缺少的字节数。 */
    public long missing(int i) {
        return Math.max(0, (ends[i] - starts[i] + 1) - have(i));
    }

    /** 本段落盘文件。 */
    public Path part(int i) {
        return parts[i];
    }

    /** 整文件模式的落盘文件（服务端回 200 时用）。 */
    public Path singlePart() {
        return target.resolveSibling(target.getFileName() + PART_SUFFIX);
    }

    /** 当前模式：range / single。 */
    public String mode() {
        return mode;
    }

    /** 全部段是否都写满了。 */
    public boolean complete() {
        for (int i = 0; i < count; i++) {
            if (have(i) < ends[i] - starts[i] + 1) {
                return false;
            }
        }
        return true;
    }

    /** 已有字节数（诊断 / 验收用）。 */
    public long bytesHave() {
        long sum = 0;
        for (int i = 0; i < count; i++) {
            sum += have(i);
        }
        return sum;
    }

    /** sidecar 路径（诊断用）。 */
    public Path sidecar() {
        return sidecar;
    }

    /** 写入一段的追加流（调用方按 {@link #missing(int)} 续传，写完关流即落盘）。 */
    public OutputStream append(int i) throws IOException {
        Path file = parts[i];
        Files.createDirectories(file.toAbsolutePath().getParent());
        long have = have(i);
        if (have == 0L) {
            Files.deleteIfExists(file);   // 0 字节的残片没有信息量，直接重开
        }
        return Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** 服务端回 200（不支持 Range）：退化成整文件单流，删掉所有段残片。 */
    public void markSingle() throws IOException {
        mode = "single";
        for (Path p : parts) {
            Files.deleteIfExists(p);
        }
        writeSidecar();
    }

    // ------------------------------------------------------------------ 提交 / 丢弃

    /**
     * 合并 → 校验 → 原子改名 → 删段 → 最后删 sidecar。
     *
     * @return 校验通过为 true；不通过时已 {@link #discard()}，调用方可以整份重下
     */
    public boolean commit(String sha1, String sha512) throws IOException {
        Path merged;
        if ("single".equals(mode)) {
            merged = singlePart();   // 已经是整文件，不需要合并
        } else {
            merged = singlePart();
            Files.deleteIfExists(merged);
            try (OutputStream out = Files.newOutputStream(merged, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] buf = new byte[64 * 1024];
                for (int i = 0; i < count; i++) {
                    try (InputStream in = Files.newInputStream(parts[i])) {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                        }
                    }
                }
            }
        }
        if (!digestMatches(merged, sha1, sha512)) {
            discard();
            return false;
        }
        Files.move(merged, target, StandardCopyOption.REPLACE_EXISTING);
        for (Path p : parts) {
            Files.deleteIfExists(p);
        }
        Files.deleteIfExists(sidecar);   // 最后删：前面任何一步崩掉都还能恢复/清理
        return true;
    }

    /** 取消 / 超时 / 校验失败：段与 sidecar 全删（不留 {@code *.part*}）。 */
    public void discard() {
        for (Path p : parts) {
            deleteQuietly(p);
        }
        deleteQuietly(singlePart());
        deleteQuietly(sidecar);
    }

    /**
     * 启动清理：目标已存在却留 sidecar（上次崩在 move 之后）→ 删；sidecar 超过 7 天 → 删。
     *
     * @return 清掉的 sidecar 数
     */
    public static int sweep(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return 0;
        }
        int cleaned = 0;
        try (var stream = Files.list(dir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                String name = p.getFileName().toString();
                if (!name.endsWith(SIDECAR_SUFFIX)) {
                    continue;
                }
                try {
                    String base = name.substring(0, name.length() - SIDECAR_SUFFIX.length());
                    boolean moved = Files.exists(p.resolveSibling(base));
                    boolean stale = false;
                    try {
                        FileTime at = Files.getLastModifiedTime(p);
                        stale = at.toInstant().isBefore(Instant.now().minus(STALE));
                    } catch (IOException ignore) {
                        // 读不到时间就按「不陈旧」处理，宁可留着也不误删
                    }
                    if (moved || stale) {
                        deleteQuietly(p);
                        for (int i = 0; i < MAX_PARTS; i++) {
                            deleteQuietly(p.resolveSibling(base + PART_SUFFIX + "." + i));
                        }
                        cleaned++;
                    }
                } catch (RuntimeException ignore) {
                    // 单个 sidecar 坏掉不能挡住整轮清理
                }
            }
        } catch (IOException ignore) {
            // 目录读不了就算了，清理是尽力而为
        }
        return cleaned;
    }

    // ------------------------------------------------------------------ 内部

    /** 从 sidecar 恢复；任一条不满足就返回 false（调用方走 {@link #fresh()}）。 */
    private boolean restore() throws IOException {
        if (!Files.exists(sidecar) || Files.exists(target)) {
            return false;
        }
        Object parsed;
        try {
            parsed = Json.parse(Files.readString(sidecar));
        } catch (RuntimeException | IOException ex) {
            return false;   // sidecar 坏了：当没有
        }
        if (!(parsed instanceof Map<?, ?> map)) {
            return false;
        }
        if (intOf(map.get("v")) != FORMAT || longOf(map.get("size")) != size
                || intOf(map.get("parts")) != count || !"range".equals(map.get("mode"))) {
            return false;
        }
        if (!String.valueOf(url).equals(map.get("url"))) {
            return false;   // 同名不同源：绝不混着续
        }
        // 凭据比对只在「两边都有值」时进行：sidecar 里空着 = 当初没拿到（例如竞速胜出源不带 ETag），
        // 那就靠 sha1 兜底，不能因为「现在有、当初没有」就判成不同文件——否则残片永远续不上。
        String hadEtag = String.valueOf(map.get("etag"));
        if (!blank(etag) && !blank(hadEtag) && !etag.equals(hadEtag)) {
            return false;
        }
        String hadLm = String.valueOf(map.get("lastModified"));
        if (!blank(lastModified) && !blank(hadLm) && !lastModified.equals(hadLm)) {
            return false;
        }
        // sha1 是第二种「同一份文件」凭据：两边都有值时必须一致（文件被换过就整份重下）。
        if (!blank(sha1) && !sha1.equals(String.valueOf(map.get("sha1")))) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            long len = ends[i] - starts[i] + 1;
            if (have(i) > len) {
                return false;   // 段比该有的大：文件被别的任务写过
            }
        }
        return true;
    }

    /** 全新开始：清掉旧残片，写 sidecar（先写 sidecar 再写段，崩了也有账可查）。 */
    private void fresh() throws IOException {
        for (Path p : parts) {
            deleteQuietly(p);
        }
        deleteQuietly(singlePart());
        mode = "range";
        writeSidecar();
    }

    private void writeSidecar() throws IOException {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("v", FORMAT);
        map.put("size", size);
        map.put("parts", count);
        map.put("mode", mode);
        map.put("url", url == null ? "" : url);
        map.put("etag", etag == null ? "" : etag);
        map.put("lastModified", lastModified == null ? "" : lastModified);
        map.put("sha1", sha1 == null ? "" : sha1);
        map.put("startedAt", Instant.now().toString());
        Files.createDirectories(sidecar.toAbsolutePath().getParent());
        Files.writeString(sidecar, Json.write(map), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static boolean digestMatches(Path file, String sha1, String sha512) throws IOException {
        String want = !blank(sha512) ? sha512.toLowerCase(Locale.ROOT)
                : (!blank(sha1) ? sha1.toLowerCase(Locale.ROOT) : null);
        if (want == null) {
            return true;   // 没给哈希就只能信长度
        }
        String algorithm = want.length() == 128 ? "SHA-512" : "SHA-1";
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance(algorithm);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) {
                sb.append(String.format("%02x", b));
            }
            return want.equals(sb.toString());
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IOException("JVM 不支持 " + algorithm, ex);
        }
    }

    private static long sizeOf(Path p) {
        try {
            return Files.exists(p) ? Files.size(p) : 0L;
        } catch (IOException ex) {
            return 0L;
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static int intOf(Object o) {
        return o instanceof Number n ? n.intValue() : -1;
    }

    private static long longOf(Object o) {
        return o instanceof Number n ? n.longValue() : -1L;
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignore) {
            // 删不掉也不该让调用方失败
        }
    }

    /** 段文件列表（诊断 / 验收断言「零残留」用）。 */
    public List<Path> partFiles() {
        List<Path> list = new ArrayList<>(count);
        for (Path p : parts) {
            list.add(p);
        }
        return list;
    }
}
