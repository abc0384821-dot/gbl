package com.mclauncher.ui;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import javax.imageio.ImageIO;

import com.mclauncher.CoverCodecs;
import com.mclauncher.ThemeColor;
import com.mclauncher.ThemeCss;
import com.mclauncher.ThemeStore;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.effect.Effect;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.Background;
import javafx.scene.layout.BackgroundFill;
import javafx.scene.layout.Border;
import javafx.scene.layout.BorderStroke;
import javafx.scene.layout.BorderWidths;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Paint;
import javafx.scene.paint.RadialGradient;
import javafx.scene.paint.Stop;
import javafx.util.Duration;

/**
 * 1.3.3 外观运行时：把 {@link ThemeStore} 里的选择真正落到界面上。
 *
 * <p>它只管四件事，别往里加业务：
 * <ol>
 *   <li><b>壁纸层</b>：插在 shell 的最底下（index 0）。shell 自带一圈圆角裁剪
 *       （{@code frameClip}），所以壁纸<b>天生跟着圆角走</b>，不用另裁一次，
 *       最大化时也会跟其它内容一起变回直角。</li>
 *   <li><b>蒙版</b>：壁纸之上、内容之下还留着一层 {@code .gbl-wallpaper-scrim}，
 *       1.3.5 起它的底色是<b>完全透明</b>——用户要"壁纸是原图，不要修改，也不要加滤镜"，
 *       所以这一层不再盖白/盖黑；节点与可见性逻辑保留，只为了让界面里"有这层"这件事
 *       和 QA 钩子 {@link #wallpaperVisibleForTests()} 的口径不变。
 *       可读性改由面板半透明底 + 文字极淡外描边承担（见 theme.css 壁纸段）。</li>
 *   <li><b>液态玻璃面板</b>（1.3.8）：壁纸之上、面板之下只有半透明渐变本身，<b>不做模糊副本</b>。
 *       四块面板（顶栏 {@code .app-bar} / 侧栏 {@code .side-bar} / 状态栏 {@code .status-bar} /
 *       底部操作条 {@code .hero-actionbar}）的半透明底由 theme.css 用「多层渐变 + 顶部高光 +
 *       1px 发丝边 + 柔和外阴影」画出来，浅深各一套；壁纸从这些半透明层后面透出来，
 *       就是用户要的"液态玻璃"观感。{@link #liquidGlassPanelLayersForTests(String)} 等钩子
 *       用来在真机上读<b>实际生效</b>的 Background/Border/Effect，防止"类挂上了但样式没落地"。</li>
 *   <li><b>运行时样式表</b>：主题色/文字色被映射成一份新样式表追加到 Scene 上，
 *       详见 {@link ThemeCss}。</li>
 *   <li><b>给 Java 侧取色</b>：涟漪、内联 {@code -fx-text-fill} 这类写死在代码里的绿，
 *       通过 {@link #accentVariant(String)} 跟上主题色。</li>
 * </ol>
 *
 * <p>**出厂状态下这个类什么都不做**：没壁纸就不插可见层、两色都没自定义就不注入样式表，
 * 界面与 1.3.2 逐像素一致。
 */
public final class ThemeRuntime {

    /** 壁纸模式类名，挂在 shell 上，CSS 用它把 .frame/.app-bar/.status-bar 的底色让出来。 */
    private static final String WALLPAPER_CLASS = "gbl-wallpaper";
    /** 蒙版类名。 */
    private static final String SCRIM_CLASS = "gbl-wallpaper-scrim";

    /** 实时预览节流：色环拖动时每 140ms 才真正重写一次样式表（114 KB）。 */
    private static final Duration CSS_THROTTLE = Duration.millis(140);

    /**
     * 液态玻璃要盯住的四块面板：顶栏 / 侧栏 / 状态栏 / 底部操作条。
     *
     * <p>这里<b>只登记选择器</b>，不插任何节点——1.3.8 的液态玻璃完全由 theme.css 的
     * 多层渐变 + 高光边 + 发丝边 + 外阴影画出来，Java 侧没有任何模糊副本、没有 clip 切片、
     * 没有额外 ImageView。登记表只服务 QA：真机探针按选择器去读这几块面板<b>实际生效</b>的
     * {@link Background} / {@link Border} / {@link Effect}，判断"类挂上了但样式没落地"这种
     * 只在真机上才暴露的问题。
     */
    private static final String[] GLASS_PANELS = {
        ".app-bar", ".side-bar", ".status-bar", ".hero-actionbar",
    };

    private final StackPane shell;
    private final Scene scene;
    private ThemeStore store;

    /** 壁纸层（最底）与蒙版（壁纸之上，1.3.5 起底色透明，只留节点）。 */
    private final Pane wallpaperLayer = new Pane();
    private final ImageView wallpaperView = new ImageView();
    private final Region scrim = new Region();

    /** 已挂到 Scene 上的运行时样式表 URL，换色时先摘干净再挂新的。 */
    private final List<String> appliedSheets = new ArrayList<>();

    private Image wallpaperImage;
    /** 当前已载入的壁纸路径，避免重复解码。 */
    private String wallpaperSource;
    /** 当前已载入那张图的**文件指纹**（size + lastModified）。1.3.4 起判「同一张」不再只看路径。 */
    private String wallpaperSignature;
    /** 载入失败的路径：同一个文件失败一次就不再重试，免得每帧都去读一张坏图。 */
    private String wallpaperFailedSource;
    /** 失败那次的文件指纹（同一路径换了内容要允许重试）。 */
    private String wallpaperFailedSignature;
    /** 正在解码的路径 / 指纹，避免同一次刷新重复起线程。 */
    private String wallpaperLoadingSource;
    private String wallpaperLoadingSignature;
    /** 解码序号：期间又换了图就丢掉旧结果，绝不出现「后选的图被先选的覆盖」。 */
    private long wallpaperLoadToken;

    private boolean attached;
    private boolean dark;
    private boolean cssDirty = true;
    private PauseTransition cssThrottle;
    /** 上一次真正注入过的 (主题色, 文字色)。没变就不重写样式表——切背景、开关设置都不该重算。 */
    private String appliedAccent;
    private String appliedText;
    private boolean cssAppliedOnce;

    public ThemeRuntime(StackPane shell, Scene scene, ThemeStore store) {
        this.shell = shell;
        this.scene = scene;
        this.store = store == null ? ThemeStore.defaults() : store;
        wallpaperView.setPreserveRatio(false);
        wallpaperView.setSmooth(true);
        wallpaperLayer.getStyleClass().add("gbl-wallpaper-layer");
        wallpaperLayer.setMouseTransparent(true);
        wallpaperLayer.setMinSize(0, 0);
        wallpaperLayer.getChildren().add(wallpaperView);
        wallpaperLayer.setVisible(false);
        scrim.getStyleClass().add(SCRIM_CLASS);
        scrim.setMouseTransparent(true);
        scrim.setVisible(false);
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 把壁纸层与蒙版插进 shell。必须在 shell 的子节点（root / 菜单 / 涟漪层 / toast）
     * 都加完之后调用，否则 index 0/1 会把别的东西顶到前面去。
     */
    public void attach(boolean darkNow) {
        if (attached) {
            return;
        }
        attached = true;
        this.dark = darkNow;
        shell.getChildren().add(0, scrim);
        shell.getChildren().add(0, wallpaperLayer);
        // 窗口尺寸变化时重新算"盖满"的比例；圆角裁剪由 shell 自己的 clip 负责，这里不用管。
        shell.widthProperty().addListener((obs, ov, nv) -> layoutWallpaper());
        shell.heightProperty().addListener((obs, ov, nv) -> layoutWallpaper());
        refresh(darkNow);
    }

    public ThemeStore store() {
        return store;
    }

    /** 换一份配置；调用方负责随后 {@link #reapply()}。 */
    public void setStore(ThemeStore next) {
        this.store = next == null ? ThemeStore.defaults() : next;
        this.cssDirty = true;
    }

    /**
     * 刷新：深浅主题切换、配置变更都走这里。
     *
     * <p>幂等——{@code ShellView.applyTheme()} 每次拿焦点都会调一次，这里不能有副作用累积。
     * 深浅切换<b>不需要</b>重算样式表：映射结果与深浅无关（见 {@link ThemeColor} 类注释），
     * 只有"用户改了颜色"才把 {@link #cssDirty} 置脏。
     */
    public void refresh(boolean darkNow) {
        this.dark = darkNow;
        if (!attached) {
            return;
        }
        syncWallpaper();
        if (cssDirty) {
            cssDirty = false;
            applyCss();
        }
    }

    /** 配置变了（颜色 / 壁纸）：立刻重算一次。 */
    public void reapply() {
        cssDirty = true;
        refresh(dark);
    }

    /**
     * 实时预览：高频调用时节流到 {@value #CSS_THROTTLE} 毫秒重算一次。
     *
     * <p>1.7.5 起拖动色环不再走这里：整窗换样式表实测要 200~400ms（全场景 5600+ 节点重算），
     * 拖动中每隔 140ms 来一次就是连续卡顿；现在拖动只做调色面板的本地预览，松手由
     * {@code ShellView} 直接 {@link #reapply()} 一次。本方法保留给确实需要节流实时预览的调用方。
     */
    public void reapplyLive() {
        cssDirty = true;
        if (!attached) {
            return;
        }
        if (cssThrottle == null) {
            cssThrottle = new PauseTransition(CSS_THROTTLE);
            cssThrottle.setOnFinished(e -> {
                syncWallpaper();
                if (cssDirty) {
                    cssDirty = false;
                    applyCss();
                }
            });
        }
        cssThrottle.playFromStart();
    }

    // ------------------------------------------------------------------ 壁纸

    /**
     * 把 {@link #store} 里的壁纸选择同步到界面上。
     *
     * <p><b>1.3.4 修「换了提示说换了，但没换」：</b>1.3.3 只用
     * {@code path.equals(wallpaperSource)} 判「同一张」就直接 return，跳过了重新解码；
     * 而那时壁纸文件是固定名覆盖写，路径从头到尾不变，于是画面永远停在第第一张。
     *
     * <p>现在两重保险：
     * <ol>
     *   <li>{@link ThemeStore#importWallpaper} 每次换图都给出**新路径**（文件名带内容指纹）；</li>
     *   <li>这里再比一次文件的 {@code size + lastModified} 指纹 —— 就算路径没变
     *       （老版本留下的固定名文件被外部改写了），只要内容变了也照样重新解码。</li>
     * </ol>
     */
    private void syncWallpaper() {
        if (!store.wallpaperUsable()) {
            deactivateWallpaper();
            return;
        }
        String path = store.wallpaperPath();
        String signature = wallpaperFileFingerprintForTests(Paths.get(path));
        // 指纹读不到（极端情况：文件被独占）时退回只看路径，保持 1.3.3 的行为，绝不疯狂重试
        boolean sameLoaded = path.equals(wallpaperSource)
                && (signature == null || signature.equals(wallpaperSignature));
        if (wallpaperImage != null && !wallpaperImage.isError() && sameLoaded) {
            activateWallpaper();
            return;
        }
        boolean sameFailed = path.equals(wallpaperFailedSource)
                && (signature == null || signature.equals(wallpaperFailedSignature));
        if (sameFailed) {
            deactivateWallpaper();
            return;
        }
        boolean sameLoading = path.equals(wallpaperLoadingSource)
                && (signature == null || signature.equals(wallpaperLoadingSignature));
        if (sameLoading) {
            return;   // 这张已经在解码了，等它回来
        }
        loadWallpaperAsync(path, signature);
    }

    /**
     * 后台解码（大图不阻塞 FX 线程）；成功才切换成壁纸模式，失败安静退回纯色背景。
     *
     * <p>1.3.4 起改为「从 {@link InputStream} 解码」而不是 {@code new Image(url)}：
     * 同一个 URI 在 JavaFX 里有被复用的可能，走输入流是真正重新读字节，换图必生效。
     */
    private void loadWallpaperAsync(String path, String signature) {
        final long token = ++wallpaperLoadToken;
        wallpaperLoadingSource = path;
        wallpaperLoadingSignature = signature;
        Thread worker = new Thread(() -> {
            Image loaded = null;
            String failure = null;
            try {
                // 1.3.5：解码统一走 decodeWallpaperFile —— JavaFX 原生解不了的 WebP / TIFF
                // 自动转 ImageIO（TwelveMonkeys 的 WebP reader + JDK 自带 TIFF reader）。
                loaded = decodeWallpaperFile(Paths.get(path));
            } catch (RuntimeException ex) {
                failure = String.valueOf(ex);
            }
            if (loaded == null && failure == null) {
                failure = "解码失败";
            }
            final Image image = loaded;
            final String error = failure;
            Platform.runLater(() -> applyLoadedWallpaper(token, path, signature, image, error));
        }, "gbl-wallpaper-load");
        worker.setDaemon(true);
        worker.start();
    }

    /** 解码结果回主线程落地；期间又换了图（token 变了）就整份丢掉。 */
    private void applyLoadedWallpaper(long token, String path, String signature,
                                      Image loaded, String failure) {
        if (token != wallpaperLoadToken) {
            return;
        }
        wallpaperLoadingSource = null;
        wallpaperLoadingSignature = null;
        if (loaded == null || failure != null) {
            wallpaperFailedSource = path;
            wallpaperFailedSignature = signature;
            deactivateWallpaper();
            System.err.println("[theme] 壁纸解码失败，退回纯色背景: " + path + " (" + failure + ")");
            return;
        }
        wallpaperImage = loaded;
        wallpaperSource = path;
        wallpaperSignature = signature;
        wallpaperFailedSource = null;
        wallpaperFailedSignature = null;
        wallpaperView.setImage(loaded);
        layoutWallpaper();
        activateWallpaper();
    }

    private void activateWallpaper() {
        if (!shell.getStyleClass().contains(WALLPAPER_CLASS)) {
            shell.getStyleClass().add(WALLPAPER_CLASS);
        }
        wallpaperLayer.setVisible(true);
        scrim.setVisible(true);
    }

    private void deactivateWallpaper() {
        shell.getStyleClass().remove(WALLPAPER_CLASS);
        wallpaperLayer.setVisible(false);
        scrim.setVisible(false);
    }

    /**
     * HMCL 式 {@code BackgroundSize(AUTO, AUTO, false, false, false, true)} 的等价实现：
     * 等比放大到<b>盖满</b>窗口（取宽高比的较大缩放），超出部分居中裁掉、不留边、不变形；
     * 窗口拉伸时只是重算这一个比例，图本身不重采样。小图会跟着放大（可能糊，导入时已提示过）。
     */
    private void layoutWallpaper() {
        if (wallpaperImage == null) {
            return;
        }
        double width = shell.getWidth();
        double height = shell.getHeight();
        double iw = wallpaperImage.getWidth();
        double ih = wallpaperImage.getHeight();
        if (width <= 0 || height <= 0 || iw <= 0 || ih <= 0) {
            return;
        }
        double scale = Math.max(width / iw, height / ih);
        double fitW = iw * scale;
        double fitH = ih * scale;
        wallpaperView.setFitWidth(fitW);
        wallpaperView.setFitHeight(fitH);
        // 居中：多出来的部分两边均分，shell 的圆角裁剪会把溢出部分切掉
        wallpaperView.setX((width - fitW) / 2.0);
        wallpaperView.setY((height - fitH) / 2.0);
    }
    // ------------------------------------------------------------------ 解码（1.3.5）

    /**
     * 把一个图片文件解成 JavaFX {@link Image}；解不了返回 {@code null}，绝不抛异常。
     *
     * <p>1.3.5 起"选图探测"与"运行时加载壁纸"共用这一个入口，按顺序试两条路：
     * <ol>
     *   <li><b>JavaFX 原生</b>：PNG / JPEG / BMP / GIF。所谓"4K 读不了"经实测是误判——
     *       3840x2160、7680x4320、6000x4000、4000x10000 的 JPG/PNG，以及 CMYK、16bit、
     *       渐进式、中文文件名，JavaFX 21 全都解得开。真正的坑是格式，不是尺寸。</li>
     *   <li><b>ImageIO</b>：JavaFX 21 内置解码器<b>不</b>认 WebP 也不认 TIFF。用户从
     *       bing.com/images 存下来的图一半是 WebP，而 FileChooser 又一直列着 {@code *.webp}，
     *       于是"能选、选了读不了"。这条路对 WebP 走 TwelveMonkeys（与封面解码
     *       {@link CoverCodecs} 同一份，早已打进 {@code com.mclauncher} 模块 jar，无 native 库），
     *       对 TIFF 走 JDK 自带 reader，零新增依赖。</li>
     *   <li>两条都不行 → 返回 {@code null}，调用方安静退回纯色背景并保留原日志。</li>
     * </ol>
     *
     * <p><b>判据必须是 {@code isError() || 宽高 <= 0}</b>：JavaFX 遇到不认识的格式往往不抛异常，
     * 而是给一张 0x0 的"空图"，只看异常会漏掉。
     *
     * @param file 图片文件
     * @return 解好的图；文件不存在 / 格式不支持 / 解码出错都返回 {@code null}
     */
    public static Image decodeWallpaperFile(Path file) {
        if (file == null) {
            return null;
        }
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
        } catch (RuntimeException ex) {
            return null;
        }
        Image nativeImage = decodeWithJavaFx(file);
        if (nativeImage != null) {
            return nativeImage;
        }
        return decodeWithImageIo(file);
    }

    /** JavaFX 原生解码；解不了（含 0x0 空图）返回 {@code null}。 */
    private static Image decodeWithJavaFx(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            Image image = new Image(in, 0, 0, true, true);
            if (!image.isError() && image.getWidth() > 0 && image.getHeight() > 0) {
                return image;
            }
            return null;
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    /**
     * ImageIO 解码（WebP 走 TwelveMonkeys、TIFF 走 JDK 自带），再搬进 JavaFX 图像。
     *
     * <p>jpackage 是 {@code --module} 打包的，模块化后 {@code ServiceLoader} 未必发现得了
     * WebP 的 reader SPI，所以先调一次 {@link CoverCodecs#install()} 显式注册（幂等，
     * 封面解码一直在用同一条路）。
     */
    private static Image decodeWithImageIo(Path file) {
        try {
            CoverCodecs.install();
            BufferedImage buffered;
            try (InputStream in = Files.newInputStream(file)) {
                buffered = ImageIO.read(in);
            }
            if (buffered == null) {
                return null;
            }
            return toFxImage(buffered);
        } catch (IOException | RuntimeException | OutOfMemoryError ex) {
            // 超大图 ImageIO 抛的是 OutOfMemoryError（Error，catch(Exception) 抓不到）：
            // 这里兜住，让壁纸安静退回纯色，绝不把整个界面拖崩。
            return null;
        }
    }

    /**
     * {@link BufferedImage} → JavaFX {@link Image}：整幅逐像素搬进 WritableImage。
     *
     * <p>为什么不学 {@link CoverCodecs} 那样"先写 PNG 再 new Image"：那边只解 96px 封面，
     * 多一次编解码无所谓；壁纸是 4K 原图，多一轮 PNG 编解码等于白扔几百毫秒。
     * 像素转换交给 {@code BufferedImage.getRGB}——CMYK / 16bit / 灰度都由它统一转成 sRGB ARGB。
     */
    private static Image toFxImage(BufferedImage buffered) {
        int width = buffered.getWidth();
        int height = buffered.getHeight();
        if (width <= 0 || height <= 0) {
            return null;
        }
        int[] argb = buffered.getRGB(0, 0, width, height, null, 0, width);
        WritableImage image = new WritableImage(width, height);
        image.getPixelWriter().setPixels(0, 0, width, height,
                PixelFormat.getIntArgbInstance(), argb, 0, width);
        return image;
    }

    // ------------------------------------------------------------------ 样式表

    private void applyCss() {
        if (!attached) {
            return;
        }
        boolean need = store.needsRuntimeCss();
        String accentKey = need ? store.effectiveAccent() : null;
        String textKey = need ? store.effectiveText() : null;
        if (cssAppliedOnce && java.util.Objects.equals(accentKey, appliedAccent)
                && java.util.Objects.equals(textKey, appliedText)) {
            return;   // 两色都没变（比如只是换了壁纸 / 拖了其它设置）：不重写 114 KB 样式表
        }
        appliedAccent = accentKey;
        appliedText = textKey;
        cssAppliedOnce = true;

        // 1.7.5：先把新表算好。换主题色时旧表还在场景里就直接「原位替换」，
        // 少一轮「先摘后挂」的整窗 CSS 重算（实测省约 25%~35%）；没有旧表 / 要回出厂态才走摘除。
        String newUrl = null;
        if (need) {
            String base = ThemeCss.baseCss();
            if (!base.isEmpty()) {
                String mapped = ThemeCss.map(base, store.effectiveAccent(), store.effectiveText());
                if (!mapped.isEmpty()) {
                    newUrl = ThemeCss.writeRuntimeCss(mapped);
                }
            }
        }
        if (newUrl == null) {
            // 出厂状态 / 生成失败：摘掉旧表，弹层也退回原样式表
            for (String url : appliedSheets) {
                scene.getStylesheets().remove(url);
            }
            appliedSheets.clear();
            GblMotion.setExtraPopupStylesheets(null);
            return;
        }
        boolean replaced = false;
        if (!appliedSheets.isEmpty()) {
            int idx = scene.getStylesheets().indexOf(appliedSheets.get(0));
            if (idx >= 0) {
                scene.getStylesheets().set(idx, newUrl);
                appliedSheets.clear();
                appliedSheets.add(newUrl);
                replaced = true;
            }
        }
        if (!replaced) {
            for (String url : appliedSheets) {
                scene.getStylesheets().remove(url);
            }
            appliedSheets.clear();
            // 追加在 theme.css 之后：同名规则后者赢，深浅两套分支都跟着一起变
            scene.getStylesheets().add(newUrl);
            appliedSheets.add(newUrl);
        }

        // 弹层（ComboBox 下拉、右键菜单那类独立 Window）不认主 Scene 的样式表：
        // 1.7.9 起拆两份注册 —— 映射版 theme.css 浅/深通用；映射版 popup-dark.css 只在
        // 深色下由 GblMotion.paintPopups 挂，浅色绝不挂（旧版无条件挂导致自定义主题色时
        // 所有下拉/右键菜单在浅色模式下变深色）。
        List<String> popupSheets = new ArrayList<>(1);
        popupSheets.add(newUrl);
        String darkPopupUrl = null;
        String popupBase = ThemeCss.popupDarkCss();
        if (!popupBase.isEmpty()) {
            String popupUrl = ThemeCss.writeRuntimeCss(
                    ThemeCss.map(popupBase, store.effectiveAccent(), store.effectiveText()));
            if (popupUrl != null) {
                darkPopupUrl = popupUrl;
            }
        }
        GblMotion.setExtraPopupStylesheets(popupSheets, darkPopupUrl);
    }

    // ------------------------------------------------------------------ 给 Java 侧取色

    /**
     * 把一个写死在 Java 里的绿色换成当前主题色（没自定义时原样返回）。
     * 用于内联样式与自绘元素——它们绕过了 CSS，只能在这里接。
     */
    public String accentVariant(String originalGreen) {
        if (!store.customAccent()) {
            return originalGreen;
        }
        String mapped = ThemeColor.mapAccent(originalGreen, store.effectiveAccent(), dark);
        return mapped == null ? originalGreen : mapped;
    }

    /** 按钮涟漪那圈高光：深色主题用白光，浅色主题用主题色。 */
    public Color rippleColor() {
        if (dark) {
            return Color.web("#ffffff", 0.30);
        }
        return Color.web(accentVariant("#2f9e58"), 0.20);
    }

    /** 当前生效主题色的 {@code #rrggbb}（出厂绿或用户选的那个）。 */
    public String accentHex() {
        return store.effectiveAccent();
    }

    // ------------------------------------------------------------------ QA 钩子

    /**
     * 四块液态玻璃面板的选择器（顺序＝顶栏 / 侧栏 / 状态栏 / 底部操作条）。
     *
     * <p>1.3.8 的液态玻璃<b>全部由 theme.css 实现</b>（多层渐变 + 顶部高光 + 1px 发丝边 +
     * 柔和外阴影），Java 侧不插任何节点、不做任何模糊副本、不逐像素处理。这几个钩子只负责把
     * "CSS 到底有没有真的落到面板上"量出来：静态扫 CSS 文本只能证明写了，证明不了 JavaFX
     * 解析后真的生效——"类挂上了但样式没落地"是只有真机才暴露的那一类问题。
     */
    public String[] liquidGlassSelectorsForTests() {
        return GLASS_PANELS.clone();
    }

    /** QA：这块面板存在且真的会被看到（换页后别的页面里的同名面板不算）。 */
    public boolean liquidGlassPanelVisibleForTests(String selector) {
        return resolveGlassPanel(selector) != null;
    }

    /** QA：面板实际生效的背景填充层数（液态玻璃至少 2 层：高光层 + 本体层）。 */
    public int liquidGlassPanelLayersForTests(String selector) {
        Background background = backgroundOf(selector);
        if (background == null || background.getFills() == null) {
            return 0;
        }
        return background.getFills().size();
    }

    /** QA：本体层（最后一层填充）的最大不透明度；越小越通透，壁纸透出来越明显。 */
    public double liquidGlassPanelBodyAlphaForTests(String selector) {
        return fillAlphaForTests(selector, -1);
    }

    /** QA：高光层（第一层填充）的最大不透明度；越大边缘越亮、厚度感越强。 */
    public double liquidGlassPanelHighlightAlphaForTests(String selector) {
        return fillAlphaForTests(selector, 0);
    }

    /**
     * QA：四边描边宽度 {@code [上, 右, 下, 左]}（发丝边 = 1px，且刻意非对称）。
     *
     * <p>返回全 0 表示这块面板没有描边；百分比宽度也按 0 处理（本项目的 CSS 全用像素宽度，
     * 出现百分比就说明样式被人改坏了，探针应当报 FAIL）。
     */
    public double[] liquidGlassPanelBorderWidthsForTests(String selector) {
        BorderStroke stroke = firstStroke(resolveGlassPanel(selector));
        if (stroke == null) {
            return new double[] {0, 0, 0, 0};
        }
        BorderWidths widths = stroke.getWidths();
        if (widths == null || widths.isTopAsPercentage() || widths.isRightAsPercentage()
                || widths.isBottomAsPercentage() || widths.isLeftAsPercentage()) {
            return new double[] {0, 0, 0, 0};
        }
        return new double[] {widths.getTop(), widths.getRight(), widths.getBottom(), widths.getLeft()};
    }

    /** QA：四边描边颜色的不透明度 {@code [上, 右, 下, 左]}（上亮下暗 = 有厚度）。 */
    public double[] liquidGlassPanelBorderEdgesForTests(String selector) {
        BorderStroke stroke = firstStroke(resolveGlassPanel(selector));
        if (stroke == null) {
            return new double[] {0, 0, 0, 0};
        }
        return new double[] {
            paintAlpha(stroke.getTopStroke()),
            paintAlpha(stroke.getRightStroke()),
            paintAlpha(stroke.getBottomStroke()),
            paintAlpha(stroke.getLeftStroke()),
        };
    }

    /** QA：面板实际生效的外阴影类型（{@code DropShadow} 才算"浮起来"）；没有则 {@code none}。 */
    public String liquidGlassPanelEffectForTests(String selector) {
        Region panel = resolveGlassPanel(selector);
        Effect effect = panel == null ? null : panel.getEffect();
        return effect == null ? "none" : effect.getClass().getSimpleName();
    }

    /**
     * 取某块面板实际生效的 {@link Background}。
     *
     * <p>必须走 {@code Region.getBackground()}：它读的是 JavaFX <b>CSS 解析并应用后</b>的结果，
     * 而不是 theme.css 里的文本。这正是"液态玻璃写了但没生效"的唯一可信判据。
     */
    private Background backgroundOf(String selector) {
        Region panel = resolveGlassPanel(selector);
        return panel == null ? null : panel.getBackground();
    }

    /**
     * 第 {@code index} 层填充的最大颜色不透明度；{@code index < 0} 表示最后一层（本体层）。
     *
     * <p>渐变填充取所有色标里最不透明的那个——它决定这一层最"实"的地方有多实。
     */
    private double fillAlphaForTests(String selector, int index) {
        Background background = backgroundOf(selector);
        if (background == null || background.getFills() == null || background.getFills().isEmpty()) {
            return 0;
        }
        List<BackgroundFill> fills = background.getFills();
        int i = index < 0 ? fills.size() + index : index;
        if (i < 0 || i >= fills.size()) {
            return 0;
        }
        return paintAlpha(fills.get(i).getFill());
    }

    /** 第一条描边（四块面板都只写一条非对称描边）。 */
    private static BorderStroke firstStroke(Region panel) {
        if (panel == null || panel.getBorder() == null || panel.getBorder().getStrokes().isEmpty()) {
            return null;
        }
        return panel.getBorder().getStrokes().get(0);
    }

    /**
     * 一个 {@link Paint} 的"最大不透明度"：纯色取自身，渐变取所有色标的最大值。
     *
     * <p>为什么不用平均：高光层是一条 0.60 → 0 的竖向渐变，平均下来只剩 0.3，
     * 但那道亮边实际上就在面板顶沿——按平均判"太淡"会误杀真正有效的液态玻璃高光。
     */
    private static double paintAlpha(Paint paint) {
        if (paint instanceof Color) {
            return ((Color) paint).getOpacity();
        }
        if (paint instanceof LinearGradient) {
            return maxStopAlpha(((LinearGradient) paint).getStops());
        }
        if (paint instanceof RadialGradient) {
            return maxStopAlpha(((RadialGradient) paint).getStops());
        }
        return 0;
    }

    /** 一组色标里最大的颜色不透明度。 */
    private static double maxStopAlpha(List<Stop> stops) {
        if (stops == null) {
            return 0;
        }
        double best = 0;
        for (Stop stop : stops) {
            if (stop == null || stop.getColor() == null) {
                continue;
            }
            best = Math.max(best, stop.getColor().getOpacity());
        }
        return best;
    }

    /**
     * 取一块面板节点：只认<b>真的会被看到</b>的那一个。
     *
     * <p>同一个选择器可能同时存在于多个页面（首页与联机页都有 {@code .hero-actionbar}），
     * {@code lookup()} 取的是"文档顺序第一个"，那个可能正躺在一个隐藏页里，于是量到的
     * 是一块没人看得见的节点。这里先 {@code lookupAll}，再逐层判 {@link Node#isVisible()}。
     */
    private Region resolveGlassPanel(String selector) {
        if (selector == null || shell == null) {
            return null;
        }
        for (Node candidate : shell.lookupAll(selector)) {
            if (candidate instanceof Region && visiblyAttached(candidate)) {
                return (Region) candidate;
            }
        }
        return null;
    }

    /**
     * 节点"真的会被看到"吗：挂在 Scene 上，且一路往上看 {@code isVisible()} 都是 true。
     *
     * <p>★ 这里刻意<b>不</b>看 {@code opacity}：ShellView 的切页淡入是 opacity 0 → 1 的动画，
     * 用 opacity 判可见会让每次换页都误判"面板不在"，真机踩过。隐藏页用的是 {@code visible}，
     * 这条链足够把"别的页面里的同名面板"排除掉。
     */
    private static boolean visiblyAttached(Node node) {
        if (node == null || node.getScene() == null) {
            return false;
        }
        Node cur = node;
        while (cur != null) {
            if (!cur.isVisible()) {
                return false;
            }
            cur = cur.getParent();
        }
        return true;
    }

    /**
     * QA：三种格式共用的解码入口（静态纯函数，不碰界面）。
     *
     * <p>断言点：同一份样例 PNG / WebP / TIFF 都必须解出<b>非 null</b> 且宽高与真实文件一致，
     * 这就是「4K 读不了」与「WebP / TIFF 认不出」两件事的判据。
     *
     * @param file 图片文件
     * @return 解好的图；解不了返回 {@code null}
     */
    public static Image decodeForTests(Path file) {
        return decodeWallpaperFile(file);
    }

    /** QA：WebP reader 是否真的可用（TwelveMonkeys 已注册进 ImageIO 注册表）。 */
    public static boolean webpSupportedForTests() {
        try {
            CoverCodecs.install();
            return ImageIO.getImageReadersByFormatName("webp").hasNext()
                    || ImageIO.getImageReadersBySuffix("webp").hasNext();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** QA：TIFF reader 是否真的可用（JDK 自带，零第三方依赖）。 */
    public static boolean tiffSupportedForTests() {
        try {
            return ImageIO.getImageReadersByFormatName("tiff").hasNext()
                    || ImageIO.getImageReadersBySuffix("tiff").hasNext();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** QA：壁纸层当前是否真的在显示（模式 + 文件 + 解码三者都成立才算）。 */
    public boolean wallpaperVisibleForTests() {
        return wallpaperLayer.isVisible() && scrim.isVisible()
                && shell.getStyleClass().contains(WALLPAPER_CLASS);
    }

    /** QA：当前挂了几个运行时样式表（出厂状态下必须是 0）。 */
    public int injectedSheetCountForTests() {
        return appliedSheets.size();
    }

    /** QA：壁纸按"盖满"算出来的显示尺寸 {@code [宽, 高]}，未加载时为 {@code [0, 0]}。 */
    public double[] wallpaperFitForTests() {
        return new double[] {wallpaperView.getFitWidth(), wallpaperView.getFitHeight()};
    }

    /**
     * QA：壁纸文件的指纹（{@code size:lastModified}）。静态纯函数，不碰 JavaFX、只读文件属性。
     *
     * <p>断言点：同一个路径换掉内容后指纹必须变 —— 这是 1.3.4
     * 「换图必须重新解码」的第二道保险。
     *
     * @return 指纹串；文件不存在或读不到返回 {@code null}
     */
    public static String wallpaperFileFingerprintForTests(Path file) {
        if (file == null) {
            return null;
        }
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            return Files.size(file) + ":" + Files.getLastModifiedTime(file).toMillis();
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    /**
     * QA：一张图的内容签名 {@code 宽x高:哈希}（8x8 网格抽样 + FNV-1a）。
     *
     * <p>只读 {@link Image}，不用起窗口。断言点：换图后签名必须变，
     * 同一张图重复加载签名必须稳定。
     *
     * @return 签名；图片为空 / 解码失败时返回 {@code null}
     */
    public static String imageSignatureForTests(Image image) {
        if (image == null || image.isError()) {
            return null;
        }
        int width = (int) Math.round(image.getWidth());
        int height = (int) Math.round(image.getHeight());
        PixelReader reader = image.getPixelReader();
        if (reader == null || width <= 0 || height <= 0) {
            return null;
        }
        long hash = 0xcbf29ce484222325L;   // FNV-1a 64 位
        for (int gy = 0; gy < 8; gy++) {
            for (int gx = 0; gx < 8; gx++) {
                int x = Math.min(width - 1, (int) ((gx + 0.5) * width / 8.0));
                int y = Math.min(height - 1, (int) ((gy + 0.5) * height / 8.0));
                hash ^= reader.getArgb(x, y) & 0xffffffffL;
                hash *= 0x100000001b3L;
            }
        }
        return width + "x" + height + ":" + Long.toHexString(hash);
    }

    /** QA：当前真正挂在壁纸层上的那张图的签名；没加载时 {@code null}。 */
    public String wallpaperImageSignatureForTests() {
        return imageSignatureForTests(wallpaperImage);
    }

    /** QA：当前已解码进 {@link #wallpaperView} 的壁纸路径；没加载时 {@code null}。 */
    public String wallpaperSourceForTests() {
        return wallpaperSource;
    }

    /** QA：壁纸层当前挂的那张图（供断言像素/尺寸）；没加载时 {@code null}。 */
    public Image wallpaperImageForTests() {
        return wallpaperImage;
    }
}
