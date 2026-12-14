package com.mclauncher.turbo;

import com.mclauncher.Json;
import com.mclauncher.turbo.SegmentStore.SweepReport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 1.6.5 段残渣回收（{@link SegmentStore#sweepTree}）的单测：八支夹具 A~H + 两条附加断言。
 *
 * <p>为什么不塞进 {@code TurboUnitTest}：那个文件同时有别的工在改，文件级冲突会互相覆盖。
 * 这里只调包可见的 {@code sweepTree(root, depth, now, quiet, hold)}——<b>时钟与窗口全注入</b>，
 * 不 sleep、不打桩、不碰真实 {@code .minecraft}，夹具全部落在系统临时目录里。
 *
 * <p>判定表见 {@link SegmentStore} 的 {@code decide}：R0 活跃集 / R1 目标已在 / R2 裸段 /
 * R3 坏账本 / R4 静默窗口 / R5 过期 / R6 可续料。
 *
 * <p>跑法：{@code java -cp <classes> com.mclauncher.turbo.SweepUnitTest}；
 * 退出码 0 = 全过，1 = 有失败。
 */
public final class SweepUnitTest {

    private static int pass;
    private static final List<String> fails = new ArrayList<>();

    /** 固定「现在」：所有夹具的 mtime 都以它为基准算，跑多少次结果都一样。 */
    private static final Instant NOW = Instant.parse("2026-01-10T00:00:00Z");
    private static final Duration QUIET = Duration.ofMinutes(10);
    private static final Duration HOLD = Duration.ofDays(7);
    private static final String BASE = "game.jar";

    private SweepUnitTest() {
        // 静态工具类
    }

    public static void main(String[] args) throws Exception {
        testResumableKept();          // A
        testExpiredPurged();          // B
        testTargetExistsOnlyJar();    // C
        testOrphanPartsPurged();      // D
        testBrokenLedgerPurged();     // E
        testSingleMergingPartPurged();// F
        testQuietWindowProtects();    // G
        testExtraParts();             // H（未过期保留 / 过期全删）
        testIdempotent();             // A、B 各连调两次
        testMissingDir();

        System.out.println();
        System.out.println("=== SweepUnitTest pass=" + pass + " fail=" + fails.size() + " ===");
        for (String f : fails) {
            System.out.println("FAIL " + f);
        }
        if (!fails.isEmpty()) {
            System.exit(1);
        }
    }

    private static void ck(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("PASS " + name);
        } else {
            fails.add(name + " :: " + detail);
            System.out.println("FAIL " + name + " :: " + detail);
        }
    }

    // ---------------------------------------------------------------- 夹具

    /** A：可续料（20 分钟前动过、7 天内，目标不在）→ 一个都不删。 */
    private static void testResumableKept() throws Exception {
        Path root = Files.createTempDirectory("gbl-sweep-");
        Path dir = fixture(root, "a");
        long size = 4096;
        ledger(dir, 4, size, NOW.minus(Duration.ofMinutes(20)));
        parts(dir, 4, (int) (size / 4), NOW.minus(Duration.ofMinutes(20)));
        SweepReport r = SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/A 可续料全保留",
                names(dir).equals(set(BASE + ".part.json", BASE + ".part.0", BASE + ".part.1",
                        BASE + ".part.2", BASE + ".part.3")) && r.deleted().isEmpty(),
                "got=" + names(dir) + " deleted=" + r.deleted());
    }

    /** B：同 A 但 8 天没人动 → sidecar + .part.0..3 + .part 全删。 */
    private static void testExpiredPurged() throws Exception {
        Path root = Files.createTempDirectory("gbl-sweep-");
        Path dir = fixture(root, "b");
        Instant old = NOW.minus(Duration.ofDays(8));
        ledger(dir, 4, 4096, old);
        parts(dir, 4, 1024, old);
        file(dir.resolve(BASE + ".part"), 512, old);
        SweepReport r = SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/B 过期残片全删（含 .part 合并临时文件）",
                names(dir).isEmpty() && r.sidecars() == 1 && r.parts() == 5 && r.bytes() > 0,
                "got=" + names(dir) + " report=" + r);
    }

    /** C：目标已在（上次崩在 move 之后）→ 只留 jar。 */
    private static void testTargetExistsOnlyJar() throws Exception {
        Path root = Files.createTempDirectory("gbl-sweep-");
        Path dir = fixture(root, "c");
        file(dir.resolve(BASE), 10, NOW);
        ledger(dir, 4, 4096, NOW);
        parts(dir, 4, 1024, NOW);
        file(dir.resolve(BASE + ".part"), 512, NOW);
        SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/C 目标已在只留 jar", names(dir).equals(set(BASE)), "got=" + names(dir));
    }

    /** D：无 sidecar 的裸段 → 无账本可续，删。 */
    private static void testOrphanPartsPurged() throws Exception {
        Path root = Files.createTempDirectory("gbl-sweep-");
        Path dir = fixture(root, "d");
        Instant old = NOW.minus(Duration.ofHours(1));
        file(dir.resolve(BASE + ".part.0"), 1024, old);
        file(dir.resolve(BASE + ".part.1"), 1024, old);
        SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/D 裸段（无账本）全删", names(dir).isEmpty(), "got=" + names(dir));
    }

    /** E：sidecar 0 字节（坏账本）→ 全删。 */
    private static void testBrokenLedgerPurged() throws Exception {
        Path root = Files.createTempDirectory("gbl-sweep-");
        Path dir = fixture(root, "e");
        Instant old = NOW.minus(Duration.ofHours(1));
        file(dir.resolve(BASE + ".part.json"), 0, old);
        file(dir.resolve(BASE + ".part.0"), 1024, old);
        SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/E 坏账本全删", names(dir).isEmpty(), "got=" + names(dir));
    }

    /** F：整文件模式留下的 .part（合并临时文件，占空间最大那块），无 sidecar → 删。 */
    private static void testSingleMergingPartPurged() throws Exception {
        Path root = Files.createTempDirectory("gbl-sweep-");
        Path dir = fixture(root, "f");
        file(dir.resolve(BASE + ".part"), 100, NOW.minus(Duration.ofHours(1)));
        SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/F 只有 .part 合并残渣也删", names(dir).isEmpty(), "got=" + names(dir));
    }

    /** G：同 A 但有一段 1 秒前还在写 → 静默窗口内，全保留（否则会误删活跃段）。 */
    private static void testQuietWindowProtects() throws Exception {
        Path root = Files.createTempDirectory("gbl-sweep-");
        Path dir = fixture(root, "g");
        Instant old = NOW.minus(Duration.ofMinutes(20));
        ledger(dir, 4, 4096, old);
        parts(dir, 3, 1024, old);
        file(dir.resolve(BASE + ".part.3"), 1024, NOW.minus(Duration.ofSeconds(1)));
        SweepReport r = SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/G 静默窗口内一律不删",
                names(dir).size() == 5 && r.deleted().isEmpty(),
                "got=" + names(dir) + " deleted=" + r.deleted());
    }

    /** H：账本 count=2 但目录里还有 .part.2/.part.3（restore 永不循环到的高序号）。 */
    private static void testExtraParts() throws Exception {
        Path root = Files.createTempDirectory("gbl-sweep-");
        Path keep = fixture(root, "h");
        Instant hourAgo = NOW.minus(Duration.ofHours(1));
        ledger(keep, 2, 2048, hourAgo);
        parts(keep, 4, 1024, hourAgo);
        SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/H 多余高序号段未过期时保留",
                names(keep).equals(set(BASE + ".part.json", BASE + ".part.0", BASE + ".part.1",
                        BASE + ".part.2", BASE + ".part.3")),
                "got=" + names(keep));

        Path drop = fixture(root, "h2");
        Instant longAgo = NOW.minus(Duration.ofDays(8));
        ledger(drop, 2, 2048, longAgo);
        parts(drop, 4, 1024, longAgo);
        SweepReport r = SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/H 过期时高序号段一起删（按目录枚举而非 0..7）",
                names(drop).isEmpty() && r.deleted().size() == 5,
                "got=" + names(drop) + " deleted=" + r.deleted());
    }

    /** 幂等：同一份目录连调两次，第二次 deleted 为空（A 全留 / B 全删两种都验）。 */
    private static void testIdempotent() throws Exception {
        Path root = Files.createTempDirectory("gbl-sweep-");
        Path keep = fixture(root, "ia");
        Instant old = NOW.minus(Duration.ofMinutes(20));
        ledger(keep, 4, 4096, old);
        parts(keep, 4, 1024, old);
        SweepReport first = SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        SweepReport second = SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/可续料连调两次（第二次 deleted 为空）",
                first.deleted().isEmpty() && second.deleted().isEmpty() && names(keep).size() == 5,
                "first=" + first + " second=" + second);

        Path drop = fixture(root, "ib");
        Instant longAgo = NOW.minus(Duration.ofDays(8));
        ledger(drop, 4, 4096, longAgo);
        parts(drop, 4, 1024, longAgo);
        SweepReport third = SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        SweepReport fourth = SegmentStore.sweepTree(root, 1, NOW, QUIET, HOLD);
        ck("sweep/已清空目录再调一次 deleted 为空（幂等）",
                third.deleted().size() == 5 && fourth.deleted().isEmpty() && names(drop).isEmpty(),
                "third=" + third + " fourth=" + fourth);
    }

    /** 目录不存在：返回空报告，不抛。 */
    private static void testMissingDir() {
        SweepReport r = SegmentStore.sweepTree(
                Path.of(System.getProperty("java.io.tmpdir")).resolve("gbl-sweep-does-not-exist-165"),
                1, NOW, QUIET, HOLD);
        ck("sweep/目录不存在返回空报告不抛",
                r.deleted().isEmpty() && r.sidecars() == 0 && r.parts() == 0 && r.bytes() == 0L,
                "report=" + r);
    }

    // ---------------------------------------------------------------- 辅助

    private static Path fixture(Path root, String name) throws IOException {
        Path dir = root.resolve(name);
        Files.createDirectories(dir);
        return dir;
    }

    private static void file(Path p, int len, Instant mtime) throws IOException {
        Files.write(p, new byte[len]);
        Files.setLastModifiedTime(p, FileTime.from(mtime));
    }

    /** 一段一段落盘（每段 size 字节），mtime 统一造。 */
    private static void parts(Path dir, int count, int each, Instant mtime) throws IOException {
        for (int i = 0; i < count; i++) {
            file(dir.resolve(BASE + ".part." + i), each, mtime);
        }
    }

    /** 写一份合法的 range 账本（与服务端无关，纯判定夹具用）。 */
    private static void ledger(Path dir, int count, long size, Instant mtime) throws IOException {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("v", 1);
        map.put("size", size);
        map.put("parts", count);
        map.put("mode", "range");
        map.put("url", "https://example.test/" + BASE);
        map.put("etag", "");
        map.put("lastModified", "");
        map.put("sha1", "");
        map.put("startedAt", "2026-01-01T00:00:00Z");
        Path p = dir.resolve(BASE + ".part.json");
        Files.writeString(p, Json.write(map));
        Files.setLastModifiedTime(p, FileTime.from(mtime));
    }

    private static Set<String> names(Path dir) throws IOException {
        Set<String> out = new TreeSet<>();
        try (var stream = Files.list(dir)) {
            stream.forEach(p -> out.add(p.getFileName().toString()));
        }
        return out;
    }

    private static Set<String> set(String... names) {
        return new TreeSet<>(List.of(names));
    }
}
