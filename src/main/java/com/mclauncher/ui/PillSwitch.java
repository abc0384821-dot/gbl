package com.mclauncher.ui;

import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.scene.CacheHint;
import javafx.scene.shape.Rectangle;
import javafx.util.Duration;

/**
 * 药丸开关：1.4.x 旧实现的原样回归（1.5 曾一刀切成圆形单选，用户要求「以前有这种按钮的地方改回去」）。
 *
 * <p><b>几何完全照 1.4.9 的 {@code ToggleSwitch.class} 字节码还原</b>（反编译实测常量）：
 * 轨道 34×20、滑块 16×16、留边 2px、描边 2px；轨道圆角 20（半高＝全圆头）、滑块圆角 16。
 * 滑块 OFF 时 x=2、ON 时 x=16（+16 = 轨道宽 34 − 滑块 16 − 右边 2），y 恒为 2。
 * 绿色底层 {@code onLayer} 用 opacity 0→1 淡入，与滑块 x 同步走 200ms {@link Interpolator#EASE_BOTH}。
 *
 * <p><b>样式类沿用 1.4.x</b>：根节点 {@code toggle-switch}（命中 theme.css 与 ShellView 的涟漪禁区），
 * 四片各挂 {@code toggle-piece}；轨道 {@code toggle-track}、绿底层 {@code toggle-track on}、
 * 焦点描边 {@code toggle-ring}、滑块 {@code toggle-thumb}。配色全部交给 theme.css
 * （浅色 {@code .toggle-track} / 深色 {@code .dark .toggle-track} 已存在，无需新增规则），
 * 深浅主题自动切换。
 *
 * <p><b>为什么 extends {@link ToggleSwitch}</b>：公共 API（{@link #getSelected()} /
 * {@link #setSelected(boolean)} / {@link #selectedProperty()}）与构造签名 {@code (boolean)} 完全一致，
 * ShellView 里所有调用点、以及 {@code Snapshot} 自测里按 {@code instanceof ToggleSwitch} 找开关的逻辑
 * 都不用改。本类只覆写外观与动画（{@link #applyImmediate(boolean)} / {@link #animateTo(boolean)}），
 * 其余（属性、点击/键盘交互、涟漪禁区指纹）复用父类。
 */
public final class PillSwitch extends ToggleSwitch {

    /** 1.5.1 指纹：药丸开关回归，构建门禁扫常量池用。 */
    public static final String FP_1_5_1_PILL = "GBL 1.5.1 药丸开关回归1.4.x几何34x20滑块200ms";
    static {
        System.err.println("[ui] " + FP_1_5_1_PILL);
    }

    /** 轨道宽。 */
    private static final double W = 34;
    /** 轨道高。 */
    private static final double H = 20;
    /** 滑块边长。 */
    private static final double THUMB = 16;
    /** 滑块离轨道边缘的留白。 */
    private static final double PAD = 2;
    /** 焦点描边宽度。 */
    private static final double RING = 2;
    /** 滑动时长：1.4.9 字节码 SLIDE_DURATION = 200ms，不加速。 */
    private static final Duration SLIDE_DURATION = Duration.millis(200);

    /** 灰底轨道（常驻）。 */
    private final Rectangle track;
    /** 绿色底层：opacity 0→1 淡入实现「轨道由灰转绿」。 */
    private final Rectangle onLayer;
    /** 焦点描边：平时透明，键盘聚焦时由 .toggle-switch:focused .toggle-ring 描绿。 */
    private final Rectangle ringRect;
    /** 白色滑块。 */
    private final Rectangle thumb;

    /** 当前滑动动画；{@code null} = 空闲。 */
    private Timeline slide;
    /** 轨道 .on 类是否已挂，避免重复改样式类。 */
    private boolean trackOnApplied;

    /**
     * 构造签名与 {@link ToggleSwitch#ToggleSwitch(boolean)} 对齐。
     *
     * <p>注意：父类构造期会回调被覆写的 {@link #applyImmediate(boolean)}，那时本类字段尚未初始化，
     * 覆写方法用 {@code null} 判定跳过；本构造体在字段就绪后再补一次瞬间落位。
     */
    public PillSwitch(boolean on) {
        super(on);

        track = new Rectangle(W, H);
        onLayer = new Rectangle(W, H);
        ringRect = new Rectangle(W - 2 * PAD, H - 2 * PAD);
        thumb = new Rectangle(THUMB, THUMB);

        // 父类构造过一圈圆形单选的 child（focus/ring/dot），这里整组换成药丸四件套。
        // 父类字段仍被其私有 refreshColors 引用，但节点已脱离场景树，不参与绘制，无副作用。
        getChildren().clear();

        for (Rectangle piece : new Rectangle[] {track, onLayer, ringRect, thumb}) {
            piece.getStyleClass().add("toggle-piece");
        }
        track.getStyleClass().add("toggle-track");
        onLayer.getStyleClass().addAll("toggle-track", "on");
        ringRect.getStyleClass().add("toggle-ring");
        thumb.getStyleClass().add("toggle-thumb");

        // 圆角：轨道/绿底层半高 10 = 全圆头；滑块/描边 16×16 圆角 16 = 正圆头。
        track.setArcWidth(H);
        track.setArcHeight(H);
        onLayer.setArcWidth(H);
        onLayer.setArcHeight(H);
        thumb.setArcWidth(THUMB);
        thumb.setArcHeight(THUMB);
        ringRect.setArcWidth(THUMB);
        ringRect.setArcHeight(THUMB);

        ringRect.setStrokeWidth(RING);
        ringRect.setTranslateX(PAD);
        ringRect.setTranslateY(PAD);

        // 滑块做 transform 动画，开纹理缓存走 GPU，连点不重栅格化。
        thumb.setCache(true);
        thumb.setCacheHint(CacheHint.SCALE);

        getChildren().addAll(track, onLayer, ringRect, thumb);

        setMinSize(W, H);
        setPrefSize(W, H);
        setMaxSize(W, H);

        // 字段就绪后真正落位（父类构造期那次被 null 判定跳过了）。
        applyImmediate(getSelected());
    }

    /**
     * 瞬间落位（程序赋值 / 初值）：停动画、滑块贴边、绿底层 0/1、轨道 .on 同步。
     * 父类构造期回调时本类字段还是 null，直接跳过，避免 NPE。
     */
    @Override
    protected void applyImmediate(boolean on) {
        if (track == null) {
            return;
        }
        stopSlide();
        thumb.setX(on ? THUMB : PAD);
        thumb.setY(PAD);
        onLayer.setOpacity(on ? 1.0 : 0.0);
        setTrackOn(on);
    }

    /**
     * 1.4.x 药丸滑动：滑块 x 与绿底层 opacity 同时从当前值过渡到终值，200ms EASE_BOTH。
     * 关→开时先让绿底层保持不透明再淡出，避免绿底先灭、滑块还在半路的「闪一下灰」。
     */
    @Override
    protected void animateTo(boolean on) {
        stopSlide();
        double fromX = thumb.getX();
        double toX = on ? THUMB : PAD;
        double fromOpacity = onLayer.getOpacity();
        double toOpacity = on ? 1.0 : 0.0;

        if (!on && trackOnApplied) {
            // 关闭瞬间：绿底先留住，随滑块一起淡出；轨道 .on 先摘。
            onLayer.setOpacity(1.0);
            fromOpacity = 1.0;
            setTrackOn(false);
        }

        if (fromX == toX && fromOpacity == toOpacity) {
            setTrackOn(on);
            return;
        }

        Timeline next = new Timeline(
                new KeyFrame(Duration.ZERO,
                        new KeyValue(thumb.xProperty(), fromX, Interpolator.EASE_BOTH),
                        new KeyValue(onLayer.opacityProperty(), fromOpacity, Interpolator.EASE_BOTH)),
                new KeyFrame(SLIDE_DURATION,
                        new KeyValue(thumb.xProperty(), toX, Interpolator.EASE_BOTH),
                        new KeyValue(onLayer.opacityProperty(), toOpacity, Interpolator.EASE_BOTH)));
        slide = next;
        next.setOnFinished(e -> {
            if (slide == next) {
                slide = null;
            }
            onLayer.setOpacity(toOpacity);
            setTrackOn(on);
        });
        // 1.7.2：脉冲对齐起播（照 HMCL；SLIDE_DURATION=200ms 不改）；stopSlide / 新点击后守卫放弃旧动画。
        GblMotion.playAligned(getScene(), next, () -> slide == next);
    }

    /** 同步轨道 .on 样式类（配色由 theme.css 的 .toggle-track.on 给）。 */
    private void setTrackOn(boolean on) {
        if (trackOnApplied == on) {
            return;
        }
        if (on) {
            track.getStyleClass().add("on");
        } else {
            track.getStyleClass().remove("on");
        }
        trackOnApplied = on;
    }

    /** 停掉当前滑动；stop() 不触发 onFinished，故这里自己清引用。 */
    private void stopSlide() {
        if (slide != null) {
            slide.stop();
            slide = null;
        }
    }
}
