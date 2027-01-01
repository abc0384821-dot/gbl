package com.mclauncher;

import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import javafx.application.ConditionalFeature;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Control;
import javafx.scene.control.Label;
import javafx.scene.layout.HeaderBar;
import javafx.scene.layout.HeaderDragType;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

/**
 * GBL 1.8.6：原生扩展窗口能力判定 + 标题栏装配（JavaFX 27 的 {@code StageStyle.EXTENDED} 与
 * {@code javafx.scene.layout.HeaderBar}）。
 *
 * <p><b>为什么要有这个类：</b>1.8.5 的主窗是 {@code StageStyle.TRANSPARENT} + {@code scene.setFill(TRANSPARENT)}，
 * 透明窗口每一帧都要把整窗（含 alpha 通道）合成上屏，成本正比于窗口像素面积 —— 最大化到
 * 3200×2000（640 万像素）时，任何动画帧都越过 16.7ms 预算，就是用户报的「大窗口 / 最大化动画成片掉帧」。
 * 升到 JavaFX 27 后可以改用<b>原生扩展窗口</b>：窗口本身是不透明的，走系统渲染快速路径
 * （实测全屏导航动画 slow&gt;25ms 帧数 25 → 0），圆角 / 阴影 / 边框缩放 / 贴工作区全部交回系统，
 * 而标题栏仍可以用 GBL 自绘的那一条（塞进 {@link HeaderBar} 里，系统按钮高度压成 0）。
 *
 * <p><b>回退口径（本类负责，绝不阻断启动）：</b>平台不支持 {@code ConditionalFeature.EXTENDED_WINDOW}、
 * 或系统不是 Windows 11（{@code os.name} 认不出 Windows 11 且 build &lt; 22000）、
 * 或任何判定环节出异常 → 一律返回 false，
 * 调用方（{@link LauncherApp}）据此回退到 1.8.5 的透明圆角窗，行为与 1.8.5 完全一致。
 *
 * <p><b>可测性开关：</b>系统属性 {@code gbl.nativeWindow}：
 * {@code 0 / false / off} → 强制不支持（回退透明圆角窗）；{@code 1 / true / force} → 强制启用
 * （跳过 Win11 版本判定，但仍要求平台支持）；缺省 → auto（平台支持 + Win11，先看 os.name）。
 *
 * <p>本类是纯静态工具，不持有状态、不建窗口、不碰任何业务逻辑；真实窗口只在 {@link #createHeader} 里被
 * 包一层 {@link HeaderBar}（不改 stage 的 style、不改 scene）。
 */
public final class NativeWindow {

    /**
     * 1.8.6 指纹：构建门禁扫 {@code NativeWindow.class} / 运行时 lib/modules 常量池核验，
     * 必须是本版独有的字符串常量，勿改这串字。
     */
    public static final String FP_1_8_6_WIN = "GBL 1.8.6 扩展窗口优先不支持回退透明圆角窗";

    static {
        System.err.println("[window] " + FP_1_8_6_WIN);
    }

    /** 可测性 / 现场排查开关：{@code -Dgbl.nativeWindow=0} 强制回退透明圆角窗，{@code =1} 强制启用。 */
    public static final String PROP_NATIVE_WINDOW = "gbl.nativeWindow";

    /** Windows 11 的起始 build 号（22000 = 21H2）。扩展窗口的系统圆角与系统按钮高度都要 Win11 才有。 */
    private static final int WIN11_MIN_BUILD = 22000;

    /**
     * 读注册表用的 reg.exe。优先写绝对路径（与 {@code BootAutostart} / {@code GpuModeSwitch} 同一个口径，
     * 不受 PATH 被改过的影响）；这个路径不在时退回裸名 {@code reg.exe} 让系统自己找。
     */
    private static final String REG_EXE_ABS = "C:/Windows/System32/reg.exe";

    /** 读注册表有几十毫秒开销，而判定会被反复调用，问一次就够（0 与负数同义：还没查过）。 */
    private static volatile int cachedWindowsBuild = 0;

    /** 纯静态工具类，不实例化。 */
    private NativeWindow() {
    }

    /**
     * 本机能不能用原生扩展窗口。
     *
     * <p>判定顺序：① {@code ConditionalFeature.EXTENDED_WINDOW} 平台支持（JavaFX 27 + Windows 才有；
     * 这是<b>最外层前置条件</b>，强制开关也越不过它）；
     * ② {@code -Dgbl.nativeWindow} 强制开关（配了就以它为准，先看 0/false/off，再看 1/true/force）；
     * ③ auto 先看系统版本：Windows 且 {@code os.name} 含 "Windows 11" → 直接支持
     * （JDK 25 / 27 在 Win11 上报的就是 {@code Windows 11}，本机实测；这一条不起子进程，快且不怕安全策略拦 reg.exe）；
     * ④ auto 再看 {@code os.name} 认不出 11 的情形（Windows 10 / Server / 老 JDK 把 11 也报成 Windows 10）：
     * 回退 {@code reg.exe query CurrentBuildNumber}，build ≥ 22000 才算 Win11 及以上。
     *
     * <p><b>任何异常都返回 false</b>（回退透明圆角窗）——窗口能不能开出来，比走哪条渲染路径重要得多。
     *
     * @return true = 用 {@code StageStyle.EXTENDED}；false = 回退 {@code StageStyle.TRANSPARENT}
     */
    public static boolean extendedSupported() {
        try {
            // 写全限定名：本类在 com.mclauncher 包里，裸写 Platform 会被解析成 com.mclauncher.Platform。
            if (!javafx.application.Platform.isSupported(ConditionalFeature.EXTENDED_WINDOW)) {
                return false;
            }
            String forced = System.getProperty(PROP_NATIVE_WINDOW, "").trim().toLowerCase(Locale.ROOT);
            if ("0".equals(forced) || "false".equals(forced) || "off".equals(forced)) {
                return false;   // 强制回退：走 1.8.5 的透明圆角窗
            }
            if ("1".equals(forced) || "true".equals(forced) || "force".equals(forced)) {
                return true;    // 强制启用：跳过 Win11 版本判定（仅当平台支持 EXTENDED_WINDOW）
            }
            if (!isWindowsHost()) {
                return false;   // 非 Windows：扩展窗口这套原生按钮 / 圆角没有意义，按回退处理
            }
            // ③ 先看 os.name：JDK 25 / 27 在 Windows 11 上直接报 "Windows 11"（本机实测），
            // 这一条就定死 true —— 不 spawn reg.exe，启动更快，也不怕安全策略 / AV 拦子进程。
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows 11")) {
                return true;
            }
            // ④ os.name 认不出 11（Win10 / Server / 老 JDK 把 11 也报成 Windows 10）才回退问注册表。
            return windowsBuildNumber() >= WIN11_MIN_BUILD;
        } catch (Throwable ex) {
            System.err.println("[window] 原生扩展窗口判定失败，回退透明圆角窗: " + ex);
            return false;
        }
    }

    /**
     * 这个 stage 是不是原生扩展窗口。
     *
     * <p>用 {@code stage.getStyle()} 现场判，不相信静态标志：{@code initStyle} 只能调一次，
     * 万一别处改了 style，这里跟着真实状态走才不会把窗口管坏。
     *
     * @param stage 主窗口 stage，可为 null
     * @return true = {@code StageStyle.EXTENDED}（原生扩展窗口）
     */
    public static boolean isExtended(Stage stage) {
        return stage != null && stage.getStyle() == StageStyle.EXTENDED;
    }

    /**
     * 原生扩展窗口的 scene 底色（不透明主题基色）。
     *
     * <p>不透明窗口必须给不透明底：1.8.5 的 {@code Color.TRANSPARENT} 会让每帧整窗按 alpha 合成，
     * 正是掉帧根因。取色与 theme.css 的 {@code .frame} / {@code .dark .frame} 一致
     * （浅 #f5f7fa / 深 #10151c）；壁纸模式下 {@code .frame} 的背景是透明的，壁纸层盖在上面，
     * 这个基色只作为窗口底兜底（窗口本身不透明，不能透桌面）。
     *
     * @param dark 当前是否深色主题
     * @return 不透明主题基色
     */
    public static Color sceneFillForTheme(boolean dark) {
        return Color.web(dark ? "#10151c" : "#f5f7fa");
    }

    /**
     * 把 GBL 自绘的那条标题栏塞进 JavaFX 27 的 {@link HeaderBar}：系统按钮（最小化 / 最大化 / 关闭）
     * 高度压成 0（保留 GBL 自绘三按钮），并按 ARCH §3.1 的口径标好每个节点的原生拖动类型。
     *
     * <p><b>调用时机：</b>{@code createScene} 里已经建好 {@code appBar} 之后调用一次；
     * 返回的节点放 {@code root.setTop(...)}。本方法只新建一个 {@link HeaderBar} 并设置静态属性，
     * 不改 stage 的 style、不改 scene、不碰标题栏里任何控件的行为。
     *
     * @param stage    主窗口 stage（用于把系统按钮高度压成 0），可为 null（只装标题栏）
     * @param titleBar GBL 自绘标题栏（{@code buildAppBar} 的产物），可为 null
     * @return 可以直接 {@code root.setTop(...)} 的 {@link HeaderBar}
     * @throws RuntimeException HeaderBar 构造或子节点装配失败时抛出，由调用方降级处理
     */
    public static Region createHeader(Stage stage, Node titleBar) {
        HeaderBar header = new HeaderBar();
        header.getStyleClass().add("gbl-native-header");
        if (titleBar != null) {
            header.setCenter(titleBar);
        }
        // 隐藏系统三按钮：GBL 一直用自绘的最小化 / 最大化 / 关闭（buildWindowButtons），
        // 系统按钮留着会跟自绘那三颗叠在一起。失败只记日志——自绘按钮照常能用。
        if (stage != null) {
            try {
                HeaderBar.setSystemButtonHeight(stage, 0.0);
            } catch (Throwable ex) {
                System.err.println("[window] 隐藏系统窗口按钮失败（GBL 自绘按钮仍在）: " + ex);
            }
        }
        // HeaderBar 自己那圈空白也要能拖窗（默认 drag type 是 null，什么都不拖）。
        HeaderBar.setDragType(header, HeaderDragType.DRAGGABLE);
        // 标题栏整棵子树按「可拖 / 不可拖」标一遍（照 HMCL 的 configureTitleDragging 口径）。
        configureTitleDragging(titleBar, false);
        return header;
    }

    /**
     * 递归给标题栏子树标原生拖动类型。
     *
     * <p>口径（ARCH §3.1）：容器（{@code Parent}）与 {@code Label} → 可拖；非 {@code Label} 的 {@code Control} → 不可拖；
     * 带 {@code .win-btn} / {@code .status-pill} 样式类的节点<b>以及它们的后代</b> → 一律不可拖
     * （这些节点自己有鼠标处理器，或者本来就不该拿来拖窗）。
     *
     * <p>叶子装饰节点（{@code Rectangle} / {@code SVGPath} / {@code ImageView}，例如品牌标志那 24×24 的小图）
     * ARCH 没写死，这里按「跟着所在容器可拖」处理：它是画出来的图标不是控件，在它上面按住拖窗才符合直觉；
     * 若它落在 {@code .win-btn} 里，上面的不可拖规则已经先把它压成不可拖。
     *
     * @param node      当前节点
     * @param forceNone 祖先已经判定「不可拖」（.win-btn / .status-pill 的后代）时为 true
     */
    private static void configureTitleDragging(Node node, boolean forceNone) {
        if (node == null) {
            return;
        }
        boolean none = forceNone || hasNoDragClass(node);
        HeaderBar.setDragType(node,
                (none || !isDraggableKind(node)) ? HeaderDragType.NONE : HeaderDragType.DRAGGABLE);
        if (node instanceof Parent) {
            // 先取快照再遍历：setDragType 不改子节点集合，但快照能防将来有人在遍历里增删子节点。
            ArrayList<Node> children = new ArrayList<>(((Parent) node).getChildrenUnmodifiable());
            for (Node child : children) {
                configureTitleDragging(child, none);
            }
        }
    }

    /** 这个节点本身能不能当拖窗把手：容器 / Label / 叶子装饰 → 可以；其它 Control（按钮、下拉框…）→ 不行。 */
    private static boolean isDraggableKind(Node node) {
        if (node instanceof Parent) {
            return true;
        }
        if (node instanceof Label) {
            return true;
        }
        return !(node instanceof Control);
    }

    /** 带 {@code .win-btn}（最小化 / 最大化 / 关闭 / 访问官网）或 {@code .status-pill} 的节点整棵子树都不拖窗。 */
    private static boolean hasNoDragClass(Node node) {
        for (String styleClass : node.getStyleClass()) {
            if ("win-btn".equals(styleClass) || "status-pill".equals(styleClass)) {
                return true;
            }
        }
        return false;
    }

    /** 当前系统是不是 Windows（其它平台不碰 reg.exe）。 */
    private static boolean isWindowsHost() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * 读 Windows 主 build 号（{@code HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion\CurrentBuildNumber}）。
     *
     * <p><b>只在 {@code os.name} 认不出 Windows 11 时才走到这里</b>（见 {@link #extendedSupported()} 的 ③④）：
     * JDK 25 / 27 在 Win11 上 {@code os.name} 直接就是 "Windows 11"，那条路不 spawn 任何子进程。
     *
     * <p>用系统自带的 {@code reg.exe}（不引第三方依赖，也不走已被弃用的内部 API）；输出只有几十字节，
     * 远小于管道缓冲，所以「先等进程退出再读流」不会死锁。3 秒超时后强杀，返回 0（按非 Win11 处理）。
     * 结果缓存一次：一个进程里系统版本不会变。
     *
     * @return build 号；读不到返回 0
     */
    private static int windowsBuildNumber() {
        int cached = cachedWindowsBuild;
        if (cached > 0) {
            return cached;
        }
        int build = 0;
        Process proc = null;
        try {
            String regExe = new java.io.File(REG_EXE_ABS).isFile() ? REG_EXE_ABS : "reg.exe";
            proc = new ProcessBuilder(regExe, "query",
                    "HKLM\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion",
                    "/v", "CurrentBuildNumber").redirectErrorStream(true).start();
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                System.err.println("[window] 读 Windows build 号超时（按非 Win11 处理）");
                return 0;
            }
            build = parseBuildNumber(new String(proc.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ex) {
            System.err.println("[window] 读 Windows build 号失败（按非 Win11 处理）: " + ex);
            build = 0;
        } finally {
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
        cachedWindowsBuild = build;
        return build;
    }

    /**
     * 从 {@code reg query} 的输出里摘 build 号。
     *
     * <p>典型输出（缩进与列宽随系统语言略有差异）：
     * <pre>
     * HKEY_LOCAL_MACHINE\SOFTWARE\Microsoft\Windows NT\CurrentVersion
     *     CurrentBuildNumber    REG_SZ    26300
     * </pre>
     * 取含 {@code REG_SZ} 的那一行里 REG_SZ 之后的第一个数字串；解析不出来返回 0。
     *
     * @param output reg.exe 的标准输出，可为 null
     * @return build 号；解析不出返回 0
     */
    private static int parseBuildNumber(String output) {
        if (output == null || output.isEmpty()) {
            return 0;
        }
        for (String line : output.split("\\r?\\n")) {
            if (line.indexOf("REG_SZ") < 0) {
                continue;
            }
            String value = line.substring(line.indexOf("REG_SZ") + "REG_SZ".length()).trim();
            StringBuilder digits = new StringBuilder();
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c >= '0' && c <= '9') {
                    digits.append(c);
                } else if (digits.length() > 0) {
                    break;
                }
            }
            if (digits.length() == 0) {
                continue;
            }
            try {
                return Integer.parseInt(digits.toString());
            } catch (NumberFormatException ex) {
                return 0;
            }
        }
        return 0;
    }
}
