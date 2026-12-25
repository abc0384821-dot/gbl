package com.mclauncher.ui;

import com.mclauncher.SettingsStore;

import javafx.animation.Animation;
import javafx.animation.FadeTransition;
import javafx.animation.Interpolator;
import javafx.animation.KeyValue;
import javafx.animation.ParallelTransition;
import javafx.animation.TranslateTransition;
import javafx.application.Platform;
import javafx.event.Event;
import javafx.event.EventHandler;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.ComboBox;
import javafx.scene.control.PopupControl;
import javafx.stage.Window;
import javafx.util.Duration;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

/**
 * GBL 1.1.5 动画与弹层统一工具。
 *
 * <p>单一真源：时长 {@link #REVEAL}、缓动 {@link #EASE_BOTH}、入场位移 {@link #POPUP_OFFSET}。
 * 所有 150ms 都引用这里的常量，不写魔法数字。
 *
 * <p>reduceMotion 同时看已存在的 {@link SettingsStore#reduceMotion()} 与
 * {@code Scene.getPreferences().isReducedMotion()}。本项目锁定的 JavaFX 21 运行时尚未公开
 * 后一个 API，因此用反射安全探测；在提供该 API 的运行时上自动生效，缺失时安全降级为
 * 只按设置项判定，绝不因反射失败影响界面。
 *
 * <p>ComboBox 弹层是 {@link PopupControl}（独立 Window），不是 PopupWindow；
 * 弹层 scene 的样式表按完整资源 URL 去重挂载，深浅来回切不会叠加残留。
 */
public final class GblMotion {

    /** 入场 / 折叠动画时长：120–180ms 区间中值。 */
    public static final Duration REVEAL = Duration.millis(150);

    /** 统一缓动曲线。 */
    public static final Interpolator EASE_BOTH = Interpolator.EASE_BOTH;

    /** 类图里的别名，指向同一缓动实例。 */
    public static final Interpolator EASE = EASE_BOTH;

    /** 弹层入场起始位移（px）：轻微下滑，从 -6 回到 0。 */
    public static final double POPUP_OFFSET = -6.0;

    /**
     * 1.7.2：预热帧透明度，照 HMCL TransitionPane 的 PREPARATION_OPACITY = 0.00001。
     * 新页面在动画起跑前先以这个近乎全透明的状态参与一次完整 CSS / 布局 / 首帧渲染，
     * 把首帧的重活留在动画时钟之外（0.0 会被渲染器直接跳过，等于没预热）。
     */
    public static final double PREP_OPACITY = 0.00001;

    /** 与 ShellView 保持同一条完整资源 URL，模块路径下才能识别重复挂载。 */
    public static final String POPUP_THEME_CSS =
            GblMotion.class.getResource("/com/mclauncher/theme.css").toExternalForm();
    public static final String POPUP_DARK_CSS =
            GblMotion.class.getResource("/com/mclauncher/popup-dark.css").toExternalForm();

    /**
     * 1.3.3：主窗口那份"主题色/文字色映射"样式表。弹层是独立 Scene，不挂这份的话
     * 下拉里的选中项仍是原来的绿底绿字。由 {@code ThemeRuntime} 在生成映射表时注册。
     *
     * <p>1.7.9：从「一份列表」拆成两份 —— {@code EXTRA_POPUP_CSS} 只放浅/深都可挂的
     * （映射版 theme.css）；映射版 popup-dark.css 单独放 {@code EXTRA_POPUP_DARK_CSS}，
     * <b>只在深色下挂</b>。旧实现把映射后的 popup-dark.css 混进附加列表无条件挂到所有弹层，
     * 导致只要用了自定义主题色，浅色模式下所有下拉/右键菜单都变深色。
     */
    private static volatile List<String> EXTRA_POPUP_CSS = List.of();
    /** 1.7.9：映射版 popup-dark.css；null = 未生成（深色时退回原始 popup-dark.css）。 */
    private static volatile String EXTRA_POPUP_DARK_CSS;

    /** 1.7.9：每个弹层 scene 当前实际挂着的深色表（原表或映射版），切浅/换色时按它摘除。 */
    private static final Map<Scene, String> POPUP_DARK_APPLIED = new WeakHashMap<>();
    /** 1.7.9：每个弹层 scene 当前挂着的映射版附加表，自定义色被关掉/换表时摘掉旧表。 */
    private static final Map<Scene, List<String>> POPUP_EXTRA_APPLIED = new WeakHashMap<>();

    /** 正在播放的弹层入场动画：弱键，窗口关闭后自动回收。 */
    private static final Map<Window, Animation> POPUP_ANIMATIONS = new WeakHashMap<>();

    /** 记住每个 ComboBox 上一次入场的弹层，onHidden 时弹层可能已关闭，仍要复位。 */
    private static final Map<ComboBox<?>, Window> LAST_POPUP = new WeakHashMap<>();

    private GblMotion() {
        // 工具类，禁止实例化
    }

    /**
     * 当前场景是否允许播放新动效。设置项与系统偏好任一要求减少动效即返回 false。
     *
     * <p>1.4.7 起所有新动画（加载动效 / 3D 头像自转 / 循环滚动条）以本方法为唯一降级真源：
     * 新组件一律调它，禁止自己读 SettingsStore 或另写判断。本方法行为零改动。
     */
    public static boolean allowed(Scene scene) {
        try {
            if (SettingsStore.get().reduceMotion()) {
                return false;
            }
        } catch (Throwable ignored) {
            // 设置项读取失败按「允许」处理，避免启动早期无配置时卡住 UI
        }
        return !systemPrefersReducedMotion(scene);
    }

    /**
     * 1.7.2：脉冲对齐起播（照 HMCL TransitionPane 的起播顺序；动画时长 / 速度一个不改）。
     *
     * <p>JavaFX 的 Timeline / Transition 本来就走 60Hz 脉冲，真正让人看着「不是 60 帧」的是起播时机：
     * 点击那一刻场景图刚改过（切页 / 重建列表 / 弹层展开），同一拍里的 CSS、布局、首帧渲染会把
     * 动画开头几帧吃掉——时长没变，但中间跳帧。这里先等当前这拍把布局跑完
     * （{@code addPostLayoutPulseListener} + {@code Platform.requestNextPulse()}），再用
     * {@code Platform.runLater} 在下一次脉冲前 {@code playFromStart()}，动画从第 1 帧起完整上屏。
     *
     * @param scene       目标场景；null / 窗口未显示时直接播（单测 / 无头调用）
     * @param animation   要播的动画（应当是尚未起播的新动画；顶掉旧动画请先 stop）
     * @param stillWanted 可选守卫：每次真要播之前再问一次，返回 false 就放弃（已被 stop / 被新动画顶掉）
     */
    public static void playAligned(Scene scene, Animation animation, BooleanSupplier stillWanted) {
        if (animation == null) {
            return;
        }
        if (scene == null || scene.getWindow() == null || !scene.getWindow().isShowing()) {
            if (stillWanted == null || stillWanted.getAsBoolean()) {
                animation.playFromStart();
            }
            return;
        }
        final Runnable[] listener = new Runnable[1];
        listener[0] = () -> {
            scene.removePostLayoutPulseListener(listener[0]);
            Platform.runLater(() -> {
                if (stillWanted != null && !stillWanted.getAsBoolean()) {
                    return;
                }
                animation.playFromStart();
            });
        };
        Platform.runLater(() -> {
            if (stillWanted != null && !stillWanted.getAsBoolean()) {
                return;
            }
            if (scene.getWindow() == null || !scene.getWindow().isShowing()) {
                animation.playFromStart();
                return;
            }
            scene.addPostLayoutPulseListener(listener[0]);
            Platform.requestNextPulse();
        });
    }

    /** 1.7.2：脉冲对齐起播（无取消守卫）。 */
    public static void playAligned(Scene scene, Animation animation) {
        playAligned(scene, animation, null);
    }

    /**
     * 深色主题判定，口径与 ShellView.applyTheme() 一致：强制主题优先，否则看设置项。
     */
    public static boolean isDarkActive() {
        try {
            if (SystemTheme.isForced()) {
                return SystemTheme.isDark();
            }
            SettingsStore.ThemeMode mode = SettingsStore.get().theme();
            return mode == SettingsStore.ThemeMode.DARK
                    || (mode == SettingsStore.ThemeMode.SYSTEM && SystemTheme.isDark());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 给任意 ComboBox 接上深色弹层 + 150ms 入场，并<b>合并保留</b>调用方原有的
     * onShown / onHidden 回调（不覆盖）。
     *
     * @param box  目标下拉框，null 时直接返回
     * @param dark 深色判定 supplier；null 时退化为 {@link #isDarkActive()}
     */
    public static <T> void wireComboBox(ComboBox<T> box, BooleanSupplier dark) {
        if (box == null) {
            return;
        }
        EventHandler<Event> priorShown = box.getOnShown();
        EventHandler<Event> priorHidden = box.getOnHidden();

        box.setOnShown(e -> {
            if (priorShown != null) {
                priorShown.handle(e);
            }
            boolean useDark = dark == null ? isDarkActive() : dark.getAsBoolean();
            paintPopups(useDark);
            Window popup = showingPopupFor(box);
            if (popup != null) {
                LAST_POPUP.put(box, popup);
                animatePopupIn(popup);
            }
        });
        box.setOnHidden(e -> {
            if (priorHidden != null) {
                priorHidden.handle(e);
            }
            Window popup = LAST_POPUP.remove(box);
            if (popup == null) {
                popup = showingPopupFor(box);
            }
            if (popup != null) {
                resetPopup(popup);
            }
        });
    }

    /**
     * 弹层入场：opacity 0→1 + translateY -6→0，150ms EASE_BOTH。
     * 出场不做动画（公开 API 不可控），由 onHidden 复位，下次展开无残留。
     */
    public static void animatePopupIn(Window popup) {
        if (popup == null || popup.getScene() == null) {
            return;
        }
        resetPopup(popup);
        Node root = popup.getScene().getRoot();
        if (root == null || !allowed(popup.getScene())) {
            return;
        }
        root.setOpacity(0.0);
        root.setTranslateY(POPUP_OFFSET);

        FadeTransition fade = new FadeTransition(REVEAL, root);
        fade.setFromValue(0.0);
        fade.setToValue(1.0);
        fade.setInterpolator(EASE_BOTH);

        TranslateTransition slide = new TranslateTransition(REVEAL, root);
        slide.setFromY(POPUP_OFFSET);
        slide.setToY(0.0);
        slide.setInterpolator(EASE_BOTH);

        ParallelTransition animation = new ParallelTransition(fade, slide);
        animation.setOnFinished(e -> {
            root.setOpacity(1.0);
            root.setTranslateY(0.0);
            if (POPUP_ANIMATIONS.get(popup) == animation) {
                POPUP_ANIMATIONS.remove(popup);
            }
        });
        POPUP_ANIMATIONS.put(popup, animation);
        // 1.7.2：弹层展开先等这一拍布局跑完再起播（HMCL 脉冲对齐）；被 resetPopup 收掉则守卫放弃。
        playAligned(popup.getScene(), animation, () -> POPUP_ANIMATIONS.get(popup) == animation);
    }

    /** 复位弹层根节点状态，并停掉可能仍在跑的入场动画。 */
    public static void resetPopup(Window popup) {
        if (popup == null) {
            return;
        }
        Animation running = POPUP_ANIMATIONS.remove(popup);
        if (running != null) {
            running.stop();
        }
        if (popup.getScene() == null || popup.getScene().getRoot() == null) {
            return;
        }
        Node root = popup.getScene().getRoot();
        root.setOpacity(1.0);
        root.setTranslateY(0.0);
    }

    /**
     * 给所有可见 ComboBox / ContextMenu 弹层挂样式表：浅色只挂 theme.css（+ 映射版 theme.css），
     * 深色再追加<b>一份</b>深色表（有映射版 popup-dark.css 就挂映射版，否则挂原表）。
     *
     * <p>1.7.9：浅色分支会主动摘掉深色表（含映射版），深色分支保证深色表排在最后覆盖浅色规则。
     * 这样自定义主题色下浅色弹层保持白底、深色弹层保持深底，深浅切换不残留。
     */
    public static void paintPopups(boolean dark) {
        String mappedDark = EXTRA_POPUP_DARK_CSS;
        String wantDark = dark ? (mappedDark != null ? mappedDark : POPUP_DARK_CSS) : null;
        for (Window window : Window.getWindows()) {
            if (!(window instanceof PopupControl popup) || popup.getScene() == null) {
                continue;
            }
            Scene popupScene = popup.getScene();
            List<String> sheets = popupScene.getStylesheets();
            if (!sheets.contains(POPUP_THEME_CSS)) {
                sheets.add(POPUP_THEME_CSS);
            }
            // 1.3.3：主窗口那份「主题色/文字色映射」样式表，弹层也挂同一份，否则下拉里
            // 选中项还是原来的绿底绿字。只挂映射版 theme.css（深浅通用）；映射版深色表
            // 不在这里无条件加，见下方 wantDark。
            List<String> extra = EXTRA_POPUP_CSS;
            List<String> prevExtra = POPUP_EXTRA_APPLIED.get(popupScene);
            if (prevExtra != null) {
                for (String url : prevExtra) {
                    if (!extra.contains(url)) {
                        sheets.remove(url);   // 换了主题色 / 关掉自定义色：旧映射表摘掉
                    }
                }
            }
            for (String url : extra) {
                if (!sheets.contains(url)) {
                    sheets.add(url);
                }
            }
            if (extra.isEmpty()) {
                POPUP_EXTRA_APPLIED.remove(popupScene);
            } else {
                POPUP_EXTRA_APPLIED.put(popupScene, extra);
            }
            String prevDark = POPUP_DARK_APPLIED.get(popupScene);
            if (wantDark != null) {
                // 深色表必须排在 theme.css / 映射版 theme.css 之后：它要盖住浅色规则。
                boolean ordered = sheets.contains(wantDark)
                        && sheets.indexOf(wantDark) == sheets.size() - 1;
                if (!ordered) {
                    sheets.remove(POPUP_DARK_CSS);
                    if (mappedDark != null) {
                        sheets.remove(mappedDark);
                    }
                    sheets.remove(wantDark);
                    sheets.add(wantDark);
                }
                POPUP_DARK_APPLIED.put(popupScene, wantDark);
            } else {
                // 1.7.9：浅色 — 摘干净深色表（原表 + 之前挂过的映射版），绝不残留深底。
                sheets.remove(POPUP_DARK_CSS);
                if (prevDark != null) {
                    sheets.remove(prevDark);
                }
                if (mappedDark != null) {
                    sheets.remove(mappedDark);
                }
                POPUP_DARK_APPLIED.remove(popupScene);
            }
        }
    }

    /**
     * 1.3.3：注册"额外的弹层样式表"（浅/深通用的映射版 theme.css）。
     * 传空表示没有自定义，弹层退回原样式表；同时清掉映射版深色表。
     */
    public static void setExtraPopupStylesheets(List<String> urls) {
        setExtraPopupStylesheets(urls, null);
    }

    /**
     * 1.7.9：注册弹层附加样式表 —— {@code urls} 为浅/深通用（映射版 theme.css），
     * {@code darkUrl} 为映射版 popup-dark.css（只在深色下挂，浅色绝不挂）。
     */
    public static void setExtraPopupStylesheets(List<String> urls, String darkUrl) {
        EXTRA_POPUP_CSS = urls == null ? List.of() : List.copyOf(urls);
        EXTRA_POPUP_DARK_CSS = (darkUrl == null || darkUrl.isBlank()) ? null : darkUrl;
    }

    /** 切回浅色时摘掉所有弹层样式表，防止深→浅→深残留；映射版深色表按记录一并摘除。 */
    public static void stripPopupStyles() {
        for (Window window : Window.getWindows()) {
            if (!(window instanceof PopupControl popup) || popup.getScene() == null) {
                continue;
            }
            Scene popupScene = popup.getScene();
            List<String> sheets = popupScene.getStylesheets();
            sheets.remove(POPUP_DARK_CSS);
            sheets.remove(POPUP_THEME_CSS);
            if (EXTRA_POPUP_DARK_CSS != null) {
                sheets.remove(EXTRA_POPUP_DARK_CSS);
            }
            String prevDark = POPUP_DARK_APPLIED.remove(popupScene);
            if (prevDark != null) {
                sheets.remove(prevDark);
            }
            List<String> prevExtra = POPUP_EXTRA_APPLIED.remove(popupScene);
            if (prevExtra != null) {
                for (String url : prevExtra) {
                    sheets.remove(url);
                }
            }
            for (String url : EXTRA_POPUP_CSS) {
                sheets.remove(url);
            }
            resetPopup(popup);
        }
    }

    /** 找到当前正显示、且属于该 ComboBox 所在窗口的弹层。 */
    private static Window showingPopupFor(ComboBox<?> box) {
        Window owner = box.getScene() == null ? null : box.getScene().getWindow();
        Window best = null;
        for (Window window : Window.getWindows()) {
            if (!(window instanceof PopupControl popup) || !popup.isShowing()
                    || popup.getScene() == null) {
                continue;
            }
            if (owner != null && popup.getOwnerWindow() != owner) {
                continue;
            }
            best = popup;
        }
        return best;
    }

    /** 反射探测系统「减少动态效果」偏好；JavaFX 21 无该 API 时返回 false。 */
    private static boolean systemPrefersReducedMotion(Scene scene) {
        Boolean fromScene = readReducedMotion(scene, "getPreferences");
        if (fromScene != null) {
            return fromScene;
        }
        try {
            Class<?> platform = Class.forName("javafx.application.Platform");
            Method get = platform.getMethod("getPreferences");
            Object preferences = get.invoke(null);
            return Boolean.TRUE.equals(readBoolean(preferences));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Boolean readReducedMotion(Scene scene, String getterName) {
        if (scene == null) {
            return null;
        }
        try {
            Method get = scene.getClass().getMethod(getterName);
            Object preferences = get.invoke(scene);
            return readBoolean(preferences);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Boolean readBoolean(Object preferences) {
        if (preferences == null) {
            return null;
        }
        try {
            Method isReduced = preferences.getClass().getMethod("isReducedMotion");
            Object value = isReduced.invoke(preferences);
            return value instanceof Boolean b ? b : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
