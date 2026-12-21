package com.mclauncher.ui;

import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.collections.ListChangeListener;
import javafx.scene.Cursor;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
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
 * <p><b>1.5.2 动画还原</b>：按用户要求，动画逐字还原到 1.5 原实现 —— 直接驱动
 * {@code dot.scaleXProperty()} / {@code dot.scaleYProperty()}：0ms 起、110ms EASE_OUT 到 1.1、
 * 180ms EASE_BOTH 回到 1.0；取消走 140ms EASE_IN 缩回 0。1.5.1 引入的带 pivot 的
 * {@code Scale} 变换与纹理缓存一并撤除；{@link #FP_1_5_1_TOGGLE} 指纹保留不删（药丸开关分流照旧）。
 */
public class ToggleSwitch extends Pane {

    /** 1.5 指纹：构建门禁扫常量池用，勿改这串字。 */
    public static final String FP_1_5_TOGGLE = "GBL 1.5 开关改为HMCL圆形单选与弹出动画";
    /** 1.5.1 指纹：圆形单选动画修复与药丸开关分流，构建门禁扫常量池用。 */
    public static final String FP_1_5_1_TOGGLE = "GBL 1.5.1 圆形单选动画修复与药丸开关分流";
    /** 1.5.2 指纹：圆形单选开关动画还原 1.5 原版（三帧 scaleX/scaleY）。历史指纹一条不删。 */
    public static final String FP_1_5_2_TOGGLE = "GBL 1.5.2 圆形开关动画还原1.5·110/180/140ms三帧";
    static {
        System.err.println("[ui] " + FP_1_5_TOGGLE);
        System.err.println("[ui] " + FP_1_5_1_TOGGLE);
        System.err.println("[ui] " + FP_1_5_2_TOGGLE);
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

    /** 1.5 原版时长（逐字还原）：0ms 起、110ms 到 1.1、180ms 收成 1.0。 */
    private static final Duration POP_UP_A = Duration.millis(110);
    private static final Duration POP_UP_B = Duration.millis(180);
    /** 1.5 原版：关闭时圆心点缩回 0 的时长。 */
    private static final Duration RETRACT = Duration.millis(140);
    /** 过冲峰值：略大于 1，制造 HMCL 那种轻微弹性。 */
    private static final double OVERSHOOT = 1.1;

    private final BooleanProperty selected = new SimpleBooleanProperty(false);

    /** 外圈圆环：未选灰、选中绿（颜色由 {@link #refreshColors()} 按主题/状态直接设）。 */
    private final Circle ring = new Circle(RING_R);
    /** 圆心实心点：选中时从 0 scale 弹出；关闭时缩回 0。 */
    private final Circle dot = new Circle(DOT_R);
    /** 键盘聚焦环：复用既有 .toggle-ring 的聚焦规则（描边由 CSS 控制）。 */
    private final Circle focus = new Circle(FOCUS_R);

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
     * HMCL 式弹出动画（1.5 原版逐字还原）：
     * <ul>
     *   <li>选中：圆点 scale 从当前值（下限 0.001）→ {@link #OVERSHOOT}（110ms，EASE_OUT）
     *       → 1.0（180ms，EASE_BOTH），同时圆环立刻转绿；</li>
     *   <li>取消：圆点 scale 从当前值（下限 0.001）→ 0（140ms，EASE_IN），播完圆环再回灰。</li>
     * </ul>
     * 直接驱动 {@code dot.scaleXProperty()} / {@code dot.scaleYProperty()}（1.5 原实现），
     * 不再用带 pivot 的 {@code Scale} 变换与纹理缓存。
     */
    protected void animateTo(boolean on) {
        stopAnim();
        double from = dot.getScaleX();
        final Timeline next;
        if (on) {
            ring.setStroke(ACCENT);   // 选中：环立即转绿
            next = new Timeline(
                    new KeyFrame(Duration.ZERO,
                            new KeyValue(dot.scaleXProperty(), Math.max(from, 0.001), Interpolator.EASE_OUT),
                            new KeyValue(dot.scaleYProperty(), Math.max(from, 0.001), Interpolator.EASE_OUT)),
                    new KeyFrame(POP_UP_A,
                            new KeyValue(dot.scaleXProperty(), OVERSHOOT, Interpolator.EASE_OUT),
                            new KeyValue(dot.scaleYProperty(), OVERSHOOT, Interpolator.EASE_OUT)),
                    new KeyFrame(POP_UP_B,
                            new KeyValue(dot.scaleXProperty(), 1.0, Interpolator.EASE_BOTH),
                            new KeyValue(dot.scaleYProperty(), 1.0, Interpolator.EASE_BOTH)));
            next.setOnFinished(e -> {
                if (anim == next) {
                    anim = null;
                }
                setDotScale(1);
            });
        } else {
            next = new Timeline(
                    new KeyFrame(Duration.ZERO,
                            new KeyValue(dot.scaleXProperty(), Math.max(from, 0.001), Interpolator.EASE_IN),
                            new KeyValue(dot.scaleYProperty(), Math.max(from, 0.001), Interpolator.EASE_IN)),
                    new KeyFrame(RETRACT,
                            new KeyValue(dot.scaleXProperty(), 0.0, Interpolator.EASE_IN),
                            new KeyValue(dot.scaleYProperty(), 0.0, Interpolator.EASE_IN)));
            next.setOnFinished(e -> {
                if (anim == next) {
                    anim = null;
                }
                setDotScale(0);
                refreshColors();   // 圆点收回后圆环才回灰（选中态已被 selected 改成 false）
            });
        }
        anim = next;
        // 1.7.2：脉冲对齐起播（照 HMCL；时长 110/180/140ms 一个不改）；被 stopAnim / 新点击顶掉时守卫放弃。
        GblMotion.playAligned(getScene(), next, () -> anim == next);
    }

    /** 停掉当前动画；覆写动画的子类也会用这个方法做互斥。 */
    protected final void stopAnim() {
        if (anim != null) {
            anim.stop();
            anim = null;
        }
    }

    private void setDotScale(double s) {
        dot.setScaleX(s);
        dot.setScaleY(s);
    }
}
