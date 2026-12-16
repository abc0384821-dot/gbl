package com.mclauncher;

import com.mclauncher.turbo.BadNet;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 1.7 内容更新与冲突检测（服务层，不碰 JavaFX）。
 *
 * <p>不重复造轮子：更新比对直接复用 {@link ModrinthClient#allVersions} / {@link CurseForgeClient#files}
 * 与 {@link ModIndex} 里安装时记下的 projectId + versionId + sha1；安装复用两个客户端现成的
 * install（落盘、索引、依赖记录口径一致）；冲突「缺前置 / 重复 modId / 加载器不匹配 / 坏 jar」
 * 直接调 {@link ModValidator#validate(String)}，这里只做更新、备份回滚、安装前本地文件预览。
 *
 * <p>更新前把旧文件与旧索引条目完整备份到 {@code ~/.gbl/content-backups/<gameId>/<时间>-<标题>/}，
 * 更新失败自动还原；成功后可从下载中心的「内容更新」页一键回滚。
 */
public final class ContentUpdater {

    public enum Source { MODRINTH, CURSEFORGE }

    /**
     * 一条已装模组的更新检查结果。{@code note} 非空表示这一条没查成（显示原因），
     * {@code hasUpdate} 只有在确认有更新时才是 true。
     */
    public record UpdateInfo(Source source, String projectId, String title,
                             Path installedPath, String installedActualName, String installedEntryName,
                             String installedVersionId, String installedLabel,
                             String latestVersionId, String latestLabel,
                             String latestFileName, long latestSize,
                             boolean hasUpdate, String note,
                             ModrinthClient.File modrinthFile, ModrinthClient.Version modrinthVersion,
                             CurseForgeClient.File cfFile) {
    }

    /** 一次检查结果：条目（含没查成的）+ 汇总提示。 */
    public record CheckResult(List<UpdateInfo> items, int upToDate, int failed) {
    }

    /** 一条可回滚的备份。 */
    public record Backup(Path metaFile, String title, String projectId, String oldActualName,
                         String oldEntryName, String oldVersionId, String oldSha1,
                         List<String> requires, Map<String, String> titles,
                         String newEntryName, String backupAt, String fromLabel, String toLabel) {
    }

    /** 安装前本地文件预览的一行。 */
    public record PreviewItem(Path file, String name, String modId, String action, String detail) {
    }

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    private ContentUpdater() {
    }

    private static Path backupRoot() {
        return Paths.get(System.getProperty("user.home"), ".gbl", "content-backups");
    }

    // ------------------------------------------------------------------ 检查更新

    /** 检查某游戏版本下所有已登记（ModIndex 有 projectId）的模组。不抛异常，单条失败记入 note。 */
    public static CheckResult check(String gameId) {
        List<ModStore.Mod> mods = ModStore.scan();
        Map<String, ModIndex.Entry> byFile = new LinkedHashMap<>();
        for (ModIndex.Entry e : ModIndex.entries(gameId)) {
            if (e.filename() != null && !e.filename().isBlank()) {
                byFile.put(e.filename(), e);
            }
        }
        String mcVersion = ContentValidator.gameMcVersion(gameId);
        String gameFam = ModValidator.detectGameLoader(gameId);
        List<ModStore.Mod> targets = new ArrayList<>();
        List<ModIndex.Entry> entries = new ArrayList<>();
        for (ModStore.Mod mod : mods) {
            String base = ModStore.stripDisabled(mod.fileName());
            ModIndex.Entry e = byFile.get(base);
            if (e == null || e.projectId() == null || e.projectId().isBlank()) {
                continue;   // 本地手动放进来的模组没有 projectId，无从比对
            }
            targets.add(mod);
            entries.add(e);
        }
        if (targets.isEmpty()) {
            return new CheckResult(List.of(), 0, 0);
        }
        int threads = Math.min(4, targets.size());
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "gbl-update-check");
            t.setDaemon(true);
            return t;
        });
        List<Future<UpdateInfo>> futures = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            final ModStore.Mod mod = targets.get(i);
            final ModIndex.Entry entry = entries.get(i);
            futures.add(pool.submit(() -> checkOne(gameId, mod, entry, mcVersion, gameFam)));
        }
        List<UpdateInfo> out = new ArrayList<>();
        int upToDate = 0;
        int failed = 0;
        for (Future<UpdateInfo> f : futures) {
            try {
                UpdateInfo info = f.get(40, TimeUnit.SECONDS);
                out.add(info);
                if (info.note() != null && !info.note().isBlank()) {
                    failed++;
                } else if (!info.hasUpdate()) {
                    upToDate++;
                }
            } catch (Exception ex) {
                failed++;
                out.add(new UpdateInfo(Source.MODRINTH, "", "未知模组", null, "", "", "", "", "", "",
                        "", 0L, false, "检查超时或出错：" + shortMsg(ex), null, null, null));
            }
        }
        pool.shutdownNow();
        return new CheckResult(out, upToDate, failed);
    }

    private static UpdateInfo checkOne(String gameId, ModStore.Mod mod, ModIndex.Entry entry,
                                       String mcVersion, String gameFam) {
        String projectId = entry.projectId().trim();
        String installedLabel = mod.version() != null && !mod.version().isBlank()
                ? mod.version() : entry.versionId();
        String title = mod.displayName() == null || mod.displayName().isBlank()
                ? mod.fileName() : mod.displayName();
        boolean cf = isDigits(projectId);
        try {
            if (cf) {
                long id = Long.parseLong(projectId);
                List<CurseForgeClient.File> files = CurseForgeClient.files(id);
                CurseForgeClient.File best = null;
                for (CurseForgeClient.File f : files) {
                    if (mcVersion != null && !f.gameVersions().contains(mcVersion)) {
                        continue;
                    }
                    if (!cfLoaderMatches(f.gameVersions(), gameFam)) {
                        continue;
                    }
                    if (best == null || compareCfFile(f, best) > 0) {
                        best = f;
                    }
                }
                if (best == null) {
                    return new UpdateInfo(Source.CURSEFORGE, projectId, title,
                            mod.file(), mod.fileName(), entry.filename(), entry.versionId(), installedLabel,
                            "", "", "", 0L, false,
                            "没有适配当前游戏版本与加载器的新版本（可能作者还没更新）", null, null, null);
                }
                String latestId = String.valueOf(best.fileId());
                boolean newer = !latestId.equals(entry.versionId());
                return new UpdateInfo(Source.CURSEFORGE, projectId, title,
                        mod.file(), mod.fileName(), entry.filename(), entry.versionId(), installedLabel,
                        latestId, best.displayName() == null || best.displayName().isBlank()
                                ? best.fileName() : best.displayName(),
                        best.fileName(), best.fileLength(), newer, "", null, null, best);
            }
            List<ModrinthClient.Version> versions = ModrinthClient.allVersions(projectId);
            ModrinthClient.Version best = null;
            for (ModrinthClient.Version v : versions) {
                if (v.primaryFile() == null) {
                    continue;
                }
                if (mcVersion != null && !v.gameVersions().contains(mcVersion)) {
                    continue;
                }
                if (!modrinthLoaderMatches(v.loaders(), gameFam)) {
                    continue;
                }
                if (best == null || safe(v.datePublished()).compareTo(safe(best.datePublished())) > 0) {
                    best = v;
                }
            }
            if (best == null) {
                return new UpdateInfo(Source.MODRINTH, projectId, title,
                        mod.file(), mod.fileName(), entry.filename(), entry.versionId(), installedLabel,
                        "", "", "", 0L, false,
                        "没有适配当前游戏版本与加载器的新版本（可能作者还没更新）", null, null, null);
            }
            ModrinthClient.File pf = best.primaryFile();
            boolean sameSha = pf.sha1() != null && entry.sha1() != null
                    && pf.sha1().equalsIgnoreCase(entry.sha1());
            boolean sameVersion = best.id().equals(entry.versionId());
            boolean newer = !sameSha && !sameVersion;
            String label = best.versionNumber() != null && !best.versionNumber().isBlank()
                    ? best.versionNumber() : best.name();
            return new UpdateInfo(Source.MODRINTH, projectId, title,
                    mod.file(), mod.fileName(), entry.filename(), entry.versionId(), installedLabel,
                    best.id(), label == null ? "" : label, pf.filename(), pf.size(), newer, "",
                    pf, best, null);
        } catch (IOException | RuntimeException ex) {
            return new UpdateInfo(cf ? Source.CURSEFORGE : Source.MODRINTH, projectId, title,
                    mod.file(), mod.fileName(), entry.filename(), entry.versionId(), installedLabel,
                    "", "", "", 0L, false, "检查失败：" + shortMsg(ex), null, null, null);
        }
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static int compareCfFile(CurseForgeClient.File a, CurseForgeClient.File b) {
        int c = safe(a.fileDate()).compareTo(safe(b.fileDate()));
        if (c != 0) {
            return c;
        }
        return Long.compare(a.fileId(), b.fileId());
    }

    private static boolean modrinthLoaderMatches(List<String> loaders, String gameFam) {
        if (loaders == null || loaders.isEmpty() || gameFam == null || "vanilla".equals(gameFam)) {
            return true;
        }
        for (String l : loaders) {
            String x = l == null ? "" : l.toLowerCase(Locale.ROOT);
            if ("fabric".equals(gameFam) && (x.contains("fabric") || x.contains("quilt"))) {
                return true;
            }
            if ("forge".equals(gameFam) && x.contains("forge")) {
                return true;
            }
        }
        return false;
    }

    private static boolean cfLoaderMatches(List<String> gameVersions, String gameFam) {
        if (gameVersions == null || gameVersions.isEmpty() || gameFam == null || "vanilla".equals(gameFam)) {
            return true;
        }
        // CurseForge 的 gameVersions 只有出现加载器标识时才过滤（很多文件只列了 MC 版本）
        boolean mentionsLoader = false;
        for (String g : gameVersions) {
            String x = g == null ? "" : g.toLowerCase(Locale.ROOT);
            if (x.contains("forge") || x.contains("fabric") || x.contains("quilt")) {
                mentionsLoader = true;
                if ("fabric".equals(gameFam) && (x.contains("fabric") || x.contains("quilt"))) {
                    return true;
                }
                if ("forge".equals(gameFam) && x.contains("forge")) {
                    return true;
                }
            }
        }
        return !mentionsLoader;
    }

    // ------------------------------------------------------------------ 更新 + 备份 + 回滚

    /**
     * 执行一条更新：备份旧文件与旧索引 → 安装新版 → 清理旧文件。失败自动还原旧文件。
     *
     * @return 新文件路径；被取消返回 null（旧文件已还原）
     */
    public static Path apply(String gameId, UpdateInfo info, AtomicBoolean cancelled,
                             ModrinthClient.ProgressListener listener) throws IOException {
        if (info == null || !info.hasUpdate()) {
            throw new IOException("这一项没有可用更新");
        }
        Path mods = ModStore.modsDir();
        Files.createDirectories(mods);
        Path oldActual = info.installedPath();
        String oldActualName = info.installedActualName();
        String oldEntryName = info.installedEntryName();
        Path backupDir = backupRoot().resolve(safePath(gameId))
                .resolve(TS.format(Instant.now()) + "-" + safePath(info.title()));
        int suffix = 1;
        Path baseDir = backupDir;
        while (Files.exists(backupDir)) {
            backupDir = baseDir.resolveSibling(baseDir.getFileName() + "-" + (suffix++));
        }
        Files.createDirectories(backupDir);

        // 备份旧文件 + 旧索引条目（rollback 全靠它）
        ModIndex.Entry oldEntry = null;
        for (ModIndex.Entry e : ModIndex.entries(gameId)) {
            if (e.filename().equals(oldEntryName)) {
                oldEntry = e;
                break;
            }
        }
        boolean hasOldFile = oldActual != null && Files.isRegularFile(oldActual);
        if (hasOldFile) {
            Files.copy(oldActual, backupDir.resolve("file.bin"), StandardCopyOption.REPLACE_EXISTING);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("title", info.title());
        meta.put("gameId", gameId);
        meta.put("projectId", info.projectId());
        meta.put("source", info.source().name());
        meta.put("oldActualName", oldActualName == null ? "" : oldActualName);
        meta.put("oldEntryName", oldEntryName == null ? "" : oldEntryName);
        meta.put("oldVersionId", info.installedVersionId());
        meta.put("oldVersionLabel", info.installedLabel());
        meta.put("oldSha1", oldEntry != null && oldEntry.sha1() != null ? oldEntry.sha1() : "");
        meta.put("requires", oldEntry != null ? oldEntry.requires() : List.of());
        meta.put("requiresTitles", oldEntry != null ? oldEntry.requiresTitles() : Map.of());
        meta.put("newEntryName", info.latestFileName());
        meta.put("newVersionId", info.latestVersionId());
        meta.put("newVersionLabel", info.latestLabel());
        meta.put("backupAt", Instant.now().toString());
        meta.put("restored", false);
        meta.put("hasOldFile", hasOldFile);
        Path metaFile = backupDir.resolve("meta.json");
        Files.writeString(metaFile, Json.write(meta), StandardCharsets.UTF_8);

        boolean sameName = oldActualName != null && oldActualName.equals(info.latestFileName());
        if (sameName && hasOldFile) {
            // 同名更新：先删旧文件，否则安装器看到同名会跳过下载；失败时从备份还原
            try {
                Files.deleteIfExists(oldActual);
            } catch (IOException ex) {
                restoreBackup(backupDir, meta);
                throw new IOException("旧文件被占用，没法替换：" + ex.getMessage(), ex);
            }
        }
        Path installed;
        try {
            if (info.source() == Source.MODRINTH) {
                installed = ModrinthClient.install(info.modrinthFile(), info.modrinthVersion(), gameId,
                        cancelled, listener);
            } else {
                installed = CurseForgeClient.install(Long.parseLong(info.projectId()), info.cfFile(),
                        gameId, cancelled,
                        listener == null ? null : (done, len) -> listener.onProgress(done, len));
            }
            if (installed == null) {
                restoreBackup(backupDir, meta);
                return null;
            }
        } catch (IOException | RuntimeException ex) {
            restoreBackup(backupDir, meta);
            if (ex instanceof IOException io) {
                throw io;
            }
            throw new IOException("更新失败：" + shortMsg(ex), ex);
        }
        // 成功：不同名时删旧文件 & 旧索引条目；同名时安装器已替换索引条目
        if (hasOldFile && !oldActual.toAbsolutePath().equals(installed.toAbsolutePath())) {
            try {
                Files.deleteIfExists(oldActual);
            } catch (IOException ex) {
                System.err.println("[update] 旧模组文件删不掉（不影响新版使用）: " + oldActual + " → " + ex);
            }
        }
        if (oldEntryName != null && !oldEntryName.equals(info.latestFileName())) {
            try {
                ModIndex.remove(gameId, oldEntryName);
            } catch (IOException ex) {
                System.err.println("[update] 旧索引条目没摘掉（不影响新版使用）: " + ex);
            }
        }
        return installed;
    }

    /** 更新失败时把旧文件与旧索引还原（尽力而为，异常吞掉只记日志）。 */
    private static void restoreBackup(Path backupDir, Map<String, Object> meta) {
        try {
            String oldActual = str(meta.get("oldActualName"));
            Path mods = ModStore.modsDir();
            if (oldActual != null && !oldActual.isBlank()) {
                Path target = mods.resolve(oldActual);
                Path saved = backupDir.resolve("file.bin");
                if (Files.isRegularFile(saved) && !Files.exists(target)) {
                    Files.copy(saved, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            ModIndex.Entry entry = entryFromMeta(meta);
            String gameId = str(meta.get("gameId"));
            if (entry != null && gameId != null) {
                ModIndex.add(gameId, entry);
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("[update] 还原旧版本失败: " + ex);
        }
    }

    /** 列出某游戏版本仍可回滚的备份（新→旧）。读不了的备份文件跳过。 */
    public static List<Backup> listBackups(String gameId) {
        Path dir = backupRoot().resolve(safePath(gameId));
        List<Backup> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (var children = Files.list(dir)) {
            for (Path sub : (Iterable<Path>) children::iterator) {
                Path metaFile = sub.resolve("meta.json");
                if (!Files.isRegularFile(metaFile)) {
                    continue;
                }
                try {
                    Object parsed = Json.parse(Files.readString(metaFile, StandardCharsets.UTF_8));
                    if (!(parsed instanceof Map<?, ?> m)) {
                        continue;
                    }
                    if (Boolean.TRUE.equals(m.get("restored"))) {
                        continue;
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> meta = (Map<String, Object>) m;
                    out.add(new Backup(metaFile, str(m.get("title")), str(m.get("projectId")),
                            str(m.get("oldActualName")), str(m.get("oldEntryName")),
                            str(m.get("oldVersionId")), str(m.get("oldSha1")),
                            readStrList(m.get("requires")), readStrMap(m.get("requiresTitles")),
                            str(m.get("newEntryName")), str(m.get("backupAt")),
                            str(m.get("oldVersionLabel")), str(m.get("newVersionLabel"))));
                } catch (IOException | RuntimeException ex) {
                    System.err.println("[update] 备份记录读不了，跳过 " + metaFile + ": " + ex);
                }
            }
        } catch (IOException ex) {
            System.err.println("[update] 备份目录读不了: " + ex);
        }
        out.sort((a, b) -> safe(b.backupAt()).compareTo(safe(a.backupAt())));
        return out;
    }

    /**
     * 回滚一条备份：删掉新版文件与索引，把旧文件与旧索引放回去，并把备份标记为已回滚。
     *
     * @return 还原后的旧文件路径；备份不完整时抛 {@link IOException}
     */
    public static Path rollback(String gameId, Backup backup) throws IOException {
        if (backup == null || backup.metaFile() == null || !Files.isRegularFile(backup.metaFile())) {
            throw new IOException("这条备份记录已经不在了");
        }
        Path dir = backup.metaFile().getParent();
        Object parsed = Json.parse(Files.readString(backup.metaFile(), StandardCharsets.UTF_8));
        if (!(parsed instanceof Map<?, ?> m)) {
            throw new IOException("备份记录格式不对，无法回滚");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = new LinkedHashMap<>((Map<String, Object>) m);
        String oldActualName = str(meta.get("oldActualName"));
        String newEntryName = str(meta.get("newEntryName"));
        Path mods = ModStore.modsDir();
        Files.createDirectories(mods);
        // 删掉新版文件
        if (newEntryName != null && !newEntryName.isBlank()) {
            try {
                Files.deleteIfExists(mods.resolve(newEntryName));
            } catch (IOException ex) {
                throw new IOException("新版文件正被占用，关掉游戏后再回滚：" + ex.getMessage(), ex);
            }
            // 新版文件名可能被改成禁用态
            try {
                Files.deleteIfExists(mods.resolve(newEntryName + ".disabled"));
            } catch (IOException ignored) {
                // 尽力而为
            }
            ModIndex.remove(gameId, newEntryName);
        }
        // 还原旧文件
        Path saved = dir.resolve("file.bin");
        if (oldActualName != null && !oldActualName.isBlank()) {
            if (Files.isRegularFile(saved)) {
                try {
                    Files.copy(saved, mods.resolve(oldActualName), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ex) {
                    throw new IOException("旧文件写不回去（被占用 / 只读？）：" + ex.getMessage(), ex);
                }
            } else if (Boolean.TRUE.equals(meta.get("hasOldFile"))) {
                throw new IOException("备份文件丢失，无法回滚");
            }
        }
        ModIndex.Entry oldEntry = entryFromMeta(meta);
        if (oldEntry != null) {
            ModIndex.add(gameId, oldEntry);
        }
        meta.put("restored", true);
        meta.put("restoredAt", Instant.now().toString());
        Files.writeString(backup.metaFile(), Json.write(meta), StandardCharsets.UTF_8);
        return oldActualName == null || oldActualName.isBlank() ? null : mods.resolve(oldActualName);
    }

    // ------------------------------------------------------------------ 安装前本地文件预览

    /**
     * 安装前冲突预览：对本地选中的一个或多个模组文件，复用 {@link ModStore#readInfo} 读 modId，
     * 与已装模组比对出「覆盖同名文件 / 同 modId 共存冲突 / 新增」，并标出候选文件之间的重复。
     * 不做文件改动、不联网。
     */
    public static List<PreviewItem> previewLocal(List<Path> files) {
        List<ModStore.Mod> installed = ModStore.scan();
        Map<String, List<ModStore.Mod>> installedById = new LinkedHashMap<>();
        Map<String, ModStore.Mod> installedByName = new LinkedHashMap<>();
        for (ModStore.Mod m : installed) {
            if (m.modId() != null && !m.modId().isBlank()) {
                installedById.computeIfAbsent(m.modId(), k -> new ArrayList<>()).add(m);
            }
            installedByName.put(ModStore.stripDisabled(m.fileName()), m);
        }
        Map<String, Integer> candidateIds = new LinkedHashMap<>();
        List<ModStore.ModInfo> infos = new ArrayList<>();
        for (Path file : files) {
            ModStore.ModInfo info = null;
            try {
                info = ModStore.readInfo(file);
            } catch (RuntimeException ignored) {
                // 读不出元信息当普通文件
            }
            infos.add(info);
            if (info != null && info.modId() != null && !info.modId().isBlank()) {
                candidateIds.merge(info.modId(), 1, Integer::sum);
            }
        }
        List<PreviewItem> out = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            Path file = files.get(i);
            ModStore.ModInfo info = infos.get(i);
            String name = file.getFileName() == null ? file.toString() : file.getFileName().toString();
            String base = ModStore.stripDisabled(name);
            String modId = info == null || info.modId() == null ? "" : info.modId();
            String title = info != null && info.displayName() != null && !info.displayName().isBlank()
                    ? info.displayName() : base;
            String action;
            String detail;
            ModStore.Mod sameName = installedByName.get(base);
            List<ModStore.Mod> sameId = modId.isBlank() ? null : installedById.get(modId);
            if (sameName != null) {
                action = "覆盖同名文件";
                detail = "将覆盖已装的「" + sameName.displayName() + "」（" + sameName.fileName()
                        + (sameName.enabled() ? "" : "，当前已禁用") + "）；覆盖后原配置与设置仍保留在目录里";
            } else if (sameId != null && !sameId.isEmpty()) {
                action = "同模组会共存（冲突）";
                detail = "已装同 modId「" + (modId) + "」的 " + sameId.get(0).fileName()
                        + "；两者会同时在 mods 里，运行期会冲突崩溃，建议先卸载旧的那份，或装完把旧的禁用";
            } else if (!modId.isBlank() && candidateIds.getOrDefault(modId, 0) > 1) {
                action = "候选之间重复";
                detail = "选中的文件里有 " + candidateIds.get(modId) + " 个都是 modId「" + modId
                        + "」，最多只留一个";
            } else if (modId.isBlank()) {
                action = "新增（读不出模组信息）";
                detail = "这个文件里没读不到 modId / fabric.mod.json 或 mods.toml，可能不是模组 jar，"
                        + "或命名不规范；照样放进 mods 可能不会加载";
            } else {
                action = "新增";
                detail = "新模组（modId " + modId + "），与已装内容没有同名 / 同 ID 冲突";
            }
            out.add(new PreviewItem(file, title, modId, action, detail));
        }
        return out;
    }

    // ------------------------------------------------------------------ 工具

    private static ModIndex.Entry entryFromMeta(Map<String, Object> meta) {
        String projectId = str(meta.get("projectId"));
        String entryName = str(meta.get("oldEntryName"));
        String versionId = str(meta.get("oldVersionId"));
        if (entryName == null || entryName.isBlank()) {
            return null;
        }
        String sha1 = str(meta.get("oldSha1"));
        return new ModIndex.Entry(projectId == null ? "" : projectId, versionId == null ? "" : versionId,
                entryName, sha1 == null || sha1.isBlank() ? null : sha1,
                meta.get("backupAt") instanceof String s ? s : Instant.now().toString(),
                readStrList(meta.get("requires")), readStrMap(meta.get("requiresTitles")));
    }

    private static List<String> readStrList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof String s && !s.isBlank()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static Map<String, String> readStrMap(Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() instanceof String k && e.getValue() instanceof String v) {
                    out.put(k, v);
                }
            }
        }
        return out;
    }

    private static String str(Object raw) {
        return raw instanceof String s ? s : null;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String shortMsg(Throwable ex) {
        String m = ex.getMessage();
        if (m != null && !m.isBlank()) {
            return m.length() > 160 ? m.substring(0, 160) + "…" : m;
        }
        return ex.getClass().getSimpleName();
    }

    private static String safePath(String raw) {
        String s = raw == null ? "content" : raw.trim();
        if (s.isEmpty()) {
            s = "content";
        }
        s = s.replaceAll("[\\\\/:*?\"<>|\\r\\n]+", "_");
        if (s.length() > 48) {
            s = s.substring(0, 48);
        }
        if (s.equals(".") || s.equals("..")) {
            s = "content";
        }
        return s;
    }

    /** 给单测用：sha1 十六进制比较忽略大小写。 */
    static boolean sameHex(String a, String b) {
        return Objects.equals(a == null ? null : a.toLowerCase(Locale.ROOT),
                b == null ? null : b.toLowerCase(Locale.ROOT));
    }

    /** 给单测 / 日志：由 sha1 hex 取 BigInteger（仅用于 hash 比较测试）。 */
    static BigInteger sha1Number(String hex) {
        try {
            return new BigInteger(hex, 16);
        } catch (RuntimeException ex) {
            return BigInteger.ZERO;
        }
    }
}
