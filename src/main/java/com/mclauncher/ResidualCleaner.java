package com.mclauncher;

import com.mclauncher.turbo.SegmentStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 1.7 下载中心：残段 / 残点清理。
 *
 * <p>复用 {@link SegmentStore#sweepTree(Path, int)} 的判定表（活跃跳过 / 目标已在 / 无主 / 过期 /
 * 可续料保留），只扫下载会落盘的几个目录：游戏版本（分段 jar 残片）、mods、resourcepacks、
 * shaderpacks。不删任何已完成的成品、不碰 .minecraft 以外的东西，也不删仍可续传的残段
 * （7 天内的保留，避免用户下次点继续时白下一整份）。
 */
public final class ResidualCleaner {

    /** 一次盘点的结果：残段文件总占用（含仍可续传的）/ 文件数 / 可清理目录。 */
    public record Scan(long bytes, int files, List<Path> dirs) {
    }

    /** 一次清理的结果：真删掉的字节 / 段文件数 / sidecar 数。 */
    public record Cleaned(long bytes, int parts, int sidecars) {
        public int files() {
            return parts + sidecars;
        }
    }

    private ResidualCleaner() {
    }

    /** 需要清理的目录与深度（深度 1 = 连同直接子目录，对应 versions/<id>/ 这类布局）。 */
    private static List<Object[]> targets() {
        List<Object[]> out = new ArrayList<>();
        add(out, cleanQuietly(() -> GameScanner.versionsDir()), 1);
        // 全局目录显式取 .minecraft（后台清理线程不读 active()：活动实例可能是隔离实例）
        add(out, cleanQuietly(() -> Platform.minecraftDir().resolve("mods")), 1);
        add(out, cleanQuietly(() -> Platform.minecraftDir().resolve("resourcepacks")), 0);
        add(out, cleanQuietly(() -> Platform.minecraftDir().resolve("shaderpacks")), 0);
        // 1.8.1：隔离实例的 mods / resourcepacks / shaderpacks 落在 versions/<id>/ 下，一并纳入残段扫描
        try {
            for (GameEntry g : GameScanner.scan()) {
                String id = g.id();
                if (id == null || !InstanceIsolation.isIsolated(id)) {
                    continue;
                }
                Path inst = InstanceIsolation.gameDir(id);
                add(out, inst.resolve("mods"), 0);
                add(out, inst.resolve("resourcepacks"), 0);
                add(out, inst.resolve("shaderpacks"), 0);
            }
        } catch (RuntimeException ex) {
            System.err.println("[residual] 枚举隔离实例失败（跳过）: " + ex);
        }
        return out;
    }

    private interface PathSupplier {
        Path get();
    }

    private static Path cleanQuietly(PathSupplier s) {
        try {
            return s.get();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static void add(List<Object[]> out, Path p, int depth) {
        if (p != null) {
            out.add(new Object[]{p, depth});
        }
    }

    /**
     * 只读盘点：统计上述目录里 {@code *.part*} 残段文件占用。不删任何东西。
     * 读不到的目录直接跳过，不影响其它目录。
     */
    public static Scan scan() {
        long bytes = 0L;
        int files = 0;
        List<Path> dirs = new ArrayList<>();
        for (Object[] t : targets()) {
            Path root = (Path) t[0];
            int depth = (Integer) t[1];
            if (!Files.isDirectory(root)) {
                continue;
            }
            dirs.add(root);
            List<Path> scanDirs = new ArrayList<>();
            scanDirs.add(root);
            if (depth > 0) {
                try (var children = Files.list(root)) {
                    for (Path c : (Iterable<Path>) children::iterator) {
                        if (Files.isDirectory(c)) {
                            scanDirs.add(c);
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 子目录读不了就只算根目录
                }
            }
            for (Path d : scanDirs) {
                try (var children = Files.list(d)) {
                    for (Path f : (Iterable<Path>) children::iterator) {
                        try {
                            if (Files.isRegularFile(f)
                                    && f.getFileName().toString().toLowerCase(Locale.ROOT).contains(".part")) {
                                bytes += Files.size(f);
                                files++;
                            }
                        } catch (IOException | RuntimeException ignored) {
                            // 单个文件读不到不计
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 目录读不了跳过
                }
            }
        }
        return new Scan(bytes, files, new LinkedHashSet<>(dirs).stream().toList());
    }

    /**
     * 执行清理：对每个目录跑 {@link SegmentStore#sweepTree(Path, int)}，汇总真删掉的字节与数量。
     * 仍可续传的残段会被判定表保护（返回 0 是正常结果，不是失败）。
     */
    public static Cleaned clean() {
        long bytes = 0L;
        int parts = 0;
        int sidecars = 0;
        for (Object[] t : targets()) {
            Path root = (Path) t[0];
            int depth = (Integer) t[1];
            if (!Files.isDirectory(root)) {
                continue;
            }
            try {
                SegmentStore.SweepReport r = SegmentStore.sweepTree(root, depth);
                bytes += r.bytes();
                parts += r.parts();
                sidecars += r.sidecars();
            } catch (RuntimeException ex) {
                System.err.println("[residual] 清理 " + root + " 失败（跳过）: " + ex);
            }
        }
        return new Cleaned(bytes, parts, sidecars);
    }
}
