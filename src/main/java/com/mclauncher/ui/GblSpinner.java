package com.mclauncher.ui;

import javafx.animation.AnimationTimer;
import javafx.scene.CacheHint;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.shape.Ellipse;
import javafx.scene.shape.Polygon;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.StrokeType;
import javafx.scene.transform.Rotate;

/**
 * GBL 1.4.7 自绘加载动效：方块 + 晶体 + 两道环形轨道，一个 {@link AnimationTimer} 驱动 60 帧慢转。
 *
 * <p>全部图形都是 JavaFX 原生 {@link Rectangle} / {@link Polygon} / {@link Ellipse}，不加载 GIF / 视频 /
 * 外部图片。只动 {@code rotate}（transform），绝不改 width / height / layout 等几何属性；节点全部
 * {@code setCache(true)} + {@link CacheHint#SCALE}，满配 55~60fps。
 *
 * <p>降级：{@link #setAllowed(boolean)} 收到 false（唯一真源是 {@link GblMotion#allowed(javafx.scene.Scene)}）
 * 时停掉 timer，图形停在静态姿态，不消失。全应用每个加载层一个 timer，关闭时 {@link #dispose()} 必停。
 *
 * <p>性能预算：1 个 AnimationTimer / 每帧 1 次 {@code rotate.setAngle} / 0 IO / 0 分配 / 0 新线程。
 */
public final class GblSpinner {

    /** 慢转速度：60fps 下约 18°/秒，20 秒转一圈，看得见在动又不晃眼。 */
    private static final double DEG_PER_SEC = 18.0;

    private final Group root = new Group();
    private final Rectangle cube;
    private final Polygon crystal;
    private final Ellipse orbit1;
    private final Ellipse orbit2;
    private final Rotate spin = new Rotate(0.0, 0.0, 0.0, 0.0, Rotate.Z_AXIS);
    private final AnimationTimer timer;

    private boolean allowed = true;
    private boolean disposed = false;
    private long lastNano = -1L;

    /** 构造一个自绘动效。allowed 来自 {@link GblMotion#allowed(javafx.scene.Scene)}，组件不自己读设置。 */
    public GblSpinner(boolean allowed) {
        this.allowed = allowed;

        cube = new Rectangle(-13.0, -13.0, 26.0, 26.0);
        cube.setArcWidth(6.0);
        cube.setArcHeight(6.0);
        cube.getStyleClass().add("gbl-spin-cube");

        crystal = new Polygon(
                0.0, -19.0, 10.0, -5.0, 0.0, 9.0, -10.0, -5.0);
        crystal.getStyleClass().add("gbl-spin-crystal");

        orbit1 = new Ellipse(0.0, 0.0, 32.0, 12.0);
        orbit1.setFill(null);
        orbit1.setStrokeType(StrokeType.CENTERED);
        orbit1.getStyleClass().add("gbl-spin-orbit");

        orbit2 = new Ellipse(0.0, 0.0, 32.0, 12.0);
        orbit2.setFill(null);
        orbit2.setStrokeType(StrokeType.CENTERED);
        orbit2.setRotate(60.0);
        orbit2.getStyleClass().add("gbl-spin-orbit");

        for (Node n : new Node[]{cube, crystal, orbit1, orbit2}) {
            n.setCache(true);
            n.setCacheHint(CacheHint.SCALE);
        }
        root.getTransforms().add(spin);
        root.getChildren().addAll(orbit1, orbit2, cube, crystal);
        root.setCache(true);
        root.setCacheHint(CacheHint.SCALE);

        this.timer = new AnimationTimer() {
            @Override
            public void handle(long now) {
                if (disposed || !allowed) {
                    return;
                }
                if (lastNano > 0L) {
                    double dt = (now - lastNano) / 1_000_000_000.0;
                    // 窗口切后台再回来时 dt 可能很大，限幅避免瞬间甩转一大圈。
                    if (dt > 0.0 && dt < 0.25) {
                        double next = (spin.getAngle() + DEG_PER_SEC * dt) % 360.0;
                        spin.setAngle(next);
                    }
                }
                lastNano = now;
            }
        };
        if (allowed) {
            timer.start();
        }
    }

    /** 返回动效节点，由加载层放进卡片中央。 */
    public Node node() {
        return root;
    }

    /**
     * 接上唯一降级真源：false 时停转退静态图形，true 时恢复慢转。
     * 组件不读 SettingsStore，也不自己探测系统偏好。
     */
    public void setAllowed(boolean allowed) {
        if (disposed || this.allowed == allowed) {
            return;
        }
        this.allowed = allowed;
        lastNano = -1L;
        if (allowed) {
            timer.start();
        } else {
            timer.stop();
            spin.setAngle(0.0);   // 静态姿态，图形仍在，不是消失
        }
    }

    /** 关闭时停 timer、断引用；加载层隐藏后调用，杜绝后台空转。 */
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        timer.stop();
        root.getChildren().clear();
    }

    /** QA 钩子（1.4.7）：timer 是否在跑，供降级反向证伪。 */
    public boolean isRunningForTests147() {
        return !disposed && allowed;
    }
}
