package com.mclauncher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 设置持久化（v0.2 第一批字段：外观 + 窗口行为）。
 *
 * <p>配置落在 {@code ~/.gbl/config.json}，带 {@code schemaVersion}。读取按「宽容」处理：
 * <ul>
 *   <li>缺字段 → 用默认值（以后加设置不会让老配置报错）</li>
 *   <li>未知字段 → 忽略（老版本读到新配置不会崩）</li>
 *   <li>坏 JSON → 整份降级为默认值，并把 {@link #configCorrupted()} 置 true 给界面提示</li>
 * </ul>
 *
 * <p>不引第三方 JSON 依赖：这批字段全是标量，自带的极简读写（内部 Json）够用，
 * 等要塞链表（下载源、模组列表）时再换正式解析器。
 *
 * <p>不可变：改一项走 {@code withXxx} 拿新实例，界面持有的是当前那份。
 */
public final class SettingsStore {

    /** 配置格式版本。以后字段结构变了 +1，识别不出来就当默认值兜底。 */
    public static final int SCHEMA_VERSION = 1;

    /**
     * 一次写盘最多试几遍。连点开关时 Windows 偶发抢写，重试吸收掉，
     * 不该让顶栏胶囊为此翻红——「已保存」变红是要真保存失败才该有的反馈。
     */

    /** 设置所在的目录与文件名。 */
    private static final Path FILE =
            Paths.get(System.getProperty("user.home"), ".gbl", "config.json");

    /** 主题模式。「跟随系统」会把系统深浅色翻译成实际生效的那套 token。 */
    public enum ThemeMode { SYSTEM, LIGHT, DARK }

    /**
     * 下载源（v0.7.0）：官方直连或 BMCLAPI 国内镜像。
     *
     * <p>只作用于 Mojang 那几个域名（{@link Mirror} 规则表），Modrinth 与加载器 meta
     * 不走镜像。缺省 {@link #OFFICIAL}——老配置没有这个键时宽容读取消，不报错。
     */
    public enum DownloadSource {
        OFFICIAL("官方"),
        BMCLAPI("BMCLAPI 镜像"),
        // 1.8.1「自动选择」：必须追加在最后，OFFICIAL / BMCLAPI 的 ordinal 与老配置、老 UI 下标保持一致
        AUTO("自动选择");

        private final String label;

        DownloadSource(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        /** 1.8.1 生效值：AUTO 解析成官方 / BMCLAPI 里更快的那一路；其余原样返回。 */
        public DownloadSource effective() {
            return this == AUTO ? DownloadSourceResolver.effective() : this;
        }
    }

    /**
     * 实例隔离策略（版本隔离）。1.8.3 起是<b>实时策略</b>（照 HMCL 的运行目录口径）：实例隔离与否
     * 由「当前设置 + 实例本身」每次启动 / 每次读取时实时算出，切档立即生效，不再有「已隔离的实例
     * 保持不变」这种粘性状态（那会让三档在游戏里表现一模一样，见 {@link InstanceIsolation}）。
     *
     * <p>ALL → 所有合法实例都用自己的版本目录；MODDED → 只有可装模组的实例隔离，其余用公共目录；
     * NONE → 全部用公共 {@code .minecraft}。实例第一次「变成隔离」时会把公共目录下的旧存档 / 模组 /
     * 配置复制一份进它的版本目录（只复制、不移动、不覆盖已有），所以不会出现「打开游戏看不到存档」。
     */
    public enum InstanceIsolation {
        ALL("隔离所有实例", "所有实例都用各自的版本目录（versions/<id>）；切换后立即生效，首次隔离会把公共目录的存档 / 模组 / 配置复制一份"),
        MODDED("隔离模组实例", "装了模组加载器的实例用各自的版本目录，其余用公共目录；切换后立即生效"),
        NONE("不隔离实例", "所有实例都用公共目录（.minecraft）；切换后立即生效，已复制到实例目录的数据保留不动");

        private final String label;
        private final String hint;

        InstanceIsolation(String label, String hint) {
            this.label = label;
            this.hint = hint;
        }

        /** 选项标题（设置页三张卡片的主文案）。 */
        public String label() {
            return label;
        }

        /** 选项副标（一句话说明这一档对什么生效，含「切换后立即生效」）。 */
        public String hint() {
            return hint;
        }
    }

    /**
     * 1.7 下载中心：代理模式。AUTO = 沿用原先的全自动选路（系统代理 / 本机端口竞速），
     * HTTP / SOCKS5 = 用户手动指定的代理，DIRECT = 强制直连（不探测任何代理）。
     */
    public enum ProxyMode {
        AUTO("自动"), HTTP("HTTP 代理"), SOCKS5("SOCKS5 代理"), DIRECT("直连");

        private final String label;

        ProxyMode(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private final ThemeMode theme;
    private final boolean reduceMotion;
    private final boolean closeToTray;
    /** 游戏列表里当前选中的那个游戏（文件夹 id）；null 表示没选。 */
    private final String currentGame;
    /**
     * 1.8.1 用户选择的下载源（可以是 {@link DownloadSource#AUTO}）：落盘与设置页下拉显示读它。
     */
    private final DownloadSource downloadSourceSetting;
    /**
     * 1.8.1 生效下载源：只会是 OFFICIAL / BMCLAPI（AUTO 在构造期就解析掉了）。
     * 服务层（{@link Mirror} 等）只读这个，切源即生效、不用重启。
     */
    private final DownloadSource downloadSource;
    /**
     * 实例隔离策略：1.8.3 起为实时策略——实例是否隔离由它 + 实例本身每次实时算出，切档立即生效
     * （见 {@link InstanceIsolation#shouldIsolate(SettingsStore.InstanceIsolation, String)}）。
     */
    private final InstanceIsolation instanceIsolation;
    /**
     * CurseForge API Key（用户可在设置页粘贴）。
     * 优先级低于本地 {@code ~/.gbl/curseforge.key} 文件、高于 {@link CurseForgeClient#DEFAULT_API_KEY} 内置兜底——
     * 让普通用户不必改文件也能用自己的 key（0.8.5）。
     */
    private final String cfApiKey;
    /**
     * 手动指定的 Java 可执行文件路径（0.8.6）。空串 = 没指定，走自动探测。
     *
     * <p>存进来只为了 {@code GameLauncher.javaFor} 有个落点：干净机器上探不到系统 Java 时，
     * 那句「去设置里手动指定一个 Java 路径」以前指向一个不存在的设置项。
     * 本轮只落字段，设置页输入框由下一轮串行补（ShellView 本轮不可改）。
     */
    private final String javaPath;
    /** 上一次读取时配置不是合法 JSON（已按默认值兜住，界面上给一句提示）。 */
    private final boolean configCorrupted;
    /** 1.7 下载中心：下载限速（KB/s，0 = 不限速）。对游戏 / 模组 / 整合包 / 资源统一生效。 */
    private final int speedLimitKbps;
    /** 1.7 下载中心：代理模式（自动 / 手动 HTTP / 手动 SOCKS5 / 直连）。 */
    private final ProxyMode proxyMode;
    /** 1.7 下载中心：手动代理地址 host:port（HTTP / SOCKS5 模式使用）。 */
    private final String proxyHostPort;

    /** 开机自启（0.9.6）：true 时写 HKCU Run 键，登录后静默挂托盘。默认关。 */
    private final boolean launchOnBoot;
    /** 自动更新（0.9.6）：开则启动后异步查一次更新；关则完全不查。默认开。 */
    private final boolean autoUpdate;
    /** 分配给游戏的最大内存（MB）（0.9.6）。默认 2048。手动模式的目标值，永久保值。 */
    private final int gameMemoryMb;
    /** 游戏内存是否自动分配（1.4.5）：默认 true；老配置缺键按 true，手动值仍完整保留。 */
    private final boolean gameMemoryAuto;
    /** 同时下载的最大并发数（0.9.6）。默认 4。 */
    private final int maxConcurrentDownloads;
    /** 启动游戏后是否关闭启动器（0.9.6）。默认关。 */
    private final boolean closeAfterLaunch;
    /**
     * 按钮特效（1.0.7）：true 时点按钮播 HMCL 式涟漪。默认开。
     *
     * <p>与 {@link #reduceMotion} 正交：那个只管切页淡入淡出，这个只管按钮涟漪。
     * 关掉它不影响别的动效，两边开关互不干涉。
     */
    private final boolean buttonEffects;
    /**
     * 自动下载缺失的 Java（1.1.2）：开启时，游戏需要但本机没有精确主版本 Java 会自动下载安装；
     * 关闭时退回旧的「用更高版本凑合」行为。老配置缺键默认开，默认 true。
     */
    private final boolean autoDownloadJava;
    /**
     * 启动游戏时自动切换高性能 GPU（1.7.3）：默认开；非 Windows / 没有独显自动跳过。
     * 写的是 Windows 每应用 GPU 偏好，退出游戏后恢复原值，见 {@link GpuModeSwitch}。
     */
    private final boolean autoGpuSwitch;

    /**
     * 1.5.6 加速链路总闸：资源下载走「官方优先 + 镜像兜底」的新引擎。
     *
     * <p>默认<b>开</b>（老配置缺键也按开）：这一版的主力提速就是它，缺省关掉等于新版本白升级。
     * 用户显式写 {@code false} 或设环境变量 {@code GBL_TURBO=off} 才回退到旧的双源竞速实现，
     * 退路留着是为了现场出问题能一键回到已知可用的老路径。
     */
    private final boolean turbo;

    /**
     * 1.5.6 流水线开关：库 / 资源 / 通道探测并发跑，资源不再等 jar 落地。
     *
     * <p>默认<b>关</b>。并发编排改的是版本准备的执行顺序，一旦某个环境上有隐性依赖
     * （比如某类整合包的库必须按特定顺序解压），并发会把它变成难以复现的偶发失败。
     * 所以先默认关、用 {@code GBL_TURBO_PIPELINE=on} 或设置项打开，跑稳了再谈默认开。
     */
    private final boolean pipeline;

    /**
     * 1.6 音效闸门：游戏进程活着的时候暂停补音效（默认<b>开</b>）。
     *
     * <p>为什么默认开：26.4 的 {@code minecraft/sounds/} 占 366.4 MB / 79.1%，是唯一
     * 「缺了不影响启动」的一类。后台补音效正好撞上游戏建图集抢磁盘的那几十秒，
     * 机械盘上会把首帧顶出去。关掉即恢复「后台一直补」（{@link com.mclauncher.turbo.SoundGate}）。
     */
    private final boolean deferSounds;

    /** {@link #get()} 缓存的当前配置实例（懒加载）。 */
    private static volatile SettingsStore instance;

    private SettingsStore(ThemeMode theme, boolean reduceMotion, boolean closeToTray,
                          String currentGame, DownloadSource downloadSourceSetting,
                          String cfApiKey, String javaPath, boolean configCorrupted,
                          boolean launchOnBoot, boolean autoUpdate, int gameMemoryMb,
                          boolean gameMemoryAuto, int maxConcurrentDownloads, boolean closeAfterLaunch,
                          boolean buttonEffects, boolean autoDownloadJava,
                          boolean turbo, boolean pipeline, boolean deferSounds,
                          InstanceIsolation instanceIsolation) {
        this(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting, cfApiKey, javaPath,
                configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava,
                turbo, pipeline, deferSounds, 0, ProxyMode.AUTO, "", instanceIsolation);
    }

    /** 1.7 完整构造：在老 19 参基础上追加限速 / 代理三字段（老调用点走上面那个构造，自动取默认）。 */
    private SettingsStore(ThemeMode theme, boolean reduceMotion, boolean closeToTray,
                          String currentGame, DownloadSource downloadSourceSetting,
                          String cfApiKey, String javaPath, boolean configCorrupted,
                          boolean launchOnBoot, boolean autoUpdate, int gameMemoryMb,
                          boolean gameMemoryAuto, int maxConcurrentDownloads, boolean closeAfterLaunch,
                          boolean buttonEffects, boolean autoDownloadJava,
                          boolean turbo, boolean pipeline, boolean deferSounds,
                          int speedLimitKbps, ProxyMode proxyMode, String proxyHostPort,
                          InstanceIsolation instanceIsolation) {
        this(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting, cfApiKey, javaPath,
                configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava,
                turbo, pipeline, deferSounds, speedLimitKbps, proxyMode, proxyHostPort, true,
                instanceIsolation);
    }

    /** 1.7.3 完整构造：在 1.7 的 22 参基础上追加自动切 GPU 开关。 */
    private SettingsStore(ThemeMode theme, boolean reduceMotion, boolean closeToTray,
                          String currentGame, DownloadSource downloadSourceSetting,
                          String cfApiKey, String javaPath, boolean configCorrupted,
                          boolean launchOnBoot, boolean autoUpdate, int gameMemoryMb,
                          boolean gameMemoryAuto, int maxConcurrentDownloads, boolean closeAfterLaunch,
                          boolean buttonEffects, boolean autoDownloadJava,
                          boolean turbo, boolean pipeline, boolean deferSounds,
                          int speedLimitKbps, ProxyMode proxyMode, String proxyHostPort,
                          boolean autoGpuSwitch, InstanceIsolation instanceIsolation) {
        this.theme = theme;
        this.reduceMotion = reduceMotion;
        this.closeToTray = closeToTray;
        this.currentGame = currentGame;
        // 1.8.1：downloadSourceSetting = 用户选的（可含 AUTO）；downloadSource = 解析后的生效值
        this.downloadSourceSetting = downloadSourceSetting == null
                ? DownloadSource.OFFICIAL : downloadSourceSetting;
        this.downloadSource = this.downloadSourceSetting.effective();
        this.instanceIsolation = instanceIsolation == null ? InstanceIsolation.MODDED : instanceIsolation;
        this.cfApiKey = cfApiKey;
        this.javaPath = javaPath == null ? "" : javaPath;
        this.configCorrupted = configCorrupted;
        this.launchOnBoot = launchOnBoot;
        this.autoUpdate = autoUpdate;
        this.gameMemoryMb = gameMemoryMb;
        this.gameMemoryAuto = gameMemoryAuto;
        this.maxConcurrentDownloads = maxConcurrentDownloads;
        this.closeAfterLaunch = closeAfterLaunch;
        this.buttonEffects = buttonEffects;
        this.autoDownloadJava = autoDownloadJava;
        this.turbo = turbo;
        this.pipeline = pipeline;
        this.deferSounds = deferSounds;
        this.speedLimitKbps = Math.max(0, speedLimitKbps);
        this.proxyMode = proxyMode == null ? ProxyMode.AUTO : proxyMode;
        this.proxyHostPort = proxyHostPort == null ? "" : proxyHostPort.trim();
        this.autoGpuSwitch = autoGpuSwitch;
    }

    /**
     * 复制式修改的公共出口（1.5.6 起才有）。
     *
     * <p>加这两个字段之前，每个 {@code withXxx} 都直接调 18 个参数的构造函数，改一个字段要动
     * 十几处签名；把「保持 turbo / pipeline 不变」这件事收敛到这里，以后再加字段只改这一个方法，
     * 也就不会出现「用户开了 pipeline，切个主题就被重置回默认」这种静默丢设置的问题。
     */
    private SettingsStore copy(ThemeMode theme, boolean reduceMotion, boolean closeToTray,
                               String currentGame, DownloadSource downloadSourceSetting,
                               String cfApiKey, String javaPath, boolean configCorrupted,
                               boolean launchOnBoot, boolean autoUpdate, int gameMemoryMb,
                               boolean gameMemoryAuto, int maxConcurrentDownloads,
                               boolean closeAfterLaunch, boolean buttonEffects, boolean autoDownloadJava,
                               InstanceIsolation instanceIsolation) {
        return new SettingsStore(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb,
                gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects,
                autoDownloadJava, turbo, pipeline, deferSounds,
                speedLimitKbps, proxyMode, proxyHostPort, autoGpuSwitch, instanceIsolation);
    }

    /**
     * 1.5.6 加速链路总闸（资源新引擎）。
     *
     * <p>{@link com.mclauncher.turbo.TurboConfig} 会读它，但环境变量 {@code GBL_TURBO=off}
     * 优先于这里的值——现场要能把机器一键拉回老实现。
     */
    public boolean turbo() {
        return turbo;
    }

    /** 1.5.6 流水线开关（默认关）。真正生效还要求总闸也开着，见 {@code TurboConfig#pipelineEnabled()}。 */
    public boolean pipeline() {
        return pipeline;
    }

    /**
     * 1.6 音效闸门（默认开）：游戏运行时暂停补音效，退出即刻续。
     * 关掉 = 恢复「后台一直补」的行为，见 {@link com.mclauncher.turbo.SoundGate}。
     */
    public boolean deferSoundsWhilePlaying() {
        return deferSounds;
    }

    /** 换音效闸门开关（1.6）。同值不换新实例。 */
    public SettingsStore withDeferSoundsWhilePlaying(boolean on) {
        return on == deferSounds ? this
                : new SettingsStore(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb,
                        gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects,
                        autoDownloadJava, turbo, pipeline, on, speedLimitKbps, proxyMode, proxyHostPort,
                        autoGpuSwitch, instanceIsolation);
    }

    /** 换加速链路总闸。同值不换新实例（沿用 withXxx 的一贯口径）。 */
    public SettingsStore withTurbo(boolean on) {
        return on == turbo ? this
                : new SettingsStore(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb,
                        gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects,
                        autoDownloadJava, on, pipeline, deferSounds, speedLimitKbps, proxyMode, proxyHostPort,
                        autoGpuSwitch, instanceIsolation);
    }

    /** 换流水线开关。同值不换新实例。 */
    public SettingsStore withPipeline(boolean on) {
        return on == pipeline ? this
                : new SettingsStore(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb,
                        gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects,
                        autoDownloadJava, turbo, on, deferSounds, speedLimitKbps, proxyMode, proxyHostPort,
                        autoGpuSwitch, instanceIsolation);
    }

    /** 出厂设置：跟随系统 / 有动效 / 按钮特效开 / 关闭即退出 / 没选游戏 / 官方下载源 / 无 CF key / 不指定 Java。 */
    public static SettingsStore defaults() {
        return new SettingsStore(ThemeMode.SYSTEM, false, false, null, DownloadSource.OFFICIAL,
                null, "", false, false, true, 2048, true, 4, false, true, true, true, false, true,
                InstanceIsolation.MODDED);
    }

    /**
     * 单例出口：服务层（没有 SettingsStore 实例）读当前配置用。首次调用落一份并缓存，
     * 之后每次返回同一份——配置变更走 {@code withXxx} + {@code save}，需要时重新 {@link #load()}。
     */
    /**
     * 1.7：界面保存完设置后把新实例同步给服务层。此前服务层（限速 / 代理 / 并发数）读的
     * {@link #get()} 是首次加载的旧快照，设置页改了要重启才生效；现在 commit 后立即发布。
     */
    public static void publish(SettingsStore updated) {
        if (updated != null) {
            instance = updated;
        }
    }

    public static SettingsStore get() {
        SettingsStore current = instance;
        if (current == null) {
            synchronized (SettingsStore.class) {
                current = instance;
                if (current == null) {
                    instance = current = load();
                }
            }
        }
        return current;
    }

    /**
     * 读配置。文件不存在、读不到、解析失败都返回默认值，绝不因为配置把启动器卡在启动阶段——
     * 用户第一次跑本来就没有配置文件，这必须是正常路径。
     */
    public static SettingsStore load() {
        Map<String, Object> map = readObject();
        if (map == null) {
            return new SettingsStore(ThemeMode.SYSTEM, false, false, null,
                    DownloadSource.OFFICIAL, null, "", true, false, true, 2048, true, 4, false, true, true,
                    true, false, true, InstanceIsolation.MODDED);
        }
        return new SettingsStore(
                parseTheme(map.get("theme")),
                parseBool(map, "reduceMotion"),
                parseBool(map, "closeToTray"),
                parseString(map, "currentGame"),
                parseSource(map.get("downloadSource")),
                parseString(map, "cfApiKey"),
                parseJavaPath(map.get("javaPath")),
                false,
                parseBool(map, "launchOnBoot"),
                parseBoolDefaultTrue(map, "autoUpdate"),   // 0.9.9 r6：老配置缺键默认开
                parseInt(map, "gameMemoryMb", 2048),
                parseBoolDefaultTrue(map, "gameMemoryAuto"),   // 1.4.5：老配置缺键默认自动，手动值原样保留
                parseInt(map, "maxConcurrentDownloads", 4),
                parseBool(map, "closeAfterLaunch"),
                parseBoolDefaultTrue(map, "buttonEffects"),   // 1.0.7：老配置缺键默认开
                parseBoolDefaultTrue(map, "autoDownloadJava"),   // 1.1.2：老配置缺键默认开
                parseBoolDefaultTrue(map, "turbo"),   // 1.5.6：老配置缺键默认开（新引擎是默认路径）
                parseBool(map, "pipeline"),   // 1.5.6：老配置缺键默认关（并发编排先不默认启用）
                parseBoolDefaultTrue(map, "deferSounds"),   // 1.6：老配置缺键默认开（别跟游戏抢磁盘）
                parseInt(map, "speedLimitKbps", 0),
                parseProxyMode(map.get("proxyMode")),
                parseStringDefaultEmpty(map, "proxyHostPort"),
                parseBoolDefaultTrue(map, "autoGpuSwitch"),   // 1.7.3：老配置缺键默认开
                parseInstanceIsolation(map.get("instanceIsolation")));   // 1.8.1：缺键 / 认不出 → 隔离模组实例
    }

    public ThemeMode theme() {
        return theme;
    }

    /** 切页淡入淡出这类动效的开关（无障碍：系统里开「减少动态效果」就该跟着关）。 */
    public boolean reduceMotion() {
        return reduceMotion;
    }

    public boolean closeToTray() {
        return closeToTray;
    }

    /** 开机自启：true 时登录后静默挂托盘。 */
    public boolean isLaunchOnBoot() {
        return launchOnBoot;
    }

    /** 自动更新总开关：true 时启动后异步查一次更新。 */
    public boolean isAutoUpdate() {
        return autoUpdate;
    }

    /** 分配给游戏的最大内存（MB）。手动模式的目标值，自动模式下不读它。 */
    public int gameMemoryMb() {
        return gameMemoryMb;
    }

    /** 游戏内存是否自动分配（1.4.5）：默认 true，老配置缺键也按 true。 */
    public boolean gameMemoryAuto() {
        return gameMemoryAuto;
    }

    /** 换游戏内存分配模式（1.4.5）。同值返回 this，沿用 withCfApiKey 口径。 */
    public SettingsStore withGameMemoryAuto(boolean on) {
        return on == gameMemoryAuto ? this
                : copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb,
                        on, maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 同时下载的最大并发数。 */
    public int maxConcurrentDownloads() {
        return maxConcurrentDownloads;
    }

    /** 启动游戏后是否关闭启动器。 */
    public boolean isCloseAfterLaunch() {
        return closeAfterLaunch;
    }

    /**
     * 按钮特效（1.0.7）：true 时点按钮播涟漪动画。
     *
     * <p>与 {@link #reduceMotion()} 正交：这个只管按钮涟漪，那个只管切页淡入淡出。
     */
    public boolean buttonEffects() {
        return buttonEffects;
    }

    /**
     * 游戏列表里当前选中的游戏 id（文件夹名），没选或那个游戏已经不在了时为 null。
     *
     * <p>不在这里判断「那个目录还在不在」：配置该是配置，磁盘状态该由扫描结果决定，
     * 界面拿到两次结果对一对就行，别让持久化层去碰文件系统。
     */
    public String currentGame() {
        return currentGame;
    }

    /** 下载源（生效值）：官方直连或 BMCLAPI 镜像。AUTO 已在构造期解析掉，这里恒为二者的一个。 */
    public DownloadSource downloadSource() {
        return downloadSource;
    }

    /** 1.8.1 用户选择的下载源（可含 {@link DownloadSource#AUTO}）：设置页下拉显示 / 落盘 / 诊断用。 */
    public DownloadSource downloadSourceSetting() {
        return downloadSourceSetting;
    }

    /** 1.8.1 实例隔离策略（1.8.2：对已有实例也立即生效，旧数据复制到各自目录）。 */
    public InstanceIsolation instanceIsolation() {
        return instanceIsolation;
    }

    /** CurseForge API Key（设置页粘贴的）；null/空表示没配，由调用方回落到内置兜底 key。 */
    public String cfApiKey() {
        return cfApiKey;
    }

    /**
     * 手动指定的 Java 可执行文件路径；**永远不为 null**，没指定就是空串。
     * {@code GameLauncher.javaFor} 拿它当最高优先级候选。
     */
    public String javaPath() {
        return javaPath;
    }

    /**
     * 静态便利出口：服务层（没有 SettingsStore 实例）取手动指定的 Java 路径。
     *
     * <p>task 里写的 {@code SettingsStore.javaPath()} 与本类的实例 getter 同名会冲突
     * （Java 不允许同签名的静态 + 实例方法），故静态的那个改名为
     * {@code configuredJavaPath()}；实例 getter 仍严格叫 {@code javaPath()}。
     * 每次启动读一次配置，宽容读取天然兼容老 config。
     */
    public static String configuredJavaPath() {
        try {
            return load().javaPath();
        } catch (RuntimeException ex) {
            System.err.println("[settings] 读 javaPath 失败，按未指定处理: " + ex);
            return "";
        }
    }

    public boolean configCorrupted() {
        return configCorrupted;
    }

    /** 自动下载缺失 Java 的开关（1.1.2）：默认开，老配置缺键也按开处理。 */
    public boolean isAutoDownloadJava() {
        return autoDownloadJava;
    }

    /**
     * 静态便利出口：服务层（没有 SettingsStore 实例）读「要不要自动下载 Java」。
     * 跟 {@link #configuredJavaPath()} 一样每次现读配置，宽容兼容老 config.json。
     */
    public static boolean autoDownloadEnabled() {
        try {
            return load().autoDownloadJava;
        } catch (RuntimeException ex) {
            System.err.println("[settings] 读 autoDownloadJava 失败，按开启处理: " + ex);
            return true;
        }
    }

    /** 换自动下载 Java 开关（1.1.2）。同值不换新实例。 */
    public SettingsStore withAutoDownloadJava(boolean on) {
        return on == autoDownloadJava ? this
                : copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                        maxConcurrentDownloads, closeAfterLaunch, buttonEffects, on, instanceIsolation);
    }

    /** 启动游戏自动切高性能 GPU 开关（1.7.3）：默认开。同值不换新实例。 */
    public boolean isAutoGpuSwitch() {
        return autoGpuSwitch;
    }

    /** 换启动游戏自动切高性能 GPU 开关（1.7.3）。 */
    public SettingsStore withAutoGpuSwitch(boolean on) {
        return on == autoGpuSwitch ? this
                : new SettingsStore(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb,
                        gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects,
                        autoDownloadJava, turbo, pipeline, deferSounds, speedLimitKbps, proxyMode,
                        proxyHostPort, on, instanceIsolation);
    }

    public SettingsStore withTheme(ThemeMode mode) {
        return copy(mode, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    public SettingsStore withReduceMotion(boolean on) {
        return copy(theme, on, closeToTray, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    public SettingsStore withCloseToTray(boolean on) {
        return copy(theme, reduceMotion, on, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 换开机自启开关（0.9.6）。 */
    public SettingsStore withLaunchOnBoot(boolean v) {
        return copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, v, autoUpdate, gameMemoryMb, gameMemoryAuto,
                maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 换自动更新总开关（0.9.6）。 */
    public SettingsStore withAutoUpdate(boolean v) {
        return copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, launchOnBoot, v, gameMemoryMb,
                gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 换游戏最大内存（MB）（0.9.6）。 */
    public SettingsStore withGameMemoryMb(int v) {
        return copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, v,
                gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 换同时下载最大并发数（0.9.6）。 */
    public SettingsStore withMaxConcurrentDownloads(int v) {
        return copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                v, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 换启动游戏后是否关闭启动器（0.9.6）。 */
    public SettingsStore withCloseAfterLaunch(boolean v) {
        return copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                maxConcurrentDownloads, v, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /**
     * 换按钮特效开关（1.0.7）：true = 点按钮播涟漪。
     *
     * <p>语义与开关一致（不用取反）：这跟 {@link #withReduceMotion} 那条「开关=有动效 /
     * 数据=减少动效」的历史坑不同，这里开关和数据说的是同一件事。
     */
    public SettingsStore withButtonEffects(boolean v) {
        return copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                maxConcurrentDownloads, closeAfterLaunch, v, autoDownloadJava, instanceIsolation);
    }

    /** 换 CurseForge API Key（设置页粘贴）。同值不换新实例。 */
    public SettingsStore withCfApiKey(String key) {
        String trimmed = (key == null || key.isBlank()) ? null : key.trim();
        return java.util.Objects.equals(trimmed, cfApiKey) ? this
                : copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        trimmed, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                        maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 换当前游戏。传 null / 空串表示「取消选中」。 */
    public SettingsStore withCurrentGame(String gameId) {
        String trimmed = (gameId == null || gameId.isBlank()) ? null : gameId;
        // 值没变就返回自己：界面拿它去跑「要不要写盘」，同值不写能省掉一次无意义的落盘
        return java.util.Objects.equals(trimmed, currentGame) ? this
                : copy(theme, reduceMotion, closeToTray, trimmed, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                        maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 换下载源（含 1.8.1 的 AUTO）。传 null 按官方兜；同值不换新实例（同 {@link #withCurrentGame} 的口径）。 */
    public SettingsStore withDownloadSource(DownloadSource source) {
        DownloadSource want = source == null ? DownloadSource.OFFICIAL : source;
        return want == downloadSourceSetting ? this
                : copy(theme, reduceMotion, closeToTray, currentGame, want,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                        maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 换实例隔离策略（1.8.1）。传 null 按默认「隔离模组实例」兜；同值不换新实例。 */
    public SettingsStore withInstanceIsolation(InstanceIsolation v) {
        InstanceIsolation want = v == null ? InstanceIsolation.MODDED : v;
        return want == instanceIsolation ? this
                : copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                        maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, want);
    }

    /**
     * 换手动指定的 Java 路径（0.8.6）。null / 空串 = 清除，回到自动探测；
     * 同值不换新实例。字段先落地，设置页输入框下一轮串行补。
     */
    public SettingsStore withJavaPath(String path) {
        String want = (path == null || path.isBlank()) ? "" : path.trim();
        return java.util.Objects.equals(want, javaPath) ? this
                : copy(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, want, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb, gameMemoryAuto,
                        maxConcurrentDownloads, closeAfterLaunch, buttonEffects, autoDownloadJava, instanceIsolation);
    }

    /** 1.7 下载中心：下载限速 KB/s，0 = 不限速。 */
    public int speedLimitKbps() {
        return speedLimitKbps;
    }

    /** 1.7 下载中心：换下载限速（KB/s，负数按 0 不限速）。同值不换新实例。 */
    public SettingsStore withSpeedLimitKbps(int kbps) {
        int v = Math.max(0, kbps);
        return v == speedLimitKbps ? this
                : new SettingsStore(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb,
                        gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects,
                        autoDownloadJava, turbo, pipeline, deferSounds, v, proxyMode, proxyHostPort,
                        autoGpuSwitch, instanceIsolation);
    }

    /** 1.7 下载中心：代理模式。 */
    public ProxyMode proxyMode() {
        return proxyMode;
    }

    /** 1.7 下载中心：手动代理地址 host:port（非手动模式时为空串或历史值）。 */
    public String proxyHostPort() {
        return proxyHostPort;
    }

    /** 1.7 下载中心：换代理模式。同值不换新实例。 */
    public SettingsStore withProxyMode(ProxyMode mode) {
        ProxyMode want = mode == null ? ProxyMode.AUTO : mode;
        return want == proxyMode ? this
                : new SettingsStore(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb,
                        gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects,
                        autoDownloadJava, turbo, pipeline, deferSounds, speedLimitKbps, want,
                        proxyHostPort, autoGpuSwitch, instanceIsolation);
    }

    /** 1.7 下载中心：换手动代理地址（null / 空白 → 清空）。同值不换新实例。 */
    public SettingsStore withProxyHostPort(String hostPort) {
        String want = hostPort == null ? "" : hostPort.trim();
        return want.equals(proxyHostPort) ? this
                : new SettingsStore(theme, reduceMotion, closeToTray, currentGame, downloadSourceSetting,
                        cfApiKey, javaPath, configCorrupted, launchOnBoot, autoUpdate, gameMemoryMb,
                        gameMemoryAuto, maxConcurrentDownloads, closeAfterLaunch, buttonEffects,
                        autoDownloadJava, turbo, pipeline, deferSounds, speedLimitKbps, proxyMode,
                        want, autoGpuSwitch, instanceIsolation);
    }

    /**
     * 写回磁盘。目录建不出来、盘只读、写了改名失败都返回 false，由界面提示「保存失败」。
     *
     * <p>一次成功就把真因钉住：连点开关导致胶囊变红是界面层类名攒重复，不在这条写盘路径上
     * （见 ShellView.setStatusClass），别往这里加重试兜底。
     */
    public boolean save() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("schemaVersion", SCHEMA_VERSION);
        map.put("theme", theme.name());
        map.put("reduceMotion", reduceMotion);
        map.put("closeToTray", closeToTray);
        map.put("currentGame", currentGame);
        map.put("downloadSource", downloadSourceSetting.name());   // 1.8.1：落盘用户选的那档（可含 AUTO）
        map.put("cfApiKey", cfApiKey);
        map.put("javaPath", javaPath);
        map.put("launchOnBoot", launchOnBoot);
        map.put("autoUpdate", autoUpdate);
        map.put("gameMemoryMb", gameMemoryMb);
        map.put("gameMemoryAuto", gameMemoryAuto);
        map.put("maxConcurrentDownloads", maxConcurrentDownloads);
        map.put("closeAfterLaunch", closeAfterLaunch);
        map.put("buttonEffects", buttonEffects);
        map.put("autoDownloadJava", autoDownloadJava);
        map.put("autoGpuSwitch", autoGpuSwitch);   // 1.7.3：启动游戏自动切独显（默认开）
        // 1.5.6：两个新开关也落盘。老版本读到这两个键会当未知字段忽略（宽容读），不会报错。
        map.put("turbo", turbo);
        map.put("pipeline", pipeline);
        map.put("deferSounds", deferSounds);   // 1.6：音效闸门（默认为真）
        map.put("speedLimitKbps", speedLimitKbps);   // 1.7：0 = 不限速
        map.put("proxyMode", proxyMode.name());
        map.put("proxyHostPort", proxyHostPort);
        map.put("instanceIsolation", instanceIsolation.name());   // 1.8.2：对已有实例也生效（旧数据会复制一份）
        String text = Json.write(map);
        Path dir = FILE.toAbsolutePath().getParent();
        try {
            if (dir != null) {
                Files.createDirectories(dir);
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("[settings] 建配置目录失败: " + ex);
            return false;
        }
        // 写临时文件再整体改名：别用「截断 + 边写」直写目标文件，
        // 那样别的线程（比如下次启动的读配置）可能读到写到一半的半截 JSON。
        Path tmp = dir.resolve(FILE.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, FILE, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException | FileAlreadyExistsException fallback) {
                // 这套文件系统不支持原子改名（或目标还占着）：退回覆盖式改名，
                // 内容是完整写好的再改，同样不会留下半截配置
                Files.move(tmp, FILE, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException | RuntimeException ignored) {
                // 删不掉就留着，下次写同名覆盖
            }
            System.err.println("[settings] 保存失败: " + ex);
            return false;
        }
    }

    // ---------------------------------------------------------------- 解析

    private static ThemeMode parseTheme(Object raw) {
        if (raw instanceof String) {
            try {
                return ThemeMode.valueOf(((String) raw).trim().toUpperCase());
            } catch (IllegalArgumentException ignored) {
                // 认不出来的枚举值当 SYSTEM：比「界面上显示不出来」安全
            }
        }
        return ThemeMode.SYSTEM;
    }

    private static boolean parseBool(Map<String, Object> map, String key) {
        Object raw = map.get(key);
        return raw instanceof Boolean ? (Boolean) raw : false;
    }

    /**
     * 开关型字段专用——老配置没有这个键时默认开，
     * 免得老用户升级后静默失去该功能（1.0.7 起服务 {@code autoUpdate} 与 {@code buttonEffects}）。
     * 不改全局 parseBool 默认值，其它设置维持「缺键 false」的既有口径。用户显式写 false 仍被尊重。
     */
    private static boolean parseBoolDefaultTrue(Map<String, Object> map, String key) {
        Object raw = map.get(key);
        return raw instanceof Boolean ? (Boolean) raw : true;
    }

    /** 整数字段：缺字段 / 不是数字 → 用默认值 def（宽容读，0.9.6 之前的 config.json 原样加载）。 */
    private static int parseInt(Map<String, Object> map, String key, int def) {
        Object raw = map.get(key);
        return raw instanceof Number ? ((Number) raw).intValue() : def;
    }

    /** 字符串字段：空串当 null 兜，认不出来（或压根没这个字段）就是「没选」。 */
    private static String parseString(Map<String, Object> map, String key) {
        Object raw = map.get(key);
        if (!(raw instanceof String)) {
            return null;
        }
        String text = ((String) raw).trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * Java 路径：老配置**没有这个键**时返回空串，绝不返回 null、绝不触发 configCorrupted。
     * 沿用「缺字段用默认值」的宽容读口径，0.8.6 之前的 config.json 原样能加载。
     */
    private static String parseJavaPath(Object raw) {
        return raw instanceof String text ? text.trim() : "";
    }

    /** 1.7：代理模式，老配置没这个键 / 认不出来 → AUTO。 */
    private static ProxyMode parseProxyMode(Object raw) {
        if (raw instanceof String) {
            String v = ((String) raw).trim().toUpperCase(Locale.ROOT);
            if (v.equals("SOCKS")) {
                v = "SOCKS5";
            }
            try {
                return ProxyMode.valueOf(v);
            } catch (IllegalArgumentException ignored) {
                // 认不出来回自动
            }
        }
        return ProxyMode.AUTO;
    }

    /** 1.7：字符串字段缺键返回空串（不返回 null，界面直接 setText）。 */
    private static String parseStringDefaultEmpty(Map<String, Object> map, String key) {
        Object raw = map.get(key);
        return raw instanceof String ? ((String) raw).trim() : "";
    }

    /** 下载源：老配置没这个键 / 值不认识 → 官方（宽容读，不为一个枚举把整份配置降级）。 */
    private static DownloadSource parseSource(Object raw) {
        if (raw instanceof String) {
            try {
                return DownloadSource.valueOf(((String) raw).trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                // 认不出来当官方：比「界面上显示不出来」安全
            }
        }
        return DownloadSource.OFFICIAL;
    }

    /**
     * 1.8.1 实例隔离策略：**缺键 / 认不出 → MODDED**（与产品默认的选中态一致）。
     *
     * <p>与其它字段「缺键 false」的口径不同，这里缺键要落到默认档，否则新用户和老用户
     * 看到的是两套行为；「恢复默认」走 {@code defaults()}，两者取同一个常量。
     * 1.8.2 起缺省 MODDED 下老配置首次运行会自动隔离其可装模组的实例（旧数据已复制，安全）。
     */
    private static InstanceIsolation parseInstanceIsolation(Object raw) {
        if (raw instanceof String s) {
            try {
                return InstanceIsolation.valueOf(s.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                // 认不出来按默认档：不为一个枚举把整份配置降级
            }
        }
        return InstanceIsolation.MODDED;
    }

    /** 读一份顶层 JSON 对象；读不到或不是对象就返回 null（调用方降级默认值）。 */
    private static Map<String, Object> readObject() {
        String text;
        try {
            if (!Files.isRegularFile(FILE)) {
                return new LinkedHashMap<>();
            }
            text = Files.readString(FILE, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ex) {
            System.err.println("[settings] 读取失败，按默认值兜: " + ex);
            return null;
        }
        try {
            Object parsed = Json.parse(text);
            if (parsed instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) parsed;
                return map;
            }
            return null;
        } catch (RuntimeException ex) {
            System.err.println("[settings] 配置不是合法 JSON，按默认值兜: " + ex);
            return null;
        }
    }

}
