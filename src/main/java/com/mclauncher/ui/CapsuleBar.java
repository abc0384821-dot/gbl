package com.mclauncher.ui;

import java.util.ArrayList;
import java.util.List;

import javafx.animation.AnimationTimer;
import javafx.animation.Interpolator;
import javafx.geometry.Bounds;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;

/**
 * 1.8.1：分段胶囊条 —— 圆角底座 + 实心主题色选中胶囊 + 逐帧「拉伸覆盖 → 收缩落位」blob。
 *
 * <p>视觉分层：本类自己画底座（.cap-bar），第 0 个子节点是胶囊（.cap-blob，unmanaged），
 * 按钮项（.seg-btn / .tab-btn / .dlc-seg-btn）透明地压在胶囊上面 —— 类名全部沿用调用方原值，
 * QA 探针与发布门禁都靠这些字面定位。
 *
 * <p>状态来源唯一：仍然以「某个项是否带 selected 样式类」为真源（showSettingsGroup /
 * showDownloadTab / dlcSetHistoryView / refreshMemoryUi 四处现有代码一字不改地继续 toggle），
 * 本类只负责在它们之后调 {@link #syncSelection(boolean)} 把胶囊动画到新位置。
 *
 * <p>时钟用 {@link AnimationTimer}（与侧栏 nav blob 同构），不走 GblMotion.playAligned ——
 * 发布门禁断言 ShellView 里该字面量恰为 9 处。
 */
public final class CapsuleBar extends HBox {

    /** 拉伸段：旧端不动，前缘横向拉长把「旧→新」整段盖住。 */
    private static final double STRETCH_MS = 150.0;
    /** 收拢段：尾边追到新项，胶囊收缩成刚好包住它的圆角块。 */
    private static final double SETTLE_MS = 160.0;
    /** 两段合计时长（ms）。 */
    private static final double TOTAL_MS = STRETCH_MS + SETTLE_MS;
    /** 起步快、末端软着陆（照 nav blob 曲线；尾段自然过冲 1~2px）。 */
    private static final Interpolator STRETCH_EASE = Interpolator.SPLINE(0.16, 0.84, 0.30, 1.0);
    /** 收拢段缓动。 */
    private static final Interpolator SETTLE_EASE = Interpolator.SPLINE(0.22, 0.90, 0.32, 1.0);
    /** 覆盖判定容差（项中心点落在胶囊 x..x+w 内即视为被罩住）。 */
    private static final double COVER_EPS = 0.5;
    /** 动画期瞬时类：被胶囊罩住的项文字/图标翻白。 */
    private static final String SWEPT = "cap-swept";
    /** 动画期瞬时类：新选中项「胶囊还没到」前先压回未选中字色。 */
    private static final String ARMING = "cap-arming";

    /** QA：累计触发的胶囊动画次数（自测每例开头可 reset）。 */
    private static volatile int animCount = 0;

    /** QA：单次动画总时长（ms）。 */
    public static double durationMillisForTests181() {
        return TOTAL_MS;
    }

    /** QA：累计动画次数。 */
    public static int animCountForTests181() {
        return animCount;
    }

    /** QA：清零计数。 */
    public static void resetAnimCountForTests181() {
        animCount = 0;
    }

    private final Blob blob = new Blob();
    private final List<Region> items = new ArrayList<>();
    private AnimationTimer timer;
    private long startNanos = -1L;
    private Region target;

    /** 三段几何（stretch 起点 / 覆盖终点 / 落位终点）。 */
    private double sx, sw, mx, mw, ex, ew;
    /** 纵向（同排项等高；resize 时按新布局重算）。 */
    private double sy, sh;
    /** 当前实际矩形（QA 钩子 + 连点 retarget 起点）。 */
    private double bx, bw;

    public CapsuleBar(double spacing, String... styleClasses) {
        super(spacing);
        getStyleClass().add("cap-bar");
        if (styleClasses != null && styleClasses.length > 0) {
            getStyleClass().addAll(styleClasses);
        }
        setAlignment(Pos.CENTER_LEFT);
        // 1.8.1：条宽只跟内容走。HBox 进 VBox 默认 fillWidth=true 会被拉成整行宽，
        // 底座（.cap-bar 圆角底板）就拖出一条长尾巴 —— 钉死 pref 宽度后只包住自己的项。
        setMinWidth(Region.USE_PREF_SIZE);
        setMaxWidth(Region.USE_PREF_SIZE);
        blob.setManaged(false);
        blob.setMouseTransparent(true);
        blob.setVisible(false);
        getChildren().add(0, blob);   // index 0：胶囊永远垫在最底
    }

    /** 登记一枚可选中项（同时挂进子节点；按钮自身原有 styleClass 一律不动）。 */
    public CapsuleBar item(Region btn) {
        if (btn != null) {
            items.add(btn);
            getChildren().add(btn);
        }
        return this;
    }

    /**
     * 把胶囊同步到当前带 {@code selected} 的项。
     *
     * @param animate true = 走拉伸/收拢动画；false = 直接落位（首帧 / 降级）
     */
    public void syncSelection(boolean animate) {
        Region sel = selectedItem();
        if (sel == null) {
            stopTimer();
            clearTransient();
            blob.setVisible(false);
            target = null;
            return;
        }
        target = sel;
        if (!ready(sel)) {
            return;   // 还没上屏 / 还没布局：只记目标，交给 layoutChildren 落位
        }
        Scene scene = getScene();
        boolean anim = animate && scene != null && GblMotion.allowed(scene);
        if (!anim || !blob.isVisible()) {
            // 降级（减少动效 / 未挂场景）或首次出现：直接落位，不动画
            stopTimer();
            clearTransient();
            snapTo(sel);
            return;
        }
        Bounds b = sel.getBoundsInParent();
        double nx = b.getMinX();
        double ny = b.getMinY();
        double nw = b.getWidth();
        double nh = b.getHeight();
        if (timer == null && near(nx, nw) && Math.abs(sy - ny) <= COVER_EPS
                && Math.abs(sh - nh) <= COVER_EPS) {
            // 已在该项且没在动画：幂等（refreshMemoryUi 等重复调用不会抖）
            bx = nx;
            bw = nw;
            sy = ny;
            sh = nh;
            blob.setFrame(bx, sy, bw, sh);
            return;
        }
        // 起点 = 当前实际矩形；连点时从当前位置接着长，不跳回旧项
        sx = bx;
        sw = bw;
        sy = Math.min(sy, ny);
        sh = Math.max(sh, nh);
        ex = nx;
        ew = nw;
        computeMid();
        animCount++;
        startNanos = -1L;   // 首帧 handle 才取 t0
        if (timer == null) {
            timer = new AnimationTimer() {
                @Override
                public void handle(long now) {
                    frame(now);
                }
            };
            timer.start();
        }
        paintCovered(bx, bw);   // 点击当帧先翻色，避免新项白字先浮在底座上
    }

    /** QA：是否正在播胶囊动画。 */
    public boolean blobAnimatingForTests181() {
        return timer != null;
    }

    /** QA：当前胶囊矩形 "x,y,w,h"（本类本地坐标，四舍五入）；未显示时为空串。 */
    public String blobRectForTests181() {
        return blob.isVisible()
                ? Math.round(bx) + "," + Math.round(sy) + "," + Math.round(bw) + "," + Math.round(sh)
                : "";
    }

    @Override
    protected void layoutChildren() {
        super.layoutChildren();
        if (timer == null) {
            snapToSelected();   // 首帧 / resize 后自动归位
        } else {
            retarget();         // 动画中布局变了：只更新终点，不打断时钟
        }
    }

    private Region selectedItem() {
        for (Region it : items) {
            if (it != null && it.getStyleClass().contains("selected")) {
                return it;
            }
        }
        return null;
    }

    /** 已上屏且拿到了实际尺寸。 */
    private boolean ready(Region r) {
        return getScene() != null && r.getWidth() > 0.0 && r.getHeight() > 0.0;
    }

    private boolean near(double nx, double nw) {
        return Math.abs(bx - nx) <= COVER_EPS && Math.abs(bw - nw) <= COVER_EPS;
    }

    /** 覆盖段终点：从起点朝目标项拉长，整段盖住旧→新。 */
    private void computeMid() {
        if (ex >= sx) {
            mx = sx;
            mw = (ex + ew) - sx;
        } else {
            mx = ex;
            mw = (sx + sw) - ex;
        }
    }

    private void frame(long now) {
        if (startNanos < 0L) {
            startNanos = now;   // 首帧才取 t0，避免起播前几帧被吃掉
        }
        double e = (now - startNanos) / 1_000_000.0;
        if (e < 0.0) {
            e = 0.0;
        }
        if (e >= TOTAL_MS) {
            finish();
            return;
        }
        double x;
        double w;
        if (e <= STRETCH_MS) {
            double s = STRETCH_EASE.interpolate(0.0, 1.0, e / STRETCH_MS);
            x = sx + (mx - sx) * s;
            w = sw + (mw - sw) * s;
        } else {
            double g = SETTLE_EASE.interpolate(0.0, 1.0, (e - STRETCH_MS) / SETTLE_MS);
            x = mx + (ex - mx) * g;
            w = mw + (ew - mw) * g;
        }
        applyFrame(x, w);
    }

    private void applyFrame(double x, double w) {
        bx = x;
        bw = Math.max(0.0, w);
        blob.setFrame(bx, sy, bw, sh);
        paintCovered(bx, bw);
    }

    private void finish() {
        stopTimer();
        clearTransient();
        if (target != null && ready(target)) {
            snapTo(target);
        }
    }

    private void stopTimer() {
        if (timer != null) {
            timer.stop();
            timer = null;
        }
        startNanos = -1L;
    }

    /** 动画中布局变了（窗口 resize / 换主题）：只重算终点与中点，不打断时钟。 */
    private void retarget() {
        Region sel = target != null ? target : selectedItem();
        if (sel == null || !ready(sel)) {
            return;
        }
        Bounds b = sel.getBoundsInParent();
        ex = b.getMinX();
        ew = b.getWidth();
        sy = b.getMinY();
        sh = b.getHeight();
        computeMid();
    }

    private void snapToSelected() {
        Region sel = selectedItem();
        if (sel == null || !ready(sel)) {
            blob.setVisible(false);
            return;
        }
        target = sel;
        snapTo(sel);
    }

    private void snapTo(Region sel) {
        Bounds b = sel.getBoundsInParent();
        sy = b.getMinY();
        sh = b.getHeight();
        bx = b.getMinX();
        bw = b.getWidth();
        blob.setFrame(bx, sy, bw, sh);
        blob.setVisible(sh > 0.0);
    }

    /** 按当前胶囊横向区间给每一项打/摘瞬时类（最多 7 项，成本可忽略）。 */
    private void paintCovered(double x, double w) {
        double l = x - COVER_EPS;
        double r = x + w + COVER_EPS;
        for (Region it : items) {
            if (it == null) {
                continue;
            }
            Bounds b = it.getBoundsInParent();
            double cx = b.getMinX() + b.getWidth() / 2.0;
            boolean covered = cx >= l && cx <= r;
            setClass(it, SWEPT, covered);
            setClass(it, ARMING, it == target && !covered);
        }
    }

    private void clearTransient() {
        for (Region it : items) {
            if (it != null) {
                setClass(it, SWEPT, false);
                setClass(it, ARMING, false);
            }
        }
    }

    private static void setClass(Region n, String cls, boolean on) {
        List<String> sc = n.getStyleClass();
        boolean has = sc.contains(cls);
        if (on && !has) {
            sc.add(cls);
        } else if (!on && has) {
            sc.remove(cls);
        }
    }

    /** 1.8.1：胶囊节点。矩形由父类每帧 resizeRelocate；圆角/颜色全交给 CSS（.cap-blob）。 */
    private static final class Blob extends Region {
        Blob() {
            getStyleClass().add("cap-blob");
            setManaged(false);
            setMouseTransparent(true);
        }

        void setFrame(double x, double y, double w, double h) {
            resizeRelocate(x, y, Math.max(0, w), Math.max(0, h));
        }
    }
}
