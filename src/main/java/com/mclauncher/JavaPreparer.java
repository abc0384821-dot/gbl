package com.mclauncher;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 1.3.9：启动后空闲时的「按需补 Java」预补器。
 *
 * <p>职责边界（很重要，别越界）：真正保证游戏能起的是 {@link GameLauncher#prepare} 里
 * 「启动过程中自动补 Java」那条闭环——点启动、缺 Java、走镜像补、补完接着起。
 * 本类只是<b>锦上添花的加速</b>：启动器打开后扫一遍已安装的游戏，看它们各自要求哪个 Java
 * 主版本，本机（GBL 私有运行时目录）缺哪份就提前走镜像补好，这样用户点启动时通常已经就绪，
 * 不用在加载层干等下载。它失败也无所谓——prepare 那条闭环仍在，绝不会因此挡住游戏。
 *
 * <p>纪律：只在自动下载开关打开时动；后台单线程、复用 {@link JavaInstaller#ensureJava} 的
 * 并发去重，和启动补撞上同一版本时只下一份；全程零删除（下载临时产物由 JavaInstaller 留档）；
 * 不碰用户游戏目录、不碰 {@code ~/.gbl} 里除 {@code runtimes/jre-N} 以外的任何配置。
 */
public final class JavaPreparer {

    /** 全局只跑一次，避免每次进首页都重复扫描一遍。 */
    private static final AtomicBoolean RAN = new AtomicBoolean(false);

    /** 最近一次预补的简短结论（QA 钩子 / 诊断用）。 */
    private static volatile String lastResult = "未运行";

    private JavaPreparer() {
        // 静态工具类
    }

    /**
     * 启动后调一次：后台补已装游戏需要、但本机还没有的 Java 主版本。
     *
     * <p>方法本身立即返回，真正的工作在一个 daemon 线程里做，绝不卡住启动器 UI。
     * 自动下载开关关掉时啥也不做（用户明确关了就别强塞）。
     */
    public static void prewarmOnce() {
        if (!RAN.compareAndSet(false, true)) {
            return;
        }
        if (!SettingsStore.autoDownloadEnabled()) {
            lastResult = "自动下载已关闭，跳过";
            return;
        }
        Thread worker = new Thread(JavaPreparer::doPrewarm, "gbl-java-prewarm");
        worker.setDaemon(true);
        try {
            worker.start();
        } catch (RuntimeException ex) {
            lastResult = "后台线程启动失败: " + ex.getMessage();
        }
    }

    /** 后台干活：扫描 → 求缺失主版本 → 逐个补（失败静默，不影响启动）。 */
    private static void doPrewarm() {
        try {
            List<Integer> missing = missingJavaMajors();
            if (missing.isEmpty()) {
                lastResult = "已装游戏所需 Java 全部就绪";
                return;
            }
            int ok = 0;
            for (int major : missing) {
                // 并发去重：如果此刻 prepare 正在补同一版本，ensureJava 会等它完成后复用。
                if (JavaInstaller.ensureJava(major, null) != null) {
                    ok++;
                }
            }
            lastResult = "预补 " + ok + "/" + missing.size() + " 份 Java 成功";
        } catch (Exception ex) {
            // 预补是锦上添花，任何异常都吞掉，绝不影响启动器主流程
            lastResult = "预补出错（不影响启动）: " + ex.getMessage();
            System.err.println("[java-prewarm] " + lastResult);
        }
    }

    /**
     * 算出已安装游戏「需要但本机 GBL 运行时还没有」的 Java 主版本集合（去重、升序）。
     *
     * <p>只读磁盘元数据，不发网络。每个版本的 javaVersion.majorVersion 优先，
     * 读不到时按版本 id 推断（和启动决策的口径一致）。openToLaunch 开关由调用方把关，
     * 这里只管「哪些版本缺 Java」。
     *
     * @return 需要预补的主版本列表（升序、无重复）；本机已装好的不算
     */
    public static List<Integer> missingJavaMajors() {
        Set<Integer> needed = new LinkedHashSet<>();
        for (GameEntry entry : GameScanner.scan()) {
            Integer major = requiredMajorFor(entry.id());
            if (major != null && major > 0) {
                needed.add(major);
            }
        }
        List<Integer> missing = new ArrayList<>();
        for (int major : needed) {
            if (!JavaInstaller.hasJava(major)) {
                missing.add(major);
            }
        }
        java.util.Collections.sort(missing);
        return missing;
    }

    /** 单个版本要求的主版本：读 version.json 的 javaVersion.majorVersion，读不到按 id 推。 */
    private static Integer requiredMajorFor(String versionId) {
        try {
            VersionJson.Meta meta = VersionJson.loadResolved(versionId);
            if (meta != null && meta.javaMajor() != null) {
                return meta.javaMajor();
            }
        } catch (Exception ignored) {
            // 元数据读不到就按 id 推断，别让一个坏版本拖垮整次扫描
        }
        return inferFromId(versionId);
    }

    /** 版本 id → Java 主版本的粗略推断，和 GameLauncher.inferJavaMajor 口径一致。 */
    private static Integer inferFromId(String id) {
        if (id == null) {
            return null;
        }
        String s = id.toLowerCase(java.util.Locale.ROOT);
        try {
            // 形如 1.20.5 / 1.21 / 1.20.1：1.20.5+ 要 21，1.19~1.20.4 要 17
            if (s.startsWith("1.")) {
                String[] parts = s.split("[._-]");
                if (parts.length >= 3) {
                    int minor = Integer.parseInt(parts[1]);
                    int patch = Integer.parseInt(parts[2]);
                    if (minor > 20 || (minor == 20 && patch >= 5)) {
                        return 21;
                    }
                    if (minor >= 17) {
                        return 17;
                    }
                    return 8;
                }
            }
        } catch (NumberFormatException ignored) {
            // 快照版 / 特殊 id（如 25w02a）推不出，返回 null 跳过
        }
        return null;
    }

    /** QA 钩子：最近一次预补结论。 */
    public static String lastResultForTests() {
        return lastResult;
    }

    /** QA 钩子：只算缺失集合不下载，供断言「按需、去重、已装不重复补」。 */
    public static List<Integer> missingJavaMajorsForTests() {
        return missingJavaMajors();
    }
}
