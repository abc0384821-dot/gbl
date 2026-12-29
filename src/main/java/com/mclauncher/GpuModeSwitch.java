package com.mclauncher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 1.7.3：启动游戏时把游戏用的 Java 临时登记为「高性能 GPU」，退出游戏后恢复原值。
 *
 * <p>做法对齐 HMCL 的「使用高性能 GPU 启动游戏」：写 Windows 每应用 GPU 偏好
 * <code>HKCU\Software\Microsoft\DirectX\UserGpuPreferences</code>，值名是 Java 可执行文件绝对路径，
 * 数据是 <code>GpuPreference=2;</code>（1 = 省电 / 集显，2 = 高性能 / 独显）。Windows 会把该进程派到独显；
 * 在 NVIDIA Advanced Optimus 笔记本上，驱动随之把显示模式切到「仅限 GPU」，退出后切回。
 *
 * <p>与 HMCL 的差别（本版用户要求）：
 * <ul>
 *   <li>只在真的有独立显卡的机器上写；没有独显 / 非 Windows 直接不做事（{@link #hasDiscreteGpu()}）。</li>
 *   <li>改之前先读原值，退出游戏后恢复原值（原来是别的偏好就写回原样，原来没有就删掉这个值）。</li>
 *   <li>所有注册表读写都带超时且只调用于后台线程，失败只打日志，绝不阻塞 JavaFX 线程或启动流程。</li>
 *   <li>「启动后关闭启动器」时由独立的小守护进程等游戏退出再恢复，不让偏好留在系统里。</li>
 * </ul>
 *
 * <p><b>1.8.4 修正</b>：之前 {@code arm()} 读到原值已有 {@code GpuPreference=2} 就直接「无需改动」返回，
 * 于是开关<b>两向都没效果</b>（开不写、关不撤）。现在：开＝写高性能并在退出后恢复原值；
 * 关＝把之前写进去的高性能偏好<b>撤掉</b>（{@link #stripHigh} / {@link #disableHigh}），回到系统默认显卡。
 */
public final class GpuModeSwitch {

    /** 1.7.3 指纹：启动游戏自动切独显、退出恢复、设置可关。构建门禁按字节扫，勿改。 */
    public static final String FP_1_7_3_GPU = "GBL 1.7.3 启动游戏自动切仅限GPU退出恢复设置可关";
    static {
        System.err.println("[gpu] " + FP_1_7_3_GPU);
    }

    /** 1.8.4 指纹：关开关撤掉游戏 Java 的高性能 GPU 偏好、开开关启动前写退出后恢复。构建门禁按字节扫，勿改。 */
    public static final String FP_1_8_4_GPU = "GBL 1.8.4 独显开关关时撤掉GPU偏好开时退出恢复";
    static {
        System.err.println("[gpu] " + FP_1_8_4_GPU);
    }

    private static final String REG_EXE = "C:\\Windows\\System32\\reg.exe";
    private static final String REG_KEY =
            "HKCU\\Software\\Microsoft\\DirectX\\UserGpuPreferences";
    private static final String ADAPTER_KEY =
            "HKLM\\SYSTEM\\CurrentControlSet\\Control\\Class\\{4d36e968-e325-11ce-bfc1-08002be10318}";
    private static final String HIGH_TOKEN = "GpuPreference=2";
    private static final String HIGH_VALUE = "GpuPreference=2;";
    private static final long REG_TIMEOUT_MS = 3000L;
    /** 退出后稍等片刻再恢复：别和游戏拆 OpenGL / DWM 恢复合成撞在同一拍（1.7.2 退出卡顿教训）。 */
    private static final long RESTORE_DELAY_MS = 1500L;

    /** 可注入的 reg.exe 执行器，仅供测试；生产走 {@link #runRegDefault}。 */
    public interface RegOps {
        RegResult run(String... args);
    }

    public record RegResult(int code, String out) {
    }

    private static volatile RegOps regOps = GpuModeSwitch::runRegDefault;
    private static volatile Boolean gpuPresentOverride;
    /** 0 = 未探测，1 = 无独显，2 = 有独显。 */
    private static volatile int gpuPresentCache;
    private static final AtomicBoolean noGpuLogged = new AtomicBoolean();

    private GpuModeSwitch() {
    }

    // ------------------------------------------------------------ 测试钩子（Qa173Probe 用）

    public static void setRegOpsForTests173(RegOps ops) {
        regOps = ops == null ? GpuModeSwitch::runRegDefault : ops;
        gpuPresentCache = 0;
        noGpuLogged.set(false);
    }

    public static void setGpuOverrideForTests173(Boolean present) {
        gpuPresentOverride = present;
    }

    public static void resetHooksForTests173() {
        regOps = GpuModeSwitch::runRegDefault;
        gpuPresentOverride = null;
        gpuPresentCache = 0;
        noGpuLogged.set(false);
    }

    public static Params parseRegDataForTests173(String out) {
        return new Params(parseRegValue(out));
    }

    public record Params(String value) {
    }

    public static String mergeHighForTests173(String original) {
        return mergeHigh(original);
    }

    /** 1.8.4 测试钩子：关开关时把原值里的 {@code GpuPreference=…} 片段剥掉（Qa184Probe 用）。 */
    public static String stripHighForTests184(String original) {
        return stripHigh(original);
    }

    public static boolean looksDiscreteForTests173(String adapter) {
        return looksDiscrete(adapter);
    }

    // ------------------------------------------------------------ 查询 / 执行

    public static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /**
     * 这台机器是否有可切换的独立显卡（NVIDIA / AMD 独显 / Intel Arc 独显）。结果缓存。
     * 只有非 Windows 或没独显才返回 false；普通核显笔记本不会去碰注册表。
     */
    public static boolean hasDiscreteGpu() {
        Boolean injected = gpuPresentOverride;
        if (injected != null) {
            return injected;
        }
        int cached = gpuPresentCache;
        if (cached != 0) {
            return cached == 2;
        }
        boolean found = detectDiscreteGpu();
        gpuPresentCache = found ? 2 : 1;
        if (!found && noGpuLogged.compareAndSet(false, true)) {
            System.err.println("[gpu] 未检测到独立显卡，启动游戏时跳过自动切换");
        }
        return found;
    }

    private static boolean detectDiscreteGpu() {
        if (!isWindows()) {
            return false;
        }
        RegResult r = regOps.run("query", ADAPTER_KEY, "/s", "/v", "DriverDesc");
        if (r.code != 0 || r.out == null || r.out.isEmpty()) {
            System.err.println("[gpu] 显卡列表探测失败（code=" + r.code + "），本次不切换");
            return false;
        }
        for (String name : parseAllRegValues(r.out)) {
            if (looksDiscrete(name)) {
                System.err.println("[gpu] 检测到独立显卡：" + name);
                return true;
            }
        }
        return false;
    }

    private static boolean looksDiscrete(String adapter) {
        if (adapter == null) {
            return false;
        }
        String s = adapter.toUpperCase(Locale.ROOT);
        if (s.contains("MICROSOFT BASIC")) {
            return false;
        }
        if (s.contains("NVIDIA") || s.contains("GEFORCE") || s.contains("QUADRO") || s.contains("TITAN")) {
            return true;
        }
        if (s.contains("RADEON RX") || s.contains("RADEON PRO") || s.contains("RADEON(TM) RX")
                || s.contains("RADEON (TM) RX") || s.contains("FIREPRO")) {
            return true;
        }
        // Intel 独显是 Arc A/B 系列；核显是 Arc(TM) 140T / Graphics，不含 A/B 型号
        return s.contains("ARC(TM) A") || s.contains("ARC(TM) B")
                || s.contains("ARC PRO") || s.contains("ARC(TM) PRO");
    }

    /**
     * 给本次启动登记高性能 GPU 偏好。可在后台线程调用（内部可能起 reg.exe，最长 3 秒超时）。
     * 没独显（仅当 {@code enabled=true}）/ 失败都返回不生效的 {@link Lease}，绝不抛异常。
     *
     * <p>1.8.4：{@code enabled=false}（开关关）不再是一句「什么都不做」——把之前写过的高性能 GPU
     * 偏好<b>撤掉</b>（见 {@link #disableHigh}），这样开关两个方向都有可感知的效果。
     */
    public static Lease arm(Path javaExe, boolean enabled) {
        if (javaExe == null || !isWindows()) {
            return Lease.noop();
        }
        try {
            // 1.8.4：只有「开」才要求独显；「关」＝撤掉之前给这个 Java 写的高性能偏好，
            // 只要在 Windows 上就做（撤销本来就该生效，跟有没有独显无关）。
            if (enabled && !hasDiscreteGpu()) {
                return Lease.noop();
            }
            String exePath = javaExe.toAbsolutePath().normalize().toString();
            RegResult q = regOps.run("query", REG_KEY, "/v", exePath);
            boolean existed;
            String original = null;
            if (q.code == 1) {
                existed = false;
            } else if (q.code == 0) {
                existed = true;
                original = parseRegValue(q.out);
                if (original == null) {
                    System.err.println("[gpu] 读原 GPU 偏好输出异常，本次不切换");
                    return Lease.noop();
                }
            } else {
                System.err.println("[gpu] 查询原 GPU 偏好失败（code=" + q.code + "），本次不切换");
                return Lease.noop();
            }
            if (!enabled) {
                return disableHigh(exePath, existed, original);
            }
            if (existed && hasHighToken(original)) {
                System.err.println("[gpu] 游戏 Java 已是高性能 GPU 偏好，无需改动：" + exePath);
                return Lease.noop();
            }
            String next = mergeHigh(original);
            RegResult w = regOps.run("add", REG_KEY, "/v", exePath, "/t", "REG_SZ",
                    "/d", next, "/f");
            if (w.code != 0) {
                System.err.println("[gpu] 写高性能 GPU 偏好失败（code=" + w.code + "）：" + exePath);
                return Lease.noop();
            }
            System.err.println("[gpu] 已临时切换游戏 Java 到高性能 GPU：" + exePath
                    + "（原值=" + (existed ? original : "无") + "，新值=" + next + "）");
            return new Lease(javaExe, exePath, existed, original);
        } catch (Throwable ex) {
            System.err.println("[gpu] 切换 GPU 偏好异常，跳过：" + ex);
            return Lease.noop();
        }
    }

    private static String parseRegValue(String out) {
        if (out == null) {
            return null;
        }
        for (String line : out.split("\\r?\\n")) {
            int idx = line.indexOf("REG_SZ");
            if (idx < 0) {
                continue;
            }
            String v = line.substring(idx + "REG_SZ".length()).trim();
            return v;
        }
        return null;
    }

    private static List<String> parseAllRegValues(String out) {
        List<String> values = new ArrayList<>();
        for (String line : out.split("\\r?\\n")) {
            int idx = line.indexOf("REG_SZ");
            if (idx < 0) {
                continue;
            }
            String v = line.substring(idx + "REG_SZ".length()).trim();
            if (!v.isEmpty()) {
                values.add(v);
            }
        }
        return values;
    }

    private static boolean hasHighToken(String data) {
        if (data == null) {
            return false;
        }
        for (String t : data.split(";")) {
            if (t.trim().equalsIgnoreCase(HIGH_TOKEN)) {
                return true;
            }
        }
        return false;
    }

    /** 把原值里的 GpuPreference 换成 2（或追加），其余键原样保留。 */
    static String mergeHigh(String original) {
        if (original == null || original.trim().isEmpty()) {
            return HIGH_VALUE;
        }
        List<String> tokens = new ArrayList<>();
        boolean replaced = false;
        for (String raw : original.split(";")) {
            String t = raw.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (t.toLowerCase(Locale.ROOT).startsWith("gpupreference=")) {
                if (!replaced) {
                    tokens.add(HIGH_TOKEN);
                    replaced = true;
                }
                continue;
            }
            tokens.add(t);
        }
        if (!replaced) {
            tokens.add(HIGH_TOKEN);
        }
        return String.join(";", tokens) + ";";
    }

    /**
     * 1.8.4：把原值里所有 {@code GpuPreference=…} 片段去掉，其它 token
     * （如 {@code SwapEffectUpgradeEnable=1}）按分号原样保留。
     *
     * @param original 注册表里的原数据（可为 null / 空）
     * @return 剩余 token 用分号拼回（末尾带分号，与 {@link #mergeHigh} 一致）；
     *         空串表示「没有剩余内容」，调用方应当整个删掉这个注册表值
     */
    static String stripHigh(String original) {
        if (original == null || original.trim().isEmpty()) {
            return "";
        }
        List<String> tokens = new ArrayList<>();
        for (String raw : original.split(";")) {
            String t = raw.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (t.toLowerCase(Locale.ROOT).startsWith("gpupreference=")) {
                continue;
            }
            tokens.add(t);
        }
        if (tokens.isEmpty()) {
            return "";
        }
        return String.join(";", tokens) + ";";
    }

    /**
     * 1.8.4「关开关」：撤掉之前给这个 Java 写过的高性能 GPU 偏好，回到系统默认显卡。
     *
     * <p>不查 {@link #hasDiscreteGpu()}：撤掉偏好本身就是关开关想要的持久结果。
     * 返回 {@link Lease#noop()}（<b>不恢复</b>）——撤掉就是期望状态，退出游戏再写回来
     * 等于开关两向都没效果。
     */
    private static Lease disableHigh(String exePath, boolean existed, String original) {
        if (!existed || !hasHighToken(original)) {
            System.err.println("[gpu] 关开关：游戏 Java 本来就没有高性能 GPU 偏好，无需撤掉：" + exePath);
            return Lease.noop();
        }
        String remain = stripHigh(original);
        RegResult w;
        if (remain == null || remain.isEmpty()) {
            w = regOps.run("delete", REG_KEY, "/v", exePath, "/f");
        } else {
            // 只剩其它 token（如 SwapEffectUpgradeEnable=1）：原样写回，只摘掉 GPU 偏好那一段
            w = regOps.run("add", REG_KEY, "/v", exePath, "/t", "REG_SZ", "/d", remain, "/f");
        }
        if (w.code == 0 || w.code == 1) {
            // code 1 = 要删的值本来就不在（外部已撤掉），按幂等成功算
            System.err.println("[gpu] 关开关：已撤掉游戏 Java 的高性能 GPU 偏好：" + exePath
                    + "（原值=" + original + "）");
        } else {
            System.err.println("[gpu] 关开关：撤掉高性能 GPU 偏好失败（code=" + w.code + "）：" + exePath);
        }
        return Lease.noop();
    }

    // ------------------------------------------------------------ 恢复

    private static void restoreDirect(boolean existed, String original, String exePath) {
        try {
            RegResult r;
            if (existed) {
                r = regOps.run("add", REG_KEY, "/v", exePath, "/t", "REG_SZ",
                        "/d", original == null ? "" : original, "/f");
            } else {
                r = regOps.run("delete", REG_KEY, "/v", exePath, "/f");
            }
            if (r.code == 0 || r.code == 1) {
                // 1 = 要删的值已不在（比如外部已改掉），视为恢复完成
                System.err.println("[gpu] 已恢复游戏 Java 的 GPU 偏好原值：" + exePath
                        + "（原值=" + (existed ? original : "删除临时值") + "）");
            } else {
                System.err.println("[gpu] 恢复 GPU 偏好失败（code=" + r.code + "）：" + exePath);
            }
        } catch (Throwable ex) {
            System.err.println("[gpu] 恢复 GPU 偏好异常：" + ex);
        }
    }

    /**
     * 一次切换的凭据：恢复操作幂等；不生效的租约所有方法都是空操作。
     */
    public static final class Lease {
        private static final Lease NOOP = new Lease(null, "", false, null, false);
        private final Path gameJavaExe;
        private final String exePath;
        private final boolean originalExisted;
        private final String originalValue;
        private final boolean changed;
        private final AtomicBoolean restored = new AtomicBoolean(false);

        private Lease(Path gameJavaExe, String exePath, boolean originalExisted,
                      String originalValue) {
            this(gameJavaExe, exePath, originalExisted, originalValue, true);
        }

        private Lease(Path gameJavaExe, String exePath, boolean originalExisted,
                      String originalValue, boolean changed) {
            this.gameJavaExe = gameJavaExe;
            this.exePath = exePath;
            this.originalExisted = originalExisted;
            this.originalValue = originalValue;
            this.changed = changed;
        }

        static Lease noop() {
            return NOOP;
        }

        public boolean active() {
            return changed;
        }

        /** 立即恢复（幂等；起进程失败 / 取消启动时用）。 */
        public void restore() {
            if (changed && restored.compareAndSet(false, true)) {
                restoreDirect(originalExisted, originalValue, exePath);
            }
        }

        /** 异步恢复：等 delay 毫秒（给驱动落定），恢复调用不占 FX 线程。 */
        public void restoreAsync(long delayMs) {
            if (!changed) {
                return;
            }
            Thread t = new Thread(() -> {
                try {
                    if (delayMs > 0) {
                        Thread.sleep(delayMs);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                restore();
            }, "gbl-gpu-restore");
            t.setDaemon(true);
            t.start();
        }

        /** 游戏退出后的延时恢复（1.5 秒，避开游戏拆上下文的尖峰）。 */
        public void restoreAfterExit() {
            restoreAsync(RESTORE_DELAY_MS);
        }

        /**
         * 「启动后关闭启动器」专用：起一个无窗口小守护进程等游戏进程退出后恢复，
         * 因为启动器 JVM 这时会先退出，里面的守护线程活不到游戏结束。
         */
        public boolean spawnWatchdog(long gamePid) {
            if (!changed || gameJavaExe == null || gamePid <= 0) {
                return false;
            }
            try {
                String cp = resolveHelperClasspath();
                if (cp == null) {
                    System.err.println("[gpu] 定位启动器 jar 失败，无法起恢复守护");
                    return false;
                }
                Path javaw = gameJavaExe.resolveSibling("javaw.exe");
                Path helperJava = Files.isRegularFile(javaw) ? javaw : gameJavaExe;
                String origB64 = Base64.getEncoder().encodeToString(
                        (originalValue == null ? "" : originalValue).getBytes(StandardCharsets.UTF_8));
                List<String> cmd = new ArrayList<>();
                cmd.add(helperJava.toString());
                cmd.add("-cp");
                cmd.add(cp);
                cmd.add("com.mclauncher.GpuModeSwitch$RestoreWatch");
                cmd.add(Long.toString(gamePid));
                cmd.add(exePath);
                cmd.add(originalExisted ? "1" : "0");
                cmd.add(origB64);
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                pb.redirectInput(ProcessBuilder.Redirect.DISCARD);
                pb.start();
                return true;
            } catch (Throwable ex) {
                System.err.println("[gpu] 起恢复守护失败，改为当前进程兜底：" + ex);
                return false;
            }
        }
    }

    // ------------------------------------------------------------ 无窗口恢复守护（独立 JVM）

    public static final class RestoreWatch {
        private RestoreWatch() {
        }

        public static void main(String[] args) {
            try {
                if (args.length < 4) {
                    return;
                }
                long pid = Long.parseLong(args[0]);
                String exePath = args[1];
                boolean existed = "1".equals(args[2]);
                String original = new String(Base64.getDecoder().decode(args[3]),
                        StandardCharsets.UTF_8);
                while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                    Thread.sleep(500);
                }
                Thread.sleep(RESTORE_DELAY_MS);
                restoreDirect(existed, original, exePath);
            } catch (Throwable ignored) {
                // 守护失败不影响游戏；只尽量把注册表恢复
            }
        }
    }

    // ------------------------------------------------------------ reg.exe 执行

    /**
     * 找启动器自己的 jar 作为恢复守护的 classpath。jpackage 便携版优先：从
     * {@code jpackage.app-path}（GBL\GBL.exe）推到同级的 {@code app/mc-launcher.jar}，
     * 不依赖模块化启动时 CodeSource 指向哪里；开发期（target/classes）退回 CodeSource。
     */
    static String resolveHelperClasspath() {
        try {
            String appPath = System.getProperty("jpackage.app-path");
            if (appPath != null && !appPath.isEmpty()) {
                Path exe = Paths.get(appPath);
                Path dir = exe.getParent();
                if (dir != null) {
                    Path jar = dir.resolve("app").resolve("mc-launcher.jar");
                    if (Files.isRegularFile(jar)) {
                        return jar.toString();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            var cs = GpuModeSwitch.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null
                    && "file".equals(cs.getLocation().getProtocol())) {
                return Paths.get(cs.getLocation().toURI()).toString();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static RegResult runRegDefault(String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(REG_EXE);
        for (String a : args) {
            if (a != null) {
                cmd.add(a);
            }
        }
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            Process proc = p;
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (out.size() < 1 << 20) {
                            out.write(buf, 0, n);
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "gbl-gpu-reg-reader");
            reader.setDaemon(true);
            reader.start();
            boolean done = p.waitFor(REG_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroyForcibly();
                return new RegResult(-1, out.toString(StandardCharsets.ISO_8859_1));
            }
            reader.join(200);
            int code = p.exitValue();
            return new RegResult(code, out.toString(StandardCharsets.ISO_8859_1));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            if (p != null) {
                p.destroyForcibly();
            }
            return new RegResult(-1, "");
        } catch (Throwable ex) {
            if (p != null) {
                p.destroyForcibly();
            }
            return new RegResult(-1, "");
        }
    }
}
