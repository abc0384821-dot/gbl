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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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

    /**
     * 判定表用的两个窗口（1.6.5 起取代旧的单一 {@code STALE}）：
     * 寿命按「最后一次活动」算，而不是按 sidecar 的 mtime 算——{@code open()} 续传成功后会把
     * sidecar 的 mtime 刷新一次，所以「8 天前创建、3 天前续过」的残片不会再被误判过期。
     */
    private static final Duration QUIET = Duration.ofMinutes(10);
    private static final Duration RESUME_HOLD = Duration.ofDays(7);

    /** 同 JVM 活跃集：open() 成功入集，commit()/discard() 的 finally 出集。sweep 命中即整组跳过。 */
    private static final Set<Path> ACTIVE = ConcurrentHashMap.newKeySet();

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
                store.activate();   // 1.6.5：入活跃集 + 刷新 sidecar mtime（续过的料不再被当过期货）
                return store;
            }
        }
        store.fresh();
        store.activate();
        return store;
    }

    /** 进入活跃集（sweep 见到绝对规范路径就整组跳过），并刷新 sidecar 的 mtime 作为「还活着」的凭据。 */
    private void activate() {
        ACTIVE.add(sidecar.toAbsolutePath().normalize());
        touchSidecar();
    }

    /** 刷新 sidecar mtime；文件不在 / 只读盘都只是尽力而为。 */
    private void touchSidecar() {
        try {
            if (Files.exists(sidecar)) {
                Files.setLastModifiedTime(sidecar, FileTime.from(Instant.now()));
            }
        } catch (IOException | RuntimeException ignore) {
            // 刷不到时间不影响续传：只是可能提前进入「可回收」候选，QUIET 窗口还有 10 分钟兜底
        }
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
        try {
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
        } finally {
            // 1.6.5：无论成败都退出活跃集，否则 sweep 会永远跳过这份残渣
            ACTIVE.remove(sidecar.toAbsolutePath().normalize());
        }
    }

    /** 取消 / 超时 / 校验失败：段与 sidecar 全删（不留 {@code *.part*}）。 */
    public void discard() {
        try {
            for (Path p : parts) {
                deleteQuietly(p);
            }
            deleteQuietly(singlePart());
            deleteQuietly(sidecar);
        } finally {
            ACTIVE.remove(sidecar.toAbsolutePath().normalize());
        }
    }

    /**
     * 启动清理（兼容旧调用点）：只扫 {@code dir} 的直接子项。
     *
     * @return 清掉的 sidecar 数
     */
    public static int sweep(Path dir) {
        return sweepTree(dir, 0).sidecars();
    }

    /**
     * 递归版清理：{@code depth>=1} 表示连 {@code root} 的直接子目录一起扫
     * （真实布局里 jar 残渣在 {@code .minecraft/versions/<id>/}，非递归永远看不到）。
     */
    public static SweepReport sweepTree(Path root, int depth) {
        return sweepTree(root, depth, Instant.now(), QUIET, RESUME_HOLD);
    }

    /**
     * 包可见、clock/窗口全注入的清理本体（单测不打桩、不 sleep）。判定表见 {@link #decide}。
     *
     * <p>幂等：同一份目录连调两次，第二次 {@code deleted} 为空。
     * 目录不存在 / 读不了 → 返回空报告，不抛。
     */
    static SweepReport sweepTree(Path root, int depth, Instant now, Duration quiet, Duration hold) {
        if (root == null || !Files.isDirectory(root)) {
            return SweepReport.empty();
        }
        List<Path> dirs = new ArrayList<>();
        collectDirs(root, Math.max(0, depth), dirs);
        List<Snapshot> snaps = new ArrayList<>();
        for (Path d : dirs) {
            snaps.addAll(scanDir(d));
        }
        List<Verdict> verdicts = decide(snaps, now, quiet, hold);
        int sidecars = 0;
        int parts = 0;
        long bytes = 0L;
        List<Path> deleted = new ArrayList<>();
        for (Verdict v : verdicts) {
            for (Path p : v.remove()) {
                if (!Files.exists(p)) {
                    continue;   // 同一 base 可能被两条结论覆盖：已删就跳过，保证幂等
                }
                long len = sizeOf(p);
                deleteQuietly(p);
                if (Files.exists(p)) {
                    continue;   // 删不掉（占用 / 只读）：不记账，下一轮还能再来一次
                }
                deleted.add(p);
                bytes += len;
                if (p.equals(v.snapshot().sidecar())) {
                    sidecars++;
                } else {
                    parts++;
                }
                ACTIVE.remove(p.toAbsolutePath().normalize());
            }
        }
        return new SweepReport(sidecars, parts, bytes, List.copyOf(deleted));
    }

    /** 一轮清理的报告：清掉多少 sidecar / 段文件、回收多少字节、具体路径（验收断言用）。 */
    public record SweepReport(int sidecars, int parts, long bytes, List<Path> deleted) {
        static SweepReport empty() {
            return new SweepReport(0, 0, 0L, List.of());
        }
    }

    /** 同一 base 下一个段文件的只读快照。 */
    record PartSnap(Path path, long size, Instant mtime) {
    }

    /** 同一 base 下全部落盘物的只读快照（读盘只发生在这里，判定是纯函数）。 */
    record Snapshot(Path dir, String base, Path sidecar, boolean targetExists, String ledger,
                    long ledgerBytes, Instant ledgerMtime, List<PartSnap> numbered,
                    Path singlePart, Instant singlePartMtime) {
    }

    /** 一条结论：命中哪条规则、要删哪些文件。 */
    record Verdict(Snapshot snapshot, String rule, List<Path> remove) {
    }

    // ------------------------------------------------------------------ 清理：读快照

    /** 把 root 与其下 depth 层子目录收进来（读了不存在的目录就算了）。 */
    private static void collectDirs(Path root, int depth, List<Path> out) {
        out.add(root);
        if (depth <= 0) {
            return;
        }
        try (var stream = Files.list(root)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                try {
                    if (Files.isDirectory(p) && !Files.isSymbolicLink(p)) {
                        collectDirs(p, depth - 1, out);
                    }
                } catch (RuntimeException ignore) {
                    // 单个子项读不了不挡住整轮
                }
            }
        } catch (IOException | RuntimeException ignore) {
            // 读不了这个目录就只保留已收集的部分
        }
    }

    /**
     * 扫一个目录，按「base」聚合出这一轮的全部候选。
     *
     * <p>推进方式：段文件按目录枚举（{@code base + ".part." + 数字}），而不是硬编码
     * {@code 0..MAX_PARTS-1}——{@code restore()} 只循环账本里的 count，账本外多出来的高序号
     * 段从此没人管，只有枚举才能把它们一起收掉；{@code base + ".part"}（{@link #singlePart()}）
     * 也在这条路上被看见，它是占空间最大的那一块。
     */
    private static List<Snapshot> scanDir(Path dir) {
        Map<String, Path> sidecars = new LinkedHashMap<>();
        Map<String, Path> singles = new LinkedHashMap<>();
        Map<String, Map<Integer, Path>> numbered = new LinkedHashMap<>();
        try (var stream = Files.list(dir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                try {
                    if (!Files.isRegularFile(p)) {
                        continue;
                    }
                    String name = p.getFileName().toString();
                    if (name.endsWith(SIDECAR_SUFFIX)) {
                        sidecars.put(name.substring(0, name.length() - SIDECAR_SUFFIX.length()), p);
                        continue;
                    }
                    if (name.endsWith(PART_SUFFIX) && name.length() > PART_SUFFIX.length()) {
                        singles.put(name.substring(0, name.length() - PART_SUFFIX.length()), p);
                        continue;
                    }
                    int at = name.lastIndexOf(PART_SUFFIX + ".");
                    if (at <= 0) {
                        continue;
                    }
                    String tail = name.substring(at + PART_SUFFIX.length() + 1);
                    if (tail.isEmpty() || !tail.chars().allMatch(Character::isDigit)) {
                        continue;   // 不是段文件（.part.json 已在上面分走；别的 .part.X 一律不碰）
                    }
                    int idx;
                    try {
                        idx = Integer.parseInt(tail);
                    } catch (NumberFormatException ex) {
                        continue;
                    }
                    numbered.computeIfAbsent(name.substring(0, at), k -> new LinkedHashMap<>()).put(idx, p);
                } catch (RuntimeException ignore) {
                    // 单个文件读不了就跳过
                }
            }
        } catch (IOException | RuntimeException ignore) {
            return List.of();   // 目录读不了 = 本轮没有候选
        }
        java.util.Set<String> bases = new java.util.LinkedHashSet<>();
        bases.addAll(sidecars.keySet());
        bases.addAll(singles.keySet());
        bases.addAll(numbered.keySet());
        List<Snapshot> out = new ArrayList<>(bases.size());
        for (String base : bases) {
            Path sidecar = sidecars.get(base);
            Path target = dir.resolve(base);
            boolean targetExists;
            try {
                targetExists = Files.exists(target) && !Files.isDirectory(target);
            } catch (RuntimeException ex) {
                targetExists = false;
            }
            long ledgerBytes = sidecar == null ? 0L : sizeOf(sidecar);
            String ledger = null;
            if (ledgerBytes > 0L) {
                try {
                    ledger = Files.readString(sidecar);
                } catch (IOException | RuntimeException ignore) {
                    ledger = null;   // 读不出来等同解析失败（R3）
                }
            }
            List<PartSnap> parts = new ArrayList<>();
            Map<Integer, Path> byIndex = numbered.get(base);
            if (byIndex != null) {
                List<Integer> keys = new ArrayList<>(byIndex.keySet());
                java.util.Collections.sort(keys);
                for (Integer k : keys) {
                    parts.add(partSnap(byIndex.get(k)));
                }
            }
            Path single = singles.get(base);
            out.add(new Snapshot(dir, base, sidecar, targetExists, ledger, ledgerBytes,
                    sidecar == null ? null : mtimeOf(sidecar), parts,
                    single, single == null ? null : mtimeOf(single)));
        }
        return out;
    }

    private static PartSnap partSnap(Path p) {
        return new PartSnap(p, sizeOf(p), mtimeOf(p));
    }

    private static Instant mtimeOf(Path p) {
        try {
            FileTime at = Files.getLastModifiedTime(p);
            return at.toInstant();
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 清理：判定（纯函数）

    /**
     * 判定表（优先级从上到下，命中即定案）。{@code last} = 这一组里 sidecar / 段 / {@code .part}
     * 的最大 mtime，「最后一次活动」的口径。
     *
     * <table>
     * <tr><th>规则</th><th>条件</th><th>结论</th></tr>
     * <tr><td>R0</td><td>sidecar 绝对规范路径 ∈ ACTIVE</td><td>活跃，跳过（整组）</td></tr>
     * <tr><td>R1</td><td>目标文件存在且不是目录</td><td>已落地，立即回收整组</td></tr>
     * <tr><td>R2</td><td>无 sidecar、有段文件，且 last &lt; now-QUIET</td><td>无账本可续，全清</td></tr>
     * <tr><td>R3</td><td>sidecar 0 字节 / 解析失败，且 last &lt; now-QUIET</td><td>账本废了，全清</td></tr>
     * <tr><td>R4</td><td>last ≥ now-QUIET</td><td>刚崩 / 可能活跃，不动</td></tr>
     * <tr><td>R5</td><td>last &lt; now-RESUME_HOLD</td><td>过期，全清</td></tr>
     * <tr><td>R6</td><td>其余</td><td>可续料，留着</td></tr>
     * </table>
     */
    static List<Verdict> decide(List<Snapshot> snaps, Instant now, Duration quiet, Duration hold) {
        List<Verdict> out = new ArrayList<>();
        Instant quietMark = now.minus(quiet);
        Instant holdMark = now.minus(hold);
        for (Snapshot s : snaps) {
            if (s.sidecar() != null
                    && ACTIVE.contains(s.sidecar().toAbsolutePath().normalize())) {
                continue;   // R0
            }
            Instant last = latest(s);
            if (s.targetExists()) {
                out.add(new Verdict(s, "R1/target-exists", wholeGroup(s)));   // R1
                continue;
            }
            if (s.sidecar() == null) {
                if (!s.numbered().isEmpty() || s.singlePart() != null) {
                    if (expired(last, quietMark)) {
                        out.add(new Verdict(s, "R2/orphan-parts", partFiles(s)));   // R2
                    }
                }
                continue;
            }
            Map<String, Object> ledger = parseLedger(s.ledger());
            if (s.ledgerBytes() == 0L || ledger == null) {
                if (expired(last, quietMark)) {
                    out.add(new Verdict(s, "R3/broken-ledger", wholeGroup(s)));   // R3
                }
                continue;
            }
            if (!expired(last, quietMark)) {
                continue;   // R4：静默窗口内，可能是活跃下载
            }
            if (expired(last, holdMark)) {
                out.add(new Verdict(s, "R5/expired", wholeGroup(s)));   // R5
            }
            // R6：账本可解析、10 分钟内没人动、但还没到 7 天 → 留着续
        }
        return out;
    }

    /** 这一组最后活动时间；完全没有时间信息给 null（按「不知道」保守处理）。 */
    private static Instant latest(Snapshot s) {
        Instant last = s.ledgerMtime();
        if (s.singlePartMtime() != null && (last == null || s.singlePartMtime().isAfter(last))) {
            last = s.singlePartMtime();
        }
        for (PartSnap p : s.numbered()) {
            if (p.mtime() != null && (last == null || p.mtime().isAfter(last))) {
                last = p.mtime();
            }
        }
        return last;
    }

    /** 时间未知（null）一律判「没过期」：宁可留着也不误删。 */
    private static boolean expired(Instant last, Instant mark) {
        return last != null && last.isBefore(mark);
    }

    /** sidecar + {@code base+".part"} + 所有 {@code base+".part.N"}。 */
    private static List<Path> wholeGroup(Snapshot s) {
        List<Path> all = new ArrayList<>();
        if (s.sidecar() != null) {
            all.add(s.sidecar());
        }
        all.addAll(partFiles(s));
        return all;
    }

    /** {@code base+".part"} + 所有 {@code base+".part.N"}（不含 sidecar）。 */
    private static List<Path> partFiles(Snapshot s) {
        List<Path> all = new ArrayList<>();
        if (s.singlePart() != null) {
            all.add(s.singlePart());
        }
        for (PartSnap p : s.numbered()) {
            all.add(p.path());
        }
        return all;
    }

    private static Map<String, Object> parseLedger(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            Object parsed = Json.parse(text);
            if (!(parsed instanceof Map<?, ?> map)) {
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        } catch (RuntimeException ex) {
            return null;
        }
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
