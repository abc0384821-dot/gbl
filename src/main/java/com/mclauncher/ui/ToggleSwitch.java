package com.mclauncher.ui;

import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.collections.ListChangeListener;
import javafx.scene.CacheHint;
import javafx.scene.Cursor;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.transform.Scale;
import javafx.util.Duration;

/**
 * 自绘开关（1.5：由「药丸滑动」改为 HMCL 那种<b>圆形单选</b>）。
 *
 * <p>JavaFX 没有原生 Switch，CheckBox / ToggleButton 改皮都会带灰底方块或原生焦点环，跟这套界面用不上。
 * 这里用同心圆叠出 HMCL 的观感：
 * <ul>
 *   <li><b>未选</b>：一圈灰色圆环（空心），圆心不放绿点；</li>
 *   <li><b>选中</b>：圆环变品牌绿 + 圆心一颗绿色实心圆点；</li>
 *   <li><b>点击动画</b>：绿点从圆心 scale 0 → 略微过冲 1.1 → 回弹到 1（弹出感）；
 *       关闭时绿点从 1 缩回 0（蓝点收回），圆环随之由绿回灰。</li>
 * </ul>
 *
 * <p><b>配色随深浅主题自动切换</b>：品牌绿在深浅两套主题里都是 {@code #37a85a}（见 theme.css 的
 * {@code .toggle-track.on}），未选灰环按主题取 {@code #c9d2dd}（浅）/ {@code #4a5665}（深）。
 * 监听所在 {@link Scene} 根节点的 {@code .dark} 样式类变化即时重上色，所以无需再往 theme.css
 * 加任何新类（着色走内联、主题可对换）。焦点环仍复用既有 {@code .toggle-ring} 规则。
 *
 * <p><b>开关动画永远播放</b>：它不受「按钮特效」总开关或全局涟漪系统影响 —— {@code ShellView}
 * 已把 {@code .toggle-switch} 列入 NO_RIPPLE（涟漪禁区），本控件自身也不再绘制任何涟漪。
 *
 * <p>公共 API 与旧版完全一致：{@link #getSelected()} / {@link #setSelected(boolean)} /
 * {@link #selectedProperty()}，{@code ShellView} 里的大量调用点无需改动。程序赋值与构造初值
 * 一律瞬间落位（开屏不会一屏开关一起弹）。键盘可达：Tab 聚焦、空格 / 回车切换。
 *
 * <p><b>1.5.1 动画修复</b>：见 {@link #FP_1_5_1_TOGGLE}。旧实现直接改 {@code dot.scaleXProperty()}
 * 会让圆点绕「节点局部原点 (0,0)」缩放 —— 而圆点几何中心在 (11,11)，于是缩放时圆心被一起拖走，
 * 视觉上是从左上角甩进来而不是从圆心弹出，用户感受就是「动画看不见」。现改为带 pivot 的
 * {@link Scale} 变换（pivot 固定在圆心），并给圆点开纹理缓存 + {@link CacheHint#SCALE}：
 * 缩放走 GPU 纹理、不每帧重新栅格化圆形，连点也不再「卡卡的」。
 */
public class ToggleSwitch extends Pane {

    /** 1.5 指纹：构建门禁扫常量池用，勿改这串字。 */
    public static final String FP_1_5_TOGGLE = "GBL 1.5 开关改为HMCL圆形单选与弹出动画";
    /** 1.5.1 指纹：圆形单选动画修复与药丸开关分流，构建门禁扫常量池用。 */
    public static final String FP_1_5_1_TOGGLE = "GBL 1.5.1 圆形单选动画修复与药丸开关分流";
    static {
        System.err.println("[ui] " + FP_1_5_TOGGLE);
        System.err.println("[ui] " + FP_1_5_1_TOGGLE);
    }

    /** 控件边长（正方形）。 */
    private static final double SIZE = 22;
    /** 圆心。 */
    private static final double CX = SIZE / 2;
    private static final double CY = SIZE / 2;
    /** 外圈半径（描边宽度 2，外缘直径 = 2*r + 2 = 18，落在 22 的框里留 2px 边）。 */
    private static final double RING_R = 8;
    /** 圆心实心点半径（直径 9）。 */
    private static final double DOT_R = 4.5;
    /** 焦点环半径（比外圈再大一圈；描边颜色由 CSS 的 .toggle-ring 给）。 */
    private static final double FOCUS_R = 10.5;

    /** 品牌绿（深浅主题一致，取自 theme.css 的 .toggle-track.on）。 */
    private static final Color ACCENT = Color.web("#37a85a");
    /** 未选灰环：浅色主题。 */
    private static final Color OFF_RING_LIGHT = Color.web("#c9d2dd");
    /** 未选灰环：深色主题（与 theme.css .dark .toggle-track 同族灰）。 */
    private static final Color OFF_RING_DARK = Color.web("#4a5665");

    /**
     * 选中时圆心点「过冲再回弹」的时间点：0ms 起、140ms 到 1.10、260ms 收成 1.0。
     * 1.5.1：较 1.5 的 110/180ms 略放慢，让整段弹出肉眼看得清（不是加速，是为了「看得见」）。
     */
    private static final Duration POP_UP_A = Duration.millis(140);
    private static final Duration POP_UP_B = Duration.millis(260);
    /** 关闭时圆心点缩回 0 的时长。 */
    private static final Duration RETRACT = Duration.millis(200);
    /** 过冲峰值：略大于 1，制造 HMCL 那种轻微弹性。 */
    private static final double OVERSHOOT = 1.10;

    private final BooleanProperty selected = new SimpleBooleanProperty(false);

    /** 外圈圆环：未选灰、选中绿（颜色由 {@link #refreshColors()} 按主题/状态直接设）。 */
    private final Circle ring = new Circle(RING_R);
    /** 圆心实心点：选中时从 0 scale 弹出；关闭时缩回 0。 */
    private final Circle dot = new Circle(DOT_R);
    /** 键盘聚焦环：复用既有 .toggle-ring 的聚焦规则（描边由 CSS 控制）。 */
    private final Circle focus = new Circle(FOCUS_R);
    /**
     * 1.5.1 关键修复：缩放圆点用的变换，pivot 钉在圆心 (CX,CY)。
     * 早先直接动 {@code dot.scaleXProperty()} 是绕节点局部原点 (0,0) 缩，
     * 圆点几何中心却在 (11,11)，缩放时圆心被拖走，动画看起来是「从左上角甩进来」。
     */
    private final Scale dotScale = new Scale(1, 1, CX, CY);

    private Timeline anim;
    /** 当前是否深色主题（监听场景根节点的 .dark 类）。 */
    private boolean dark;
    /** true = 本次 selected 变化来自用户交互，属性监听器跳过瞬间重绘（改由动画驱动）。 */
    private boolean userDriven;

    /**
     * 初值必须真的写进 {@link #selected}（历史教训：形参盖字段导致开关永远默认 OFF）。
     * 走 setSelected → 监听器瞬间落位，不开屏动画。
     */
    public ToggleSwitch(boolean on) {
        // 保留 "toggle-switch" 类：theme.css 的 :focused / :disabled 规则、以及 ShellView 的涟漪禁区
        // 白名单（NO_RIPPLE_STYLE_CLASSES 含 "toggle-switch"）都靠它命中。
        getStyleClass().add("toggle-switch");

        ring.setCenterX(CX);
        ring.setCenterY(CY);
        ring.setFill(Color.TRANSPARENT);
        ring.setStrokeWidth(2);
        ring.getStyleClass().add("toggle-radio-ring");

        dot.setCenterX(CX);
        dot.setCenterY(CY);
        dot.setStroke(null);
        dot.getStyleClass().add("toggle-radio-dot");
        // 圆点缩放走 GPU 纹理：不每帧重栅格化圆形，连点也不掉帧。
        dot.setCache(true);
        dot.setCacheHint(CacheHint.SCALE);
        // pivot 固定在圆心，缩放才是「从圆心长出 / 收回」而不是绕 (0,0) 甩动。
        dot.getTransforms().add(dotScale);

        focus.setCenterX(CX);
        focus.setCenterY(CY);
        focus.setFill(Color.TRANSPARENT);
        focus.getStyleClass().add("toggle-ring");

        // 焦点环在最底层，外圈其次，圆点在最上。
        getChildren().addAll(focus, ring, dot);

        // ★ 防「黑点」：JavaFX 的 Circle 默认 fill 是黑色。这里在构造期就给死非黑配色
        //   （浅色主题灰环 + 品牌绿圆点），即便场景还没绑定、refreshColors 还没跑，也绝不出现黑点。
        //   绑定场景后再按 .dark 校正成深色灰环。见 refreshColors()。
        ring.setStroke(OFF_RING_LIGHT);
        dot.setFill(ACCENT);

        setCursor(Cursor.HAND);
        setMinSize(SIZE, SIZE);
        setPrefSize(SIZE, SIZE);
        setMaxSize(SIZE, SIZE);
        setFocusTraversable(true);
        selectedProperty().addListener((obs, ov, nv) -> {
            if (!userDriven) {
                applyImmediate(nv);   // 程序赋值 / 初值：瞬间落位，不开屏齐弹
            }
        });
        setSelected(on);
        applyImmediate(getSelected());

        // 主题：跟随所在 Scene 根节点的 .dark 样式类，深浅切换即时重上色。
        sceneProperty().addListener((o, ov, sc) -> {
            if (sc != null) {
                bindTheme(sc.getRoot());
            }
        });
        if (getScene() != null) {
            bindTheme(getScene().getRoot());
        }

        setOnMouseClicked(e -> {
            toggleByUser();
            e.consume();
        });
        setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.SPACE || e.getCode() == KeyCode.ENTER) {
                toggleByUser();
                e.consume();
            }
        });
    }

    public boolean getSelected() {
        return selected.get();
    }

    /** 程序设置：瞬间落位，不播动画（开屏 / 配置回填不会一屏开关一起弹）。 */
    public void setSelected(boolean value) {
        selected.set(value);
    }

    public BooleanProperty selectedProperty() {
        return selected;
    }

    // ---------------------------------------------------------------- 主题

    /** 绑定到场景根节点：读当前 .dark，并在其样式类变化时重上色。 */
    private void bindTheme(Parent root) {
        if (root == null) {
            return;
        }
        dark = root.getStyleClass().contains("dark");
        refreshColors();
        root.getStyleClass().addListener((ListChangeListener<String>) c -> {
            boolean d = root.getStyleClass().contains("dark");
            if (d != dark) {
                dark = d;
                refreshColors();
            }
        });
    }

    /** 按当前主题与选中态重设外圈 / 圆点颜色。 */
    private void refreshColors() {
        dot.setFill(ACCENT);
        ring.setStroke(getSelected() ? ACCENT : (dark ? OFF_RING_DARK : OFF_RING_LIGHT));
    }

    // ---------------------------------------------------------------- 交互与动画
    // 下面两个方法用 protected：PillSwitch 继承本类复用「属性 / 交互 / 涟漪禁区 / 键盘」骨架，
    // 只替换外观与动画实现（1.4.x 药丸）。勿改成 private，否则子类无法覆写。

    /** 用户交互专用入口：先改语义值，再用 Timeline 把圆点的弹出 / 收回平滑推过去。 */
    private void toggleByUser() {
        boolean next = !getSelected();
        userDriven = true;
        try {
            selected.set(next);
        } finally {
            userDriven = false;
        }
        animateTo(next);
    }

    /** 瞬间落位：构造器初值与程序设置走这里。 */
    protected void applyImmediate(boolean on) {
        stopAnim();
        setDotScale(on ? 1 : 0);
        refreshColors();
    }

    /**
     * HMCL 式弹出动画：
     * <ul>
     *   <li>选中：圆点 scale 0 → {@link #OVERSHOOT}（{@link #POP_UP_A}）→ 1.0（{@link #POP_UP_B}），
     *       同时圆环立刻转绿；</li>
     *   <li>取消：圆点 scale 1 → 0（{@link #RETRACT}），播完圆环再回灰。</li>
     * </ul>
     * 用带 pivot 的 {@link Scale} 而非直接改节点 scaleX/scaleY：圆点是圆，pivot 钉在圆心，
     * 缩放就是「从圆心里长出来 / 缩回去」，且走缓存纹理，不每帧重栅格化。
     */
    protected void animateTo(boolean on) {
        stopAnim();
        double from = dotScale.getX();
        if (on) {
            ring.setStroke(ACCENT);   // 选中：环立即转绿
            anim = new Timeline(
                    new KeyFrame(Duration.ZERO,
                            new KeyValue(dotScale.xProperty(), Math.max(from, 0.001), Interpolator.EASE_OUT),
                            new KeyValue(dotScale.yProperty(), Math.max(from, 0.001), Interpolator.EASE_OUT)),
                    new KeyFrame(POP_UP_A,
                            new KeyValue(dotScale.xProperty(), OVERSHOOT, Interpolator.EASE_OUT),
                            new KeyValue(dotScale.yProperty(), OVERSHOOT, Interpolator.EASE_OUT)),
                    new KeyFrame(POP_UP_B,
                            new KeyValue(dotScale.xProperty(), 1.0, Interpolator.EASE_BOTH),
                            new KeyValue(dotScale.yProperty(), 1.0, Interpolator.EASE_BOTH)));
            anim.setOnFinished(e -> {
                anim = null;
                setDotScale(1);
            });
        } else {
            anim = new Timeline(
                    new KeyFrame(Duration.ZERO,
                            new KeyValue(dotScale.xProperty(), Math.max(from, 0.001), Interpolator.EASE_IN),
                            new KeyValue(dotScale.yProperty(), Math.max(from, 0.001), Interpolator.EASE_IN)),
                    new KeyFrame(RETRACT,
                            new KeyValue(dotScale.xProperty(), 0.0, Interpolator.EASE_IN),
                            new KeyValue(dotScale.yProperty(), 0.0, Interpolator.EASE_IN)));
            anim.setOnFinished(e -> {
                anim = null;
                setDotScale(0);
                refreshColors();   // 圆点收回后圆环才回灰（选中态已被 selected 改成 false）
            });
        }
        anim.play();
    }

    /** 停掉当前动画；覆写动画的子类也会用这个方法做互斥。 */
    protected final void stopAnim() {
        if (anim != null) {
            anim.stop();
            anim = null;
        }
    }

    private void setDotScale(double s) {
        dotScale.setX(s);
        dotScale.setY(s);
    }
}
