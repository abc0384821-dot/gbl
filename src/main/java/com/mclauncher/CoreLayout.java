package com.mclauncher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 1.6：把随包带的大件收进 {@code GBL/core/}。
 *
 * <p><b>能收什么、不能收什么（实测出来的硬约束，不是偏好）：</b>
 * jpackage 生成的 {@code GBL.exe} 把 {@code ..\app} 与 {@code ..\runtime} 写死成
 * 「相对 exe 的这两个兄弟目录」，{@code GBL.cfg} 用 {@code $APPDIR} 找 jar，
 * <b>代码层挪不动</b>。能收的是另外两个：{@code engines/}（本仓读取）与 {@code jre/}（本仓探测）。
 * 收拢后磁盘上是
 * <pre>
 *   GBL/GBL.exe   app/   runtime/   core/{engines,jre}
 * </pre>
 *
 * <p><b>迁移铁律：</b>
 * <ol>
 *   <li><b>只搬不删</b>：同卷 {@code ATOMIC_MOVE} 是原子改名；跨卷退「复制 + 逐文件 size 校验」，
 *       源原样保留，30 天后才由 {@code core/.keep-until} 到期履约删除源。</li>
 *   <li><b>不阻塞启动</b>：{@link #migrateAsync()} 只在守护线程 {@code gbl-core-migrate} 里干活，
 *       调用方立刻返回；读取侧同时保留老路径兜底。</li>
 *   <li><b>幂等 + 失败重试</b>：目标非空就跳过；任何一步失败只记 {@code skipped:<原因>}，
 *       不抛异常，不写完成标记，下次启动重来。</li>
 * </ol>
 */
public final class CoreLayout {

    private static final String CORE = "core";
    private static final String MIGRATED = ".migrated";
    private static final String KEEP_UNTIL = ".keep-until";
    private static final int KEEP_DAYS = 30;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String[] ITEMS = {"engines", "jre"};

    /** {@code idle|running|done|skipped:<原因>}，只供状态展示 / 自测，不参与控制流。 */
    private static volatile String state = "idle";
    /** 已经对哪个便携根跑过迁移（进程内只跑一次；测试换根时允许重跑）。 */
    private static Path startedRoot;

    private CoreLayout() {
    }

    public static Path coreDir() {
        return Platform.appDir().resolve(CORE);
    }

    /** 新布局引擎目录 {@code core/engines}（不存在也返回它，由调用方决定要不要回退老路径）。 */
    public static Path enginesDir() {
        return coreDir().resolve("engines");
    }

    /** 新布局随包 JRE 目录 {@code core/jre}。 */
    public static Path jreDir() {
        return coreDir().resolve("jre");
    }

    /** 老布局引擎目录 {@code GBL/engines}（迁移失败 / 尚未迁移时读取侧兜底）。 */
    public static Path legacyEnginesDir() {
        return Platform.appDir().resolve("engines");
    }

    /** 老布局随包 JRE 目录 {@code GBL/jre}。 */
    public static Path legacyJreDir() {
        return Platform.appDir().resolve("jre");
    }

    /** 最近一次迁移状态：{@code idle|running|done|skipped:<原因>}。 */
    public static String state() {
        return state;
    }

    /**
     * 起一个守护线程做迁移，<b>立刻返回</b>：不 join、不等待、不抛异常。
     * 进程内同一个便携根只跑一次；父线程死了也不会拖住退出（daemon）。
     */
    public static synchronized void migrateAsync() {
        Path root;
        try {
            root = Platform.appDir();
        } catch (RuntimeException ex) {
            state = "skipped:app-root:" + brief(ex);
            return;
        }
        if (root.equals(startedRoot)) {
            return;
        }
        startedRoot = root;
        state = "running";
        Thread worker = new Thread(() -> migrateNow(root), "gbl-core-migrate");
        worker.setDaemon(true);
        try {
            worker.start();
        } catch (RuntimeException ex) {
            state = "skipped:thread:" + brief(ex);
        }
    }

    // ------------------------------------------------------------------ 迁移主体

    private static void migrateNow(Path root) {
        try {
            Path core = root.resolve(CORE);
            Files.createDirectories(core);
            pruneExpiredKeeps(root, core);

            boolean hasLegacy = false;
            for (String name : ITEMS) {
                if (isNonEmptyDir(root.resolve(name))) {
                    hasLegacy = true;
                }
            }
            if (!hasLegacy && Files.isRegularFile(core.resolve(MIGRATED))) {
                state = "done";   // 老包搬迁早已完成，别每个进程都去敲磁盘
                return;
            }

            List<String> results = new ArrayList<>();
            List<String> failures = new ArrayList<>();
            Map<String, Long> keep = new LinkedHashMap<>();
            for (String name : ITEMS) {
                Path src = root.resolve(name);
                Path dst = core.resolve(name);
                if (!isNonEmptyDir(src)) {
                    results.add(name + "=absent");
                    continue;
                }
                if (isNonEmptyDir(dst)) {
                    results.add(name + "=kept-existing");   // 幂等：目标非空就不覆盖、不合并
                    continue;
                }
                if (Files.exists(dst)) {
                    // 目标是个空壳目录：原子改名落不下去，先摘掉这个空壳（没有数据）
                    try {
                        Files.delete(dst);
                    } catch (IOException | RuntimeException ignored) {
                        // 摘不掉就走复制分支，失败也只记状态
                    }
                }
                String result = moveItem(src, dst);
                results.add(name + "=" + result);
                if (result.startsWith("failed")) {
                    failures.add(name + ":" + result.substring("failed".length()));
                } else if ("copied-keep".equals(result)) {
                    keep.put(name, System.currentTimeMillis() + KEEP_DAYS * 24L * 3600L * 1000L);
                }
            }

            if (!keep.isEmpty()) {
                writePairs(core.resolve(KEEP_UNTIL), keep, "# 下面这些源目录是跨卷复制后保留的原件，到期且目标完整才删源");
            }
            if (failures.isEmpty()) {
                writeMigrated(core, results);
                state = "done";
            } else {
                // 不写 .migrated：下次启动继续重试，读数侧永远有老路径兜底
                state = "skipped:" + String.join(",", failures);
                System.err.println("[corelayout] 迁移未完成（不影响启动，下次重试）: " + failures);
            }
        } catch (IOException | RuntimeException ex) {
            state = "skipped:" + brief(ex);
            System.err.println("[corelayout] 迁移异常（不影响启动，读取侧退回老路径）: " + ex);
        }
    }

    /**
     * 搬一个一级目录进 {@code core/}。
     *
     * @return {@code moved}（同卷原子改名）/ {@code copied-keep}（跨卷复制成功、源保留）/
     *         {@code failed:原因}
     */
    private static String moveItem(Path src, Path dst) {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
            System.out.println("[corelayout] " + src.getFileName() + " → core/" + src.getFileName() + "（原子改名）");
            return "moved";
        } catch (IOException | RuntimeException atomicFailed) {
            // 跨卷 / 文件系统不支持原子改名 / 被占用：复制到暂存目录，校验通过后再原子落到目标。
            // 全程不动源，校验不过就返回失败（暂存留着，不删任何东西）。
            Path staging = dst.getParent().resolve("." + dst.getFileName() + ".incoming-"
                    + TS.format(LocalDateTime.now()).replace("-", "").replace(" ", "").replace(":", ""));
            try {
                copyTree(src, staging);
                if (!sameShape(src, staging)) {
                    return "failed:copy-size-mismatch";
                }
                Files.move(staging, dst, StandardCopyOption.ATOMIC_MOVE);
                System.out.println("[corelayout] " + src.getFileName() + " 无法改名，已复制到 core/"
                        + src.getFileName() + " 并保留原件: " + brief(atomicFailed));
                return "copied-keep";
            } catch (IOException | RuntimeException copyFailed) {
                return "failed:" + brief(copyFailed).replace(',', ';');
            }
        }
    }

    /** 递归复制（不删源）。 */
    private static void copyTree(Path from, Path to) throws IOException {
        try (var walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** 逐文件比对文件名集合与 size：任意一个不齐 / 不一致都算失败。 */
    private static boolean sameShape(Path a, Path b) throws IOException {
        List<Path> files;
        try (var walk = Files.walk(a)) {
            files = walk.filter(Files::isRegularFile).toList();
        }
        for (Path p : files) {
            Path counterpart = b.resolve(a.relativize(p).toString());
            if (!Files.isRegularFile(counterpart) || Files.size(counterpart) != Files.size(p)) {
                return false;
            }
        }
        long copied;
        try (var walk = Files.walk(b)) {
            copied = walk.filter(Files::isRegularFile).count();
        }
        return copied == files.size();
    }

    // ------------------------------------------------------------------ keep-until 履约

    /**
     * 处理 {@code core/.keep-until}：没到期的继续留着，到期的<b>先复核目标完整</b>再删源。
     * 复核不过（源后来被改过）就续期，绝不因为一个时间戳删别人还在用的引擎 / JRE。
     */
    private static void pruneExpiredKeeps(Path root, Path core) throws IOException {
        Path file = core.resolve(KEEP_UNTIL);
        if (!Files.isRegularFile(file)) {
            return;
        }
        Map<String, Long> keep = readPairs(file);
        if (keep.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Map<String, Long> remain = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : keep.entrySet()) {
            String name = e.getKey();
            Path src = root.resolve(name);
            Path dst = core.resolve(name);
            if (e.getValue() > now) {
                remain.put(name, e.getValue());
                continue;
            }
            if (!isNonEmptyDir(src)) {
                continue;   // 源本来就没了，条目作废
            }
            if (isNonEmptyDir(dst) && sameShape(src, dst)) {
                try {
                    deleteTree(src);
                    System.out.println("[corelayout] 源目录保留期已满且 core/" + name + " 完整，删除老目录 " + src);
                    continue;
                } catch (IOException | RuntimeException ex) {
                    System.err.println("[corelayout] 保留期已满但老目录删不掉，继续留着: " + brief(ex));
                }
            }
            remain.put(name, now + KEEP_DAYS * 24L * 3600L * 1000L);   // 复核不过：续 30 天
        }
        if (remain.isEmpty()) {
            try {
                Files.deleteIfExists(file);   // 自家状态文件清空，不是用户数据
            } catch (IOException | RuntimeException ignored) {
                // 删不掉也无所谓，下次读到空表直接返回
            }
        } else {
            writePairs(file, remain, "# 源目录保留到期时间（epoch 毫秒）：到期且目标完整才删源");
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        List<Path> all;
        try (var walk = Files.walk(dir)) {
            all = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path p : all) {
            Files.delete(p);
        }
    }

    // ------------------------------------------------------------------ 状态文件

    private static void writeMigrated(Path core, List<String> results) {
        StringBuilder sb = new StringBuilder();
        sb.append("# GBL core 收拢完成标记（engines/jre → core/）\n");
        sb.append("at=").append(TS.format(LocalDateTime.now())).append('\n');
        for (String r : results) {
            sb.append(r).append('\n');
        }
        try {
            Files.writeString(core.resolve(MIGRATED), sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ex) {
            // 标记写不上只影响「下次是否快速跳过」，迁移本身已经成功
            System.err.println("[corelayout] 完成标记写不上（不影响使用）: " + brief(ex));
        }
    }

    private static void writePairs(Path file, Map<String, Long> pairs, String header) {
        StringBuilder sb = new StringBuilder(header).append('\n');
        for (Map.Entry<String, Long> e : pairs.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue())
                    .append("  # ").append(TS.format(LocalDateTime.ofInstant(
                            Instant.ofEpochMilli(e.getValue()), ZoneId.systemDefault())))
                    .append(" 到期\n");
        }
        try {
            Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ex) {
            System.err.println("[corelayout] 状态文件写不上（不影响使用）: " + brief(ex));
        }
    }

    private static Map<String, Long> readPairs(Path file) {
        Map<String, Long> pairs = new LinkedHashMap<>();
        try {
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).strip();
                String value = line.substring(eq + 1).strip();
                int hash = value.indexOf('#');
                if (hash >= 0) {
                    value = value.substring(0, hash).strip();
                }
                pairs.put(key, Long.parseLong(value));
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("[corelayout] 状态文件读不动，按空表处理: " + brief(ex));
        }
        return pairs;
    }

    // ------------------------------------------------------------------ 小工具

    private static boolean isNonEmptyDir(Path dir) {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (var list = Files.list(dir)) {
            return list.findAny().isPresent();
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    private static String brief(Throwable ex) {
        String msg = ex.getMessage();
        return (msg == null || msg.isBlank() ? ex.getClass().getSimpleName() : msg)
                .replace('\n', ' ').replace('\r', ' ');
    }
}
