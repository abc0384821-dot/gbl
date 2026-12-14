package com.mclauncher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 校验台账（1.6 T5）：把「这个文件上次是<b>真的</b>验过且通过了」这件事落盘，
 * 让下一次启动不必再读一遍盘算 SHA-1。
 *
 * <p><b>为什么要有这张表。</b>1.5.9 的启动里，「文件在 + size 与官方一致」就放行，
 * 但那个结论只活在<b>本进程内存</b>里（{@code LibFetcher.VERIFIED}）。启动器一关，
 * 结论全丢；下次起来凡是没有权威 size 的库（老版本一堆）、以及异常退出后的整轮
 * 全量校验，都得把几十万个文件重读一遍。实测 462.9 MB 在 NVMe 上是 0.88 秒，
 * 机械盘 5–10 秒——这段时间用户就盯着「正在核对本地依赖库…」干等。
 *
 * <p><b>口径（这一点必须写死，否则这张表会变成「把坏文件永久放行」的帮凶）：</b>
 * 台账里**只在真正算出 SHA-1 并比对通过**时写一条记录——也就是两种情况：
 * 「下载完成即验」（{@code LibFetcher.writeWinner} / {@code AssetEngine} 落盘后）
 * 和「全量校验通过」（{@code forceFull}）。<b>单纯因为 size 对得上而放行的文件，
 * 绝不写台账</b>——否则一次按 size 猜的放行会被永久继承下来，
 * 一个大小恰好对得上的坏文件就再也抓不到了。
 *
 * <p><b>键值。</b>键是文件的绝对规范路径，值是 {@code size:mtime:sha1}。
 * 三样都对得上才算「还是那个文件」：size 挡住半截 / 0 字节，mtime 挡住被外部替换，
 * sha1 挡住同路径不同版本（v0.5 的 jtracy 1.0.37 就吃过这一口）。
 *
 * <p><b>损坏隔离单（{@code verify-bad.txt}）。</b>后台全量补校发现坏文件时，
 * 除了把它从台账里删掉，还会往这张单里记一行。<b>为什么需要它：</b>启动时按 size
 * 快速放行，如果坏文件的 size 恰好是对的，下一次启动仍旧放行、永远修不掉；
 * 隔离单让 {@code verifyExisting} 直接判坏、走正常重下流程，闭环才算闭上。
 * 文件重新下载并验过之后，这一行会被删掉。
 *
 * <p><b>失败一律安静。</b>台账是纯优化：读写失败、目录只读、磁盘满，都只让「下次多算一遍
 * SHA-1」，<b>绝不允许因为台账坏了而阻断启动</b>。
 */
public final class VerifyLedger {

    /** 台账文件名（落在 {@code ~/.gbl/} 下，与异常退出标志同目录）。 */
    private static final String LEDGER_NAME = "verify-ledger.json";
    /** 损坏隔离单文件名。 */
    private static final String BAD_NAME = "verify-bad.txt";
    /** 条目上限：超了按插入顺序丢最老的（{@link LinkedHashMap} 保序），防止无限膨胀。 */
    private static final int MAX_ENTRIES = 60000;
    /** 落盘防抖：下载过程里几千次 {@link #record} 不能每次都写盘。 */
    private static final long FLUSH_DELAY_MS = 1500L;

    private static final AtomicLong SHA1_CALLS = new AtomicLong();
    private static final Map<String, String> ENTRIES = new ConcurrentHashMap<>();
    private static final Map<String, String> BAD = new ConcurrentHashMap<>();
    private static final Object IO_LOCK = new Object();
    private static final AtomicBoolean DIRTY = new AtomicBoolean();
    private static volatile boolean loaded;
    private static volatile boolean flusherStarted;

    private VerifyLedger() {
        // 静态工具类
    }

    // ------------------------------------------------------------------ 对外：查询与登记

    /**
     * 台账里记着「这个文件验过且没变」吗？
     *
     * @param sha1 调用方知道的期望 sha1，可空；非空时必须与台账一致
     */
    public static boolean trusted(Path file, long size, long mtime, String sha1) {
        if (file == null || size <= 0L) {
            return false;
        }
        load();
        String got = ENTRIES.get(key(file));
        if (got == null) {
            return false;
        }
        String[] parts = got.split(":", 3);
        if (parts.length < 3) {
            return false;
        }
        try {
            if (Long.parseLong(parts[0]) != size || Long.parseLong(parts[1]) != mtime) {
                return false;
            }
        } catch (NumberFormatException ex) {
            return false;
        }
        String had = parts[2];
        String want = sha1 == null ? "" : sha1.trim().toLowerCase(java.util.Locale.ROOT);
        // 只在两边都有值时比对：台账里空着（下载时元数据没给 sha1）不算「换了文件」
        return want.isEmpty() || had.isEmpty() || want.equalsIgnoreCase(had);
    }

    /** 登记一个<b>刚刚真的验过</b>的文件（下载完成 / 全量校验通过时调用）。 */
    public static void record(Path file, String sha1) {
        if (file == null) {
            return;
        }
        try {
            long size = Files.size(file);
            if (size <= 0L) {
                return;
            }
            long mtime = Files.getLastModifiedTime(file).toMillis();
            record(file, size, mtime, sha1);
        } catch (IOException | RuntimeException ignored) {
            // 台账记不上只是下次多算一遍 sha1，不影响任何正确性
        }
    }

    /** 已知 size/mtime 的登记版本（调用方刚 stat 过，省一次系统调用）。 */
    public static void record(Path file, long size, long mtime, String sha1) {
        if (file == null || size <= 0L) {
            return;
        }
        load();
        String want = sha1 == null ? "" : sha1.trim().toLowerCase(java.util.Locale.ROOT);
        ENTRIES.put(key(file), size + ":" + mtime + ":" + want);
        clearQuarantine(file);
        trimIfNeeded();
        markDirty();
    }

    /** 把文件从台账里划掉（文件坏了 / 要重下时调用）。 */
    public static void forget(Path file) {
        if (file == null) {
            return;
        }
        load();
        if (ENTRIES.remove(key(file)) != null) {
            markDirty();
        }
    }

    // ------------------------------------------------------------------ 对外：损坏隔离单

    /** 这个文件被后台全量补校判过坏吗？ */
    public static boolean quarantineHit(Path file) {
        if (file == null) {
            return false;
        }
        load();
        return BAD.containsKey(key(file));
    }

    /** 隔离原因（一行、已压平），据此给用户一句人话。 */
    public static String quarantineReason(Path file) {
        if (file == null) {
            return "";
        }
        load();
        String why = BAD.get(key(file));
        return why == null ? "" : why;
    }

    /** 记一条损坏隔离（同时把它从台账里划掉）。 */
    public static void quarantine(Path file, String reason) {
        if (file == null) {
            return;
        }
        load();
        forget(file);
        String why = reason == null || reason.isBlank() ? "sha1 对不上" : reason.replace('\n', ' ');
        BAD.put(key(file), why);
        markDirty();
    }

    /** 重新下好并验过之后取消隔离。 */
    public static void clearQuarantine(Path file) {
        if (file == null) {
            return;
        }
        load();
        if (BAD.remove(key(file)) != null) {
            markDirty();
        }
    }

    /** 当前隔离单里的文件路径（后台补校 / 诊断用）。 */
    public static List<String> quarantined() {
        load();
        return List.copyOf(new LinkedHashSet<>(BAD.keySet()));
    }

    // ------------------------------------------------------------------ 对外：sha1 计数与统计

    /**
     * 记一次 SHA-1 计算。<b>启动门禁的直接证据：</b>
     * 「启动 sha1 次数=0」这条就靠它数——所有入口（{@code LibFetcher} / {@code AssetFetcher} /
     * {@code AssetEngine} / {@code FileFetch}）在真正开始算哈希前都会打一笔。
     */
    public static void noteSha1() {
        SHA1_CALLS.incrementAndGet();
    }

    /** 本进程一共算了几次 SHA-1。 */
    public static long sha1Count() {
        return SHA1_CALLS.get();
    }

    /** 归零计数（门禁测量用：准备阶段开始前调用）。 */
    public static void resetSha1Count() {
        SHA1_CALLS.set(0L);
    }

    /** 台账里现在有多少条。 */
    public static int tracked() {
        load();
        return ENTRIES.size();
    }

    /** 台账里记着 {@code path} 这个绝对路径吗（单测 / 诊断用）。 */
    public static boolean containsKey(Path file) {
        load();
        return file != null && ENTRIES.containsKey(key(file));
    }

    // ------------------------------------------------------------------ 落盘

    /** 台账目录：默认 {@code ~/.gbl}；单测用 {@code -Dgbl.ledger.dir=<tmp>} 换掉。 */
    public static Path dir() {
        String over = System.getProperty("gbl.ledger.dir");
        if (over != null && !over.isBlank()) {
            return Paths.get(over);
        }
        return Paths.get(System.getProperty("user.home"), ".gbl");
    }

    /** 台账文件路径。 */
    public static Path file() {
        return dir().resolve(LEDGER_NAME);
    }

    /** 损坏隔离单路径。 */
    public static Path badFile() {
        return dir().resolve(BAD_NAME);
    }

    /** 立即把台账写盘（原子：先写 .tmp 再 move）。失败只打一行，绝不外抛。 */
    public static void flush() {
        synchronized (IO_LOCK) {
            if (!DIRTY.get() && Files.isRegularFile(file())) {
                return;
            }
            Path target = file();
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            try {
                Files.createDirectories(target.getParent());
                StringBuilder sb = new StringBuilder(64 * 1024);
                sb.append("{\"v\":1,\"files\":{");
                boolean first = true;
                for (Map.Entry<String, String> e : ENTRIES.entrySet()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    sb.append(esc(e.getKey())).append(':').append(esc(e.getValue()));
                }
                sb.append("}}");
                Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                writeBadFile();
                DIRTY.set(false);
            } catch (IOException | RuntimeException ex) {
                System.err.println("[verify] 台账写盘失败（不影响启动）: " + ex);
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 残留 tmp 下次覆盖
                }
            }
        }
    }

    /** 清空内存状态（单测用；不影响磁盘）。 */
    public static void reset() {
        ENTRIES.clear();
        BAD.clear();
        loaded = false;
        DIRTY.set(false);
        SHA1_CALLS.set(0L);
    }

    // ------------------------------------------------------------------ 内部

    /** 首次访问时读盘。坏文件 / 读失败一律当空表——它只是优化。 */
    private static void load() {
        if (loaded) {
            return;
        }
        synchronized (IO_LOCK) {
            if (loaded) {
                return;
            }
            loaded = true;
            readLedger();
            readBadFile();
            startFlusher();
        }
    }

    private static void readLedger() {
        Path f = file();
        if (!Files.isRegularFile(f)) {
            return;
        }
        try {
            Object parsed = Json.parse(Files.readString(f, StandardCharsets.UTF_8));
            if (parsed instanceof Map<?, ?> root && root.get("files") instanceof Map<?, ?> files) {
                for (Map.Entry<?, ?> e : files.entrySet()) {
                    if (e.getKey() instanceof String k && e.getValue() instanceof String v) {
                        ENTRIES.put(k, v);
                    }
                }
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("[verify] 台账读不了，当空表: " + ex);
            ENTRIES.clear();
        }
    }

    private static void readBadFile() {
        Path f = badFile();
        if (!Files.isRegularFile(f)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                int tab = line.indexOf('\t');
                if (line.isBlank()) {
                    continue;
                }
                if (tab < 0) {
                    BAD.put(line.trim(), "上次全量校验判定损坏");
                } else {
                    BAD.put(line.substring(0, tab).trim(), line.substring(tab + 1).trim());
                }
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("[verify] 隔离单读不了，当空表: " + ex);
            BAD.clear();
        }
    }

    private static void writeBadFile() throws IOException {
        Path f = badFile();
        if (BAD.isEmpty()) {
            Files.deleteIfExists(f);
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : BAD.entrySet()) {
            sb.append(e.getKey()).append('\t').append(e.getValue().replace('\n', ' ')).append('\n');
        }
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void markDirty() {
        DIRTY.set(true);
        startFlusher();
    }

    /** 防抖落盘线程：daemon，2 秒看一下有没有脏数据。 */
    private static void startFlusher() {
        if (flusherStarted) {
            return;
        }
        synchronized (IO_LOCK) {
            if (flusherStarted) {
                return;
            }
            flusherStarted = true;
            Thread t = new Thread(() -> {
                while (true) {
                    try {
                        Thread.sleep(FLUSH_DELAY_MS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        flush();
                        return;
                    }
                    if (DIRTY.get()) {
                        flush();
                    }
                }
            }, "gbl-verify-ledger");
            t.setDaemon(true);
            t.start();
            Runtime.getRuntime().addShutdownHook(new Thread(VerifyLedger::flush,
                    "gbl-verify-ledger-flush"));
        }
    }

    /** 条目超上限时丢掉最早的那批（{@link LinkedHashMap} 保插入序）。 */
    private static void trimIfNeeded() {
        int size = ENTRIES.size();
        if (size <= MAX_ENTRIES) {
            return;
        }
        synchronized (IO_LOCK) {
            int drop = ENTRIES.size() - MAX_ENTRIES;
            if (drop <= 0) {
                return;
            }
            Map<String, String> kept = new LinkedHashMap<>(Math.max(16, ENTRIES.size()));
            kept.putAll(ENTRIES);
            java.util.Iterator<String> it = kept.keySet().iterator();
            while (drop-- > 0 && it.hasNext()) {
                it.next();
                it.remove();
            }
            ENTRIES.clear();
            ENTRIES.putAll(kept);
        }
    }

    /** 键 = 绝对规范路径（同一个文件从 libraries 与 assets 两侧看到的是同一个键）。 */
    private static String key(Path file) {
        return file.toAbsolutePath().normalize().toString();
    }

    private static String esc(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 2);
        sb.append('"');
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
