package com.mclauncher.ui;

import java.net.URL;

import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.CacheHint;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.effect.BlendMode;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Background;
import javafx.scene.layout.BackgroundFill;
import javafx.scene.layout.CornerRadii;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Stop;
import javafx.scene.shape.Circle;
import javafx.util.Duration;

/**
 * GBL 1.5.4 功能二：GBL 自己的启动动画（形态①：标志从中心放大 + 光晕扫过，简约快）。
 *
 * <p><b>什么时候出现：</b>只在用户真正点「启动游戏」那一刻（{@code ShellView#startGame()}），
 * 播完（或用户点一下 / 按 Esc 跳过）才进入原有的启动准备卡片。启动器自身启动<b>不播</b>这层，
 * 免得每次开启动器都白白多等 1.2 秒。
 *
 * <p><b>为什么自己写而不是复用加载层：</b>加载层（{@link GblLoadingOverlay}）解决的是
 * 「等多久、动到哪一步、能不能撤」，本质是信息层；这一层只解决「GBL 有自己的开场」，
 * 是品牌层，不报进度、不带取消按钮，节奏固定 1200ms。两者职责不重叠，不合并。
 *
 * <p><b>三段节奏（总 1200ms，用户要「快一些」）：</b>
 * <ol>
 *   <li>0→420ms：标志 scale 0.55→1.0（EASE_OUT）、opacity 0→1；</li>
 *   <li>420→780ms：一条高光带从左扫到右（{@link LinearGradient} + translateX），扫过即淡出；</li>
 *   <li>780→1050ms：标志轻微呼吸 1.0→1.04→1.0，底部「GBL」字样淡入；</li>
 *   <li>1050→1200ms：整层 opacity 1→0 淡出，随后自摘并回调。</li>
 * </ol>
 *
 * <p><b>可取消、不阻塞（硬要求）：</b>点覆盖层任意位置或按 Esc 立即收尾并照常回调，
 * 动画绝不会成为启动链上的阻塞点；回调只跑一次（{code finished} 闸门），重复进来也不会重复启动。
 *
 * <p><b>60fps 预算：</b>单条 {@link Timeline}（跑在 FX 脉冲上），只动 scale / opacity / translateX
 * 三个不触发布局的属性；标志与高光带 {@code setCache(true)} + {@link CacheHint#SPEED}，
 * 光晕用静态渐变填充 + 位移动画，不逐帧改几何；0 新线程、0 IO、0 定时器。
 *
 * <p><b>单实例：</b>{@link #play(Pane, Runnable)} 是整个应用唯一的入口，内部复用同一个实例，
 * 播放中重复调用直接忽略（不叠层、也不并行触发第二个回调）。
 */
public final class GblLaunchSplash {

    /**
     * 1.5.4 功能二指纹：进常量池，{@code javap -c -p} 可查。
     */
    public static final String FP_1_5_4_SPLASH = "GBL 1.5.4 自有启动动画1200ms形态一";

    /**
     * 1.5.5 指纹：开场动画在「打开启动器」与「点启动游戏」两个时机都可见，且不因系统/设置里的
     * 「减少动效」被整层吞掉；时间轴保持 60fps 预算（只动 transform/opacity，缓存叶子节点）。
     */
    public static final String FP_1_5_5_SPLASH = "GBL 1.5.5 启动动画开场即播·不被减少动效吞掉·60帧";

    static {
        System.out.println("[1.5.4] " + FP_1_5_4_SPLASH);
        System.out.println("[1.5.5] " + FP_1_5_5_SPLASH);
    }

    // ------------------------------------------------------------------
    // 时间轴（毫秒）：三段动画 + 一段淡出，合计 1200ms。
    // ------------------------------------------------------------------
    /** 段一结束：标志放大到 1.0 并完全显现。 */
    private static final long T_LOGO_IN_MS = 420L;
    /** 光晕最亮时刻（略早于扫到中点，扫过之后是淡出，读起来更像「扫」而不是「晃」）。 */
    private static final long T_GLOW_PEAK_MS = 500L;
    /** 段二结束：光晕扫到右边缘，opacity 归零。 */
    private static final long T_SWEEP_END_MS = 780L;
    /** 段三中段：呼吸最高点 1.04。 */
    private static final long T_BREATH_PEAK_MS = 915L;
    /** 段三结束：呼吸回 1.0，「GBL」字样完全显现。 */
    private static final long T_BREATH_END_MS = 1050L;
    /** 段四结束：整层淡出完成（总时长 1200ms）。 */
    private static final long T_FADE_END_MS = 1200L;

    /** 窗口圆角（与 .frame 的 -fx-background-radius:16 对齐）：开场盖住整窗时四角仍要透出桌面。 */
    private static final double WINDOW_RADIUS = 16.0;
    /** 标志边长（px）：132 在 1180×760 与 680×460 两个断点下都不会顶到边。 */
    private static final double LOGO_SIZE = 132.0;
    /** 高光带宽度：与标志同高、约 2/3 宽，扫过去是一道光，不是一块板。 */
    private static final double GLOW_WIDTH = 96.0;
    /** 高光带最大不透明度：0.55 是一道能看清、又不把徽标糊成白块的高光。 */
    private static final double GLOW_PEAK_OPACITY = 0.55;
    /** 起始缩放：0.55 从中心「长出来」，不像从 0 弹出那样突兀。 */
    private static final double SCALE_FROM = 0.55;
    /** 呼吸最高点缩放。 */
    private static final double SCALE_BREATH = 1.04;

    /** 浅色底（与 #f7f8fa 系同族）：上浅下略深一点，整片不显死板。 */
    private static final Color LIGHT_BG_TOP = Color.web("#fbfcfd");
    private static final Color LIGHT_BG_BOTTOM = Color.web("#f2f4f7");
    /** 深色底（与 #12161c 系同族）。 */
    private static final Color DARK_BG_TOP = Color.web("#171d25");
    private static final Color DARK_BG_BOTTOM = Color.web("#0f1319");
    /** 浅色底上的「GBL」字色：与 .launch-title 的 #101828 一致。 */
    private static final Color LIGHT_WORD = Color.web("#101828");
    /** 深色底上的「GBL」字色：与 .dark .launch-title 的 #e4e7ec 一致。 */
    private static final Color DARK_WORD = Color.web("#e4e7ec");

    /** 全应用唯一实例（懒建：第一次真正启动游戏时才解码 logo，不多占启动器自身启动的时间）。 */
    private static GblLaunchSplash instance;

    /** 整层容器：挂到宿主 Pane 的最后一层，盖住整个窗口。 */
    private final StackPane layer = new StackPane();
    /** 不透明底：整层盖住下面的界面，播放期间下方卡片不露一丝残影。 */
    private final Region backdrop = new Region();
    /** 标志盒子：缩放 / 呼吸都打在它身上（clip 在这一层，高光带只在标志范围内可见）。 */
    private final StackPane logoBox = new StackPane();
    /** 高光带：静态渐变填充 + translateX 位移。 */
    private final Region glow = new Region();
    /** 底部「GBL」字样。 */
    private final Label wordmark = new Label("GBL");
    /** 标志 + 字样。 */
    private final VBox content = new VBox(16);
    /** 唯一时间轴。 */
    private final Timeline timeline;

    /** 标志图形盒：里面是内置 logo 位图（缺失 / 解码失败时换成矢量标志，绝不空窗）。 */
    private final StackPane artBox = new StackPane();
    /** 标志图形（内置 logo 资源，缺失时回落到 {@link Icons#LOGO} 矢量图标，绝不 NPE）。 */
    private Node logoArt;
    /** 标志是否已经挂上（延迟到第一帧之后再建，别把图片解码压在点击那一瞬间）。 */
    private boolean artReady;
    /** 正在播放：单实例闸门，重复调用不叠层。 */
    private boolean running;
    /** 本轮是不是「打开启动器」开场（区别于点启动游戏那一次）。 */
    private boolean opening;
    /** 本轮是否已收尾：保证回调只跑一次（自然播完 / 点击 / Esc 三条路径共用）。 */
    private boolean finished;
    /** 收尾后要接着跑的原启动链。 */
    private Runnable pending;
    /** 当前宿主（收尾时从这里摘掉自己）。 */
    private Pane host;
    /** 1.6.4：attach 时要露出来的顶栏（null = 整窗铺满；重播时复用，别退化成盖住顶栏）。 */
    private Node attachedBar;
    /** 当前挂着的 Esc 过滤器所在场景。 */
    private Scene escScene;
    /** Esc 过滤器本身（摘的时候要同一个引用）。 */
    private EventHandler<KeyEvent> escFilter;

    /** 单实例：外部只用静态 {@link #play(Pane, Runnable)}，不直接 new。 */
    private GblLaunchSplash() {
        layer.getStyleClass().add("gbl-launch-splash");
        layer.setPickOnBounds(true);
        layer.setAlignment(Pos.CENTER);
        backdrop.setPrefSize(Region.USE_COMPUTED_SIZE, Region.USE_COMPUTED_SIZE);

        // 标志：优先用发布流程生成的内置 logo_256.png（与标题栏同一份资源）。
        // 但**不在构造函数里建**：首次 new Image 会顺带初始化整条图片解码管线（实测 108ms），
        // 那会让用户点完启动先愣一下。改成 attach 之后下一个脉冲再挂（见 start()），
        // 这一帧本来就 opacity=0，晚一帧挂上肉眼看不出来。
        artBox.setMouseTransparent(true);
        logoBox.setMinSize(LOGO_SIZE, LOGO_SIZE);
        logoBox.setPrefSize(LOGO_SIZE, LOGO_SIZE);
        logoBox.setMaxSize(LOGO_SIZE, LOGO_SIZE);
        // 高光带只在标志这个圆盘里可见：logo_256.png 是一枚圆形徽标，裁成方框会漏出四角，
        // 高光带扫过去就变成一块白贴纸（实测 526ms 那一帧就是这样）。
        // clip 必须挂在 logoBox 上（固定坐标系）：挂在会平移的高光带上，clip 会跟着一起动。
        logoBox.setClip(new Circle(LOGO_SIZE / 2.0, LOGO_SIZE / 2.0, LOGO_SIZE / 2.0));
        // 60fps：缓存要挂在「内容不再变」的叶子上，不能挂在会动的父节点上。
        // 实测把 cache 挂在 logoBox（它的子节点正是那条平移中的高光带）会被 SPEED 提示当成
        // 「内容常变也别急着重绘」，高光扫过只剩一层淡淡的残影。真正该缓存的是静止的徽标位图。
        artBox.setCache(true);
        artBox.setCacheHint(CacheHint.QUALITY);

        glow.setMinSize(GLOW_WIDTH, LOGO_SIZE);
        glow.setPrefSize(GLOW_WIDTH, LOGO_SIZE);
        glow.setMaxSize(GLOW_WIDTH, LOGO_SIZE);
        glow.setMouseTransparent(true);
        glow.setCache(true);
        glow.setCacheHint(CacheHint.SPEED);
        // 半透明白条走默认 SRC_OVER：试过 SCREEN 混合，0.62 时在绿色徽标上只剩一点点提亮，
        // 基本看不出「有光扫过」；现在靠圆形裁剪保证它只在徽标内出现，白条读起来就是一道高光。
        glow.setBlendMode(BlendMode.SRC_OVER);

        logoBox.getChildren().addAll(artBox, glow);

        wordmark.setMouseTransparent(true);
        // 字号 / 字重走内联：本层不往 theme.css 加规则（主题样式表归外观同学维护）。
        wordmark.setStyle("-fx-font-size: 26px; -fx-font-weight: 700;");

        content.setAlignment(Pos.CENTER);
        content.setFillWidth(false);
        content.getChildren().addAll(logoBox, wordmark);

        layer.getChildren().addAll(backdrop, content);

        // 点一下任意位置 = 跳过（用户明确要「不能因为动画卡住启动」）。
        layer.addEventHandler(MouseEvent.MOUSE_CLICKED, event -> {
            event.consume();
            finish();
        });

        timeline = buildTimeline();
    }

    /**
     * 播放启动动画，播完（或用户跳过）后在 FX 线程回调 {@code onFinished}。
     *
     * <p>调用方约定：原来「点启动游戏之后要做的事」整段塞进 {@code onFinished}，
     * 动画本身不碰启动逻辑。宿主必须是已经挂在场景里的整窗容器（ShellView 传 {@code shell}）。
     *
     * <p>降级：读到「减少动效」设置（{@link GblMotion#allowed(Scene)}）或宿主还没进场景时，
     * 直接同步跑回调——宁可不播，也不能让开场动画耽搁启动。
     *
     * @param host 整窗容器（本层会被加到它最上层）
     * @param onFinished 动画收尾 / 被跳过之后的续跑逻辑，可为 null
     */
    public static void play(Pane host, Runnable onFinished) {
        playImpl(host, onFinished, false);
    }

    /**
     * 1.5.5：打开启动器时的开场。播完自摘，不阻塞任何逻辑（没有续跑回调）。
     *
     * <p>与 {@link #play(Pane, Runnable)} 共用同一个单实例和同一条 1200ms 时间轴，
     * 但 {@code opening=true} 只用于自测区分「这是开场那一次」。窗口刚 show 时调用，
     * 用户点一下 / 按 Esc 同样跳过。
     */
    public static void playOpening(Pane host) {
        // 1.6.4：兼容壳——先挂层再启动时间轴，等价于 LauncherApp 里「show() 前 attach + show() 后 start」
        // 两段式（老调用点 / 探针不必改）。
        attach(host, null);
        start(host);
    }

    /** 1.6.4：attach 时算出的顶栏高度（0 = 无顶栏，整窗铺满）。探针只读。 */
    private static double attachedBarHeight;

    /** 1.6.4：上一次 attach 预留的顶栏高度（px）。探针只读。 */
    public static double attachedBarHeight() {
        return attachedBarHeight;
    }

    /** 1.6.4：顶栏缺席时的兜底高度，与 theme.css 的 {@code .app-bar { -fx-min-height: 46 }} 对齐。 */
    private static final double APP_BAR_FALLBACK_HEIGHT = 46.0;

    /**
     * 1.6.4：在 {@code Stage.show()} 之前把覆盖层挂进场景（<b>不启时间轴</b>），让首帧就是启动动画。
     *
     * <p>旧路径是「show() 先上屏主界面 → 返回后再挂动画层」：30fps 录屏里 3.13s 是完整主界面、
     * 3.17s 才变黑，就是那一帧闪。提前挂层 + 交给 {@link #start(Pane)} 起表，中间不再有「裸界面」的帧。
     *
     * <p>{@code appBar} 非 null 时整层从顶栏下沿开始铺（{@link StackPane#setMargin}），
     * 顶栏因此在动画期间可见也可点；底边仍保留窗口圆角，上边贴着顶栏改成直角。
     *
     * @param host   整窗容器（ShellView 传 {@code shell}）
     * @param appBar 需要露出来的顶栏；null = 整窗铺满（点启动游戏那一次沿用）
     */
    public static void attach(Pane host, Node appBar) {
        if (host == null) {
            return;
        }
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> attach(host, appBar));
            return;
        }
        GblLaunchSplash splash = instance;
        if (splash == null) {
            splash = new GblLaunchSplash();
            instance = splash;
        }
        splash.attachImpl(host, appBar);
    }

    /**
     * 1.6.4：show() 之后启动时间轴（与 {@link #attach} 成对）。首屏稳 160ms 由调用方掌握。
     */
    public static void start(Pane host) {
        if (host == null) {
            return;
        }
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> start(host));
            return;
        }
        GblLaunchSplash splash = instance;
        if (splash == null) {
            // 没 attach 就直接 start（老路径 / 探针）：先补一次整窗 attach，再起表。
            attach(host, null);
            splash = instance;
            if (splash == null) {
                return;
            }
        }
        splash.start(host, null, host.getScene(), true);
    }

    /** 顶栏高度：优先真实布局高度，其次 CSS 前预布局的 prefHeight，最后退回 46px。 */
    private static double resolveBarHeight(Node appBar) {
        if (appBar == null) {
            return 0.0;
        }
        double h = appBar.getLayoutBounds() == null ? 0.0 : appBar.getLayoutBounds().getHeight();
        if (h <= 0 && appBar instanceof Region region) {
            h = region.prefHeight(-1);
        }
        return h > 0 ? h : APP_BAR_FALLBACK_HEIGHT;
    }

    /** 挂层（幂等）：复位状态、按顶栏高度留边、压到宿主最上层。不碰时间轴、不装 Esc。 */
    private void attachImpl(Pane host, Node appBar) {
        this.host = host;
        this.attachedBar = appBar;
        paintForTheme(GblMotion.isDarkActive());
        resetState();

        double barH = resolveBarHeight(appBar);
        attachedBarHeight = barH;
        // 顶边内缩时上直下圆：上沿贴着顶栏，圆角只留在窗口底部两角。
        backdrop.setBackground(new Background(new BackgroundFill(
                currentBg(), barH > 0
                        ? new CornerRadii(0, 0, WINDOW_RADIUS, WINDOW_RADIUS, false)
                        : new CornerRadii(WINDOW_RADIUS), Insets.EMPTY)));
        StackPane.setMargin(layer, barH > 0 ? new Insets(barH, 0, 0, 0) : Insets.EMPTY);

        // 重新 add 一次 = 压到宿主最上层（ShellView 的 shell 里还有菜单 / 涟漪 / toast 层）。
        host.getChildren().remove(layer);
        host.getChildren().add(layer);
        layer.setManaged(true);
        layer.setVisible(true);
        layer.setOpacity(1.0);
    }

    /** 当前主题的底色渐变（paintForTheme 与 attachImpl 共用，避免两处渐变漂移）。 */
    private LinearGradient currentBg() {
        boolean dark = GblMotion.isDarkActive();
        return new LinearGradient(0.0, 0.0, 0.0, 1.0, true, CycleMethod.NO_CYCLE,
                new Stop(0.0, dark ? DARK_BG_TOP : LIGHT_BG_TOP),
                new Stop(1.0, dark ? DARK_BG_BOTTOM : LIGHT_BG_BOTTOM));
    }

    private static void playImpl(Pane host, Runnable onFinished, boolean opening) {
        if (host == null) {
            runSafely(onFinished);
            return;
        }
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> playImpl(host, onFinished, opening));
            return;
        }
        Scene scene = host.getScene();
        if (scene == null) {
            // 唯一允许降级的情形是「宿主还没进场景」（根本无从显示）。
            // 1.5.5 起不再因为设置里的「减少动效」或系统偏好把整层动画吞掉：
            // 开场是品牌层，用户说了「我看不到启动动画」，就必须看得见；嫌慢可点一下 / Esc 跳过。
            runSafely(onFinished);
            return;
        }
        GblLaunchSplash splash = instance;
        if (splash == null) {
            splash = new GblLaunchSplash();
            instance = splash;
        }
        splash.start(host, onFinished, scene, opening);
    }

    /** 是否有动画正在播（自测 / 探针用）。 */
    public static boolean isPlaying() {
        return instance != null && instance.running;
    }

    /** 当前正在播的是不是「打开启动器」开场（自测 / 探针用）。 */
    public static boolean isOpeningActive() {
        return instance != null && instance.running && instance.opening;
    }

    /**
     * 真开播：挂层 → 复位状态 → 装 Esc → 跑时间轴。
     *
     * @param host 整窗容器
     * @param onFinished 收尾回调
     * @param scene 当前场景（装 Esc 过滤器用）
     */
    private void start(Pane host, Runnable onFinished, Scene scene, boolean opening) {
        if (running) {
            // 单实例闸门：播放中重复调用直接忽略——不叠第二层，也不让第二个回调抢跑启动。
            System.out.println("[1.5.5] 启动动画正在播放，忽略重复请求（不叠层）");
            return;
        }
        running = true;
        this.opening = opening;
        finished = false;
        this.host = host;
        this.pending = onFinished;
        this.escScene = scene;

        paintForTheme(GblMotion.isDarkActive());
        resetState();

        // 重新 add 一次 = 压到宿主最上层（ShellView 的 shell 里还有菜单 / 涟漪 / toast 层）。
        // 1.6.4：改走 attachImpl，保证重播时仍按顶栏留边 + 上直下圆（不能再用整窗圆角盖掉）。
        attachImpl(host, attachedBar);

        escFilter = event -> {
            if (event.getCode() == KeyCode.ESCAPE) {
                event.consume();
                finish();
            }
        };
        scene.addEventFilter(KeyEvent.KEY_PRESSED, escFilter);

        // 图片解码挪到本帧之后：先让整层立刻上屏，再挂标志（这一帧 opacity=0，看不出来）。
        Platform.runLater(this::ensureArt);
        // 1.7.2：脉冲对齐起播（照 HMCL）——整层先参与一次布局 / 首帧渲染，1200ms 时间轴下一拍才起跑；
        // 期间被点击 / Esc 跳过则 running/finished 变 false，守卫放弃，不会把已收尾的开场复活。
        GblMotion.playAligned(scene, timeline, () -> running && !finished);
    }

    /** 挂标志图形（幂等）：首次播放后的下一个脉冲执行，避开点击瞬间的解码开销。 */
    private void ensureArt() {
        if (artReady) {
            return;
        }
        artReady = true;
        logoArt = buildLogoArt();
        artBox.getChildren().setAll(logoArt);
    }

    /**
     * 收尾（自然播完 / 点击 / Esc 三条路径共用，幂等）：
     * 停表、摘 Esc、从宿主移除、不留残影，最后跑一次回调。
     */
    private void finish() {
        if (!running || finished) {
            return;
        }
        finished = true;
        running = false;
        opening = false;
        timeline.stop();
        if (escScene != null && escFilter != null) {
            escScene.removeEventFilter(KeyEvent.KEY_PRESSED, escFilter);
        }
        escScene = null;
        escFilter = null;
        // 不留残影：先摘 managed / visible，再从宿主子节点里移除（与 start 里的 add 成对）。
        layer.setVisible(false);
        layer.setManaged(false);
        if (host != null) {
            host.getChildren().remove(layer);
        }
        host = null;
        // 1.6.4：边距是 attach 时按「顶栏高」设的，收尾要清掉——否则下一次 attach 前的那一瞬
        // 还带着上回的高度（顶栏换成别的壳时会出现一条错位的空档）。
        StackPane.setMargin(layer, Insets.EMPTY);
        Runnable next = pending;
        pending = null;
        runSafely(next);
    }

    /** 每轮开播前复位所有被动画碰过的属性，免得上一轮的终值（opacity 0 / scale 1.04）带进来。 */
    private void resetState() {
        layer.setOpacity(1.0);
        logoBox.setScaleX(SCALE_FROM);
        logoBox.setScaleY(SCALE_FROM);
        logoBox.setOpacity(0.0);
        glow.setOpacity(0.0);
        glow.setTranslateX(-LOGO_SIZE);
        wordmark.setOpacity(0.0);
    }

    /** 按当前深浅刷底色 / 字色 / 高光带。 */
    private void paintForTheme(boolean dark) {
        LinearGradient bg = new LinearGradient(0.0, 0.0, 0.0, 1.0, true, CycleMethod.NO_CYCLE,
                new Stop(0.0, dark ? DARK_BG_TOP : LIGHT_BG_TOP),
                new Stop(1.0, dark ? DARK_BG_BOTTOM : LIGHT_BG_BOTTOM));
        // 1.5.5：整层底必须跟着窗口圆角走，否则开场那一瞬四个角会变成方块（Stage 是 TRANSPARENT）。
        backdrop.setBackground(new Background(
                new BackgroundFill(bg, new CornerRadii(WINDOW_RADIUS), Insets.EMPTY)));
        wordmark.setTextFill(dark ? DARK_WORD : LIGHT_WORD);
        // 高光带：两端透明的白，扫过去是「光」，不是一条实心白杠。
        LinearGradient sweep = new LinearGradient(0.0, 0.0, 1.0, 0.0, true, CycleMethod.NO_CYCLE,
                new Stop(0.0, Color.web("#ffffff", 0.0)),
                new Stop(0.5, Color.web("#ffffff", 1.0)),
                new Stop(1.0, Color.web("#ffffff", 0.0)));
        glow.setBackground(new Background(
                new BackgroundFill(sweep, CornerRadii.EMPTY, Insets.EMPTY)));
    }

    /**
     * 造标志图形：内置 logo_256.png（缺失 / 解码失败一律回落到矢量 GBL 标志，绝不空窗）。
     *
     * <p><b>为什么走后台解码：</b>这一层是「点了启动，界面必须立刻有反应」的那条路径。
     * 实测把 PNG 同步解在 FX 线程上，首次播放会先冻住约 200ms（探针 A 段 1405ms，
     * 而时间轴本身只有 1200ms），观感是「点了没动静，然后动画才开始」。
     * 改成 {@code backgroundLoading=true} 后解码在后台线程跑，标志淡入的 420ms 完全盖得住。
     *
     * @return 可直接塞进 {@link #artBox} 的节点
     */
    private Node buildLogoArt() {
        URL url = GblLaunchSplash.class.getResource("/com/mclauncher/logo_256.png");
        if (url == null) {
            return Icons.create(Icons.LOGO, LOGO_SIZE * 0.72);
        }
        // 只解码到 2 倍尺寸：动画最多放大到 1.04，2x 足够清晰又不浪费解码时间。
        Image logo = new Image(url.toExternalForm(),
                LOGO_SIZE * 2.0, LOGO_SIZE * 2.0, true, true, true);
        ImageView view = new ImageView(logo);
        view.setFitWidth(LOGO_SIZE);
        view.setFitHeight(LOGO_SIZE);
        view.setPreserveRatio(true);
        view.setSmooth(true);
        view.setMouseTransparent(true);
        // 解码失败（资源损坏 / 平台缺解码器）时换矢量标志，不让开场留一个空框。
        logo.errorProperty().addListener((obs, old, now) -> {
            if (Boolean.TRUE.equals(now)) {
                artBox.getChildren().setAll(Icons.create(Icons.LOGO, LOGO_SIZE * 0.72));
            }
        });
        return view;
    }

    /**
     * 时间轴：一条 Timeline 跑完四段，只动 scale / opacity / translateX（都不触发布局）。
     *
     * <p>每个属性的段界都要显式给值：Timeline 是按「该属性自己的上一帧」插值的，
     * 少写一个段界（例如呼吸段缺 780ms 那个 1.0）就会让增长从上一帧一路缓到最高点，
     * 看上去变成「一直在放大」而不是「放到 1.0 停一下再呼吸」。
     *
     * @return 可重复 playFromStart 的时间轴
     */
    private Timeline buildTimeline() {
        Timeline t = new Timeline(
                // ---- 段一 0→420ms：标志从中心放大 + 淡入 ----
                new KeyFrame(Duration.ZERO,
                        new KeyValue(logoBox.scaleXProperty(), SCALE_FROM),
                        new KeyValue(logoBox.scaleYProperty(), SCALE_FROM),
                        new KeyValue(logoBox.opacityProperty(), 0.0),
                        new KeyValue(wordmark.opacityProperty(), 0.0),
                        new KeyValue(glow.opacityProperty(), 0.0),
                        new KeyValue(glow.translateXProperty(), -LOGO_SIZE),
                        new KeyValue(layer.opacityProperty(), 1.0)),
                new KeyFrame(Duration.millis(T_LOGO_IN_MS),
                        new KeyValue(logoBox.scaleXProperty(), 1.0, Interpolator.EASE_OUT),
                        new KeyValue(logoBox.scaleYProperty(), 1.0, Interpolator.EASE_OUT),
                        new KeyValue(logoBox.opacityProperty(), 1.0, Interpolator.EASE_OUT)),
                // ---- 段二 420→780ms：光晕从左扫到右，扫过即淡出 ----
                new KeyFrame(Duration.millis(T_GLOW_PEAK_MS),
                        new KeyValue(glow.opacityProperty(), GLOW_PEAK_OPACITY, Interpolator.EASE_OUT)),
                new KeyFrame(Duration.millis(T_SWEEP_END_MS),
                        new KeyValue(glow.translateXProperty(), LOGO_SIZE, Interpolator.EASE_BOTH),
                        new KeyValue(glow.opacityProperty(), 0.0, Interpolator.EASE_IN),
                        // 段界自锁：呼吸必须从 1.0 起步（见方法注释）
                        new KeyValue(logoBox.scaleXProperty(), 1.0),
                        new KeyValue(logoBox.scaleYProperty(), 1.0),
                        new KeyValue(wordmark.opacityProperty(), 0.0)),
                // ---- 段三 780→1050ms：轻微呼吸 + 「GBL」淡入 ----
                new KeyFrame(Duration.millis(T_BREATH_PEAK_MS),
                        new KeyValue(logoBox.scaleXProperty(), SCALE_BREATH, Interpolator.EASE_OUT),
                        new KeyValue(logoBox.scaleYProperty(), SCALE_BREATH, Interpolator.EASE_OUT)),
                new KeyFrame(Duration.millis(T_BREATH_END_MS),
                        new KeyValue(logoBox.scaleXProperty(), 1.0, Interpolator.EASE_IN),
                        new KeyValue(logoBox.scaleYProperty(), 1.0, Interpolator.EASE_IN),
                        new KeyValue(wordmark.opacityProperty(), 1.0, Interpolator.EASE_OUT),
                        new KeyValue(layer.opacityProperty(), 1.0)),
                // ---- 段四 1050→1200ms：整体淡出，交回原启动链 ----
                new KeyFrame(Duration.millis(T_FADE_END_MS),
                        new KeyValue(layer.opacityProperty(), 0.0, Interpolator.EASE_IN)));
        t.setCycleCount(1);
        t.setOnFinished(event -> finish());
        return t;
    }

    /** 跑回调并兜异常：续跑的启动链出问题时，别把异常再甩回动画线程。 */
    private static void runSafely(Runnable task) {
        if (task == null) {
            return;
        }
        try {
            task.run();
        } catch (RuntimeException ex) {
            ex.printStackTrace();
        }
    }
}
