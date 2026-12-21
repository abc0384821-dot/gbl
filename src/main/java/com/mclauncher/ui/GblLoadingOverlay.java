package com.mclauncher.ui;

import javafx.animation.Animation;
import javafx.animation.Interpolator;
import javafx.animation.PauseTransition;
import javafx.animation.TranslateTransition;
import javafx.application.Platform;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

/**
 * GBL 1.4.7 统一加载层。
 *
 * <p><b>长期约定（勿违反）：新增长时间等待场景必须接入本组件，不得各写各的转圈。</b>
 * 唯一入口是 {@link ShellView#showLoading(GblLoadingSpec)} / {@link ShellView#updateLoading(String, int, int, double)}
 * / {@link ShellView#hideLoading()}，底层就是本类。六类场景（启动器启动 / 切页 / 游戏启动 / 下载 /
 * 皮肤 / 翻译）全部走它，后续新场景照接即可，不必重写动画。
 *
 * <p>遮罩铁律：本层只挂 {@code centerHost}（操作区），左导航 + 顶栏保持可点，绝不遮死整窗。
 * 可撤场景才有「取消」按钮，且按钮与 Esc 走同一个 {@code onCancel}；不可撤场景不显示取消，
 * 但阶段文字完整。文案一律全中文短句，禁省略号。
 *
 * <p>降级唯一真源是 {@link GblMotion#allowed(Scene)}：组件自己绝不读 SettingsStore / 系统偏好。
 * allowed=false 时停止自转与循环条、退纯色底，但文字 / 进度 / 头像 / 取消全部保留（降级 ≠ 消失）。
 *
 * <p>最短显示 300ms 用 {@link PauseTransition} 跑在 FX 脉冲上，绝不用 {@code Thread.sleep} 冻住 FX 线程。
 * 所有入口内部自带 {@link Platform#runLater(Runnable)} 兜底，后台线程可直接调 updateLoading。
 *
 * <p>性能预算：加载层 1 个自绘动效 timer、1 个可选循环条 transition、1 个可选 PauseTransition；
 * 0 新线程 / 0 IO / 0 图片解码。
 */
public final class GblLoadingOverlay {

    /** 一次加载的描述：标题 / 阶段 / 人话提示 / 是否不确定态 / 是否可撤 / 取消回调。 */
    public record GblLoadingSpec(String title, String stage, String note,
                                 boolean indeterminate, boolean cancellable, Runnable onCancel) {
    }

    /** 最短显示窗口（毫秒）：启动极快时也让人看清「在动、动到哪」。 */
    private static final long MIN_SHOW_MS = 300L;

    private final Region host;
    private final StackPane layer = new StackPane();
    private final Region backdrop = new Region();
    private final VBox card = new VBox(10);
    private final StackPane spinnerBox = new StackPane();
    private final GblSpinner spinner;
    private final Label titleLabel = new Label();
    private final Label stageLabel = new Label();
    private final Label noteLabel = new Label();
    private final StackPane track = new StackPane();
    private final Region fill = new Region();
    private final StackPane loopTrack = new StackPane();
    private final Region loopBar = new Region();
    private final Button cancelBtn = new Button("取消");
    private final DoubleProperty ratio = new SimpleDoubleProperty(0.0);

    private long shownAtNano = -1L;
    private boolean showing = false;
    private boolean indeterminate = true;
    private Runnable pendingCancel = null;
    private PauseTransition minShow = null;
    private TranslateTransition loopAnim = null;
    private Scene escScene = null;

    private final EventHandler<KeyEvent> escFilter = event -> {
        if (showing && event.getCode() == KeyCode.ESCAPE && pendingCancel != null) {
            event.consume();
            pendingCancel.run();
        }
    };

    /** 构造：把加载层加进 host（ShellView 传 centerHost），默认隐藏、不参与布局。 */
    public GblLoadingOverlay(Region host) {
        this.host = host;
        boolean allowed = GblMotion.allowed(host == null ? null : host.getScene());
        this.spinner = new GblSpinner(allowed);

        backdrop.getStyleClass().add("gbl-loading-backdrop");

        spinnerBox.getStyleClass().add("gbl-loading-spinner");
        spinnerBox.getChildren().add(spinner.node());

        titleLabel.getStyleClass().add("gbl-loading-title");
        stageLabel.getStyleClass().add("gbl-loading-stage");
        noteLabel.getStyleClass().add("gbl-loading-note");
        for (Label label : new Label[]{titleLabel, stageLabel, noteLabel}) {
            label.setWrapText(true);
            label.setMaxWidth(380.0);
        }

        track.getStyleClass().addAll("gbl-loading-progress", "queue-progress");
        track.setAlignment(Pos.CENTER_LEFT);
        track.setPrefHeight(6.0);
        track.setMinHeight(6.0);
        track.setMaxWidth(Double.MAX_VALUE);
        track.setPrefWidth(300.0);
        fill.getStyleClass().addAll("queue-progress-fill", "gbl-loading-fill");
        fill.setMinWidth(0.0);
        fill.prefHeightProperty().bind(track.heightProperty());
        fill.prefWidthProperty().bind(track.widthProperty().multiply(ratio));
        track.getChildren().add(fill);
        StackPane.setAlignment(fill, Pos.CENTER_LEFT);

        loopTrack.getStyleClass().addAll("gbl-loading-loop", "queue-progress");
        loopTrack.setAlignment(Pos.CENTER_LEFT);
        loopTrack.setPrefHeight(6.0);
        loopTrack.setMinHeight(6.0);
        loopTrack.setMaxWidth(Double.MAX_VALUE);
        loopTrack.setPrefWidth(300.0);
        loopBar.getStyleClass().addAll("queue-progress-fill", "gbl-loading-loop-bar");
        loopBar.setMinWidth(0.0);
        loopBar.prefHeightProperty().bind(loopTrack.heightProperty());
        loopTrack.getChildren().add(loopBar);
        StackPane.setAlignment(loopBar, Pos.CENTER_LEFT);

        cancelBtn.getStyleClass().addAll("btn-ghost", "gbl-loading-cancel");
        cancelBtn.setMinWidth(88.0);
        cancelBtn.setMinHeight(30.0);
        cancelBtn.setOnAction(e -> {
            Runnable cb = pendingCancel;
            if (cb != null) {
                cb.run();
            }
        });

        card.getStyleClass().add("gbl-loading-card");
        card.setAlignment(Pos.TOP_CENTER);
        card.setPadding(new Insets(22, 24, 20, 24));
        card.setPrefWidth(420.0);
        card.setMaxWidth(460.0);
        card.setMinWidth(340.0);
        card.getChildren().addAll(spinnerBox, titleLabel, stageLabel, noteLabel,
                track, loopTrack, cancelBtn);

        layer.getStyleClass().add("gbl-loading-layer");
        layer.setVisible(false);
        layer.setManaged(false);
        layer.getChildren().addAll(backdrop, card);
        StackPane.setAlignment(card, Pos.CENTER);
        layer.addEventHandler(KeyEvent.KEY_PRESSED, escFilter);
        if (host != null) {
            // 入参保持 Region（架构签名），ShellView 传的是 StackPane/Pane，其 getChildren() 是 public。
            if (host instanceof Pane pane) {
                pane.getChildren().add(layer);   // 最后加 = z 序最高，只盖操作区
                // 1.4.7：layer 必须 setManaged(false)（managed 定宽卡会撑宽 centerHost、破坏
                // 900/700 断点），所以 StackPane 不会替它布局；显式跟 host 尺寸同步铺满操作区。
                host.widthProperty().addListener((obs, o, n) -> syncLayerBounds());
                host.heightProperty().addListener((obs, o, n) -> syncLayerBounds());
            }
        }
        applyThemeClass(allowed);
    }

    /**
     * 把 unmanaged 的加载层显式铺满 host（centerHost）。
     *
     * <p>为什么不改回 managed：1.3.1 老坑——managed 的定宽大卡参与 StackPane 尺寸计算，
     * 会把 centerHost 撑宽、900/700 断点永不触发。所以保持 setManaged(false)，
     * 但必须自己 resizeRelocate 到 host 的 (0,0,w,h)，否则 layer 停在 (0,0) 只占内容 pref 大小，
     * backdrop 盖不住操作区、卡片压到左导航。回调用 FX 线程监听 + showLoading 的 onFx 保证线程安全。
     */
    private void syncLayerBounds() {
        if (host == null) {
            return;
        }
        double w = host.getWidth(), h = host.getHeight();
        if (w > 0 && h > 0) {
            layer.resizeRelocate(0, 0, w, h);
        }
    }

    /** 显示加载层：文案填全、按 indeterminate 切进度/循环条、按 cancellable 显隐取消、起动效、记时间。 */
    public void showLoading(GblLoadingSpec spec) {
        onFx(() -> {
            if (spec == null) {
                return;
            }
            if (minShow != null) {
                minShow.stop();
                minShow = null;
            }
            titleLabel.setText(clean(safe(spec.title())));
            stageLabel.setText(clean(safe(spec.stage())));
            String note = clean(safe(spec.note()));
            noteLabel.setText(note);
            noteLabel.setVisible(!note.isBlank());
            noteLabel.setManaged(noteLabel.isVisible());

            indeterminate = spec.indeterminate();
            track.setVisible(!indeterminate);
            track.setManaged(!indeterminate);
            loopTrack.setVisible(indeterminate);
            loopTrack.setManaged(indeterminate);
            ratio.set(0.0);

            pendingCancel = spec.cancellable() ? spec.onCancel() : null;
            cancelBtn.setVisible(spec.cancellable());
            cancelBtn.setManaged(spec.cancellable());

            boolean allowed = GblMotion.allowed(layer.getScene() != null
                    ? layer.getScene() : (host == null ? null : host.getScene()));
            applyThemeClass(allowed);
            spinner.setAllowed(allowed);
            startLoop(allowed);

            showing = true;
            shownAtNano = System.nanoTime();
            syncLayerBounds();        // 首次 show / 窗口缩放后都按当前 host 尺寸铺满操作区
            layer.setVisible(true);
            attachEscFilter();
        });
    }

    /**
     * 刷新进度。有总量（total&gt;0 且 ratio&gt;=0）走细进度条；无总量走循环条。
     * 后台线程可能调到，这里统一 runLater 回 FX 线程。
     */
    public void updateLoading(String stage, int done, int total, double ratio) {
        onFx(() -> {
            if (!showing) {
                return;
            }
            if (stage != null && !stage.isBlank()) {
                stageLabel.setText(clean(stage));
            }
            boolean definite = total > 0 && ratio >= 0.0;
            if (definite) {
                if (indeterminate) {
                    indeterminate = false;
                    track.setVisible(true);
                    track.setManaged(true);
                    loopTrack.setVisible(false);
                    loopTrack.setManaged(false);
                    stopLoop();
                }
                this.ratio.set(Math.max(0.0, Math.min(1.0, ratio)));
                if (done >= 0 && total > 0) {
                    stageLabel.setText(clean(stage == null ? "" : stage)
                            + "（" + done + "/" + total + "）");
                }
            } else {
                if (!indeterminate) {
                    indeterminate = true;
                    track.setVisible(false);
                    track.setManaged(false);
                    loopTrack.setVisible(true);
                    loopTrack.setManaged(true);
                }
                startLoop(GblMotion.allowed(layer.getScene()));
            }
        });
    }

    /** 隐藏加载层：不足 300ms 时用 PauseTransition 补足，绝不阻塞 FX 线程。 */
    public void hideLoading() {
        onFx(() -> {
            if (!showing) {
                return;
            }
            applyMinShow(this::reallyHide);
        });
    }

    /** 最短显示窗口：用 JavaFX 动画补足，不用 Thread.sleep。 */
    private void applyMinShow(Runnable realHide) {
        long elapsed = shownAtNano > 0L
                ? (System.nanoTime() - shownAtNano) / 1_000_000L : MIN_SHOW_MS;
        if (elapsed >= MIN_SHOW_MS) {
            realHide.run();
            return;
        }
        minShow = new PauseTransition(Duration.millis(MIN_SHOW_MS - elapsed));
        minShow.setOnFinished(e -> {
            minShow = null;
            realHide.run();
        });
        minShow.play();
    }

    /** 真正隐藏：停动效与循环条、摘 Esc、清取消回调。 */
    private void reallyHide() {
        showing = false;
        shownAtNano = -1L;
        layer.setVisible(false);
        spinner.setAllowed(false);
        stopLoop();
        detachEscFilter();
        pendingCancel = null;
        cancelBtn.setVisible(false);
        cancelBtn.setManaged(false);
    }

    /** 循环条往复；低配只把亮条停在中间，不启动任何动画。 */
    private void startLoop(boolean allowed) {
        stopLoop();
        double w = Math.max(loopTrack.getWidth(), 240.0);
        loopBar.setPrefWidth(w * 0.28);
        if (!allowed) {
            loopBar.setTranslateX(0.0);
            return;
        }
        TranslateTransition loop = new TranslateTransition(Duration.millis(1100), loopBar);
        loop.setFromX(-w * 0.72);
        loop.setToX(w * 0.72);
        loop.setCycleCount(Animation.INDEFINITE);
        loop.setAutoReverse(true);
        loop.setInterpolator(Interpolator.EASE_BOTH);
        loopAnim = loop;
        // 1.7.2：脉冲对齐起播（照 HMCL）；stopLoop 后守卫返回 false，不会把已停的循环条复活。
        GblMotion.playAligned(layer.getScene(), loop, () -> loopAnim == loop);
    }

    private void stopLoop() {
        if (loopAnim != null) {
            loopAnim.stop();
            loopAnim = null;
        }
    }

    /** 低配给 layer 加 reduced 类，CSS 把半透明底切纯色；深浅主题仍由 .dark 后代选择器接管。 */
    private void applyThemeClass(boolean allowed) {
        if (allowed) {
            layer.getStyleClass().remove("reduced");
        } else if (!layer.getStyleClass().contains("reduced")) {
            layer.getStyleClass().add("reduced");
        }
    }

    private void attachEscFilter() {
        Scene scene = layer.getScene() != null ? layer.getScene()
                : (host == null ? null : host.getScene());
        if (scene != null && escScene != scene) {
            detachEscFilter();
            scene.addEventFilter(KeyEvent.KEY_PRESSED, escFilter);
            escScene = scene;
        }
    }

    private void detachEscFilter() {
        if (escScene != null) {
            escScene.removeEventFilter(KeyEvent.KEY_PRESSED, escFilter);
            escScene = null;
        }
    }

    /** 统一回 FX 线程：后台服务回调可能直接调进来。 */
    private static void onFx(Runnable r) {
        if (Platform.isFxApplicationThread()) {
            r.run();
        } else {
            Platform.runLater(r);
        }
    }

    private static String safe(String text) {
        return text == null ? "" : text;
    }

    /** UI 铁律：阶段文案完整显示，服务层传来的省略号一律去掉，不给用户看 ... */
    private static String clean(String text) {
        return safe(text).replace("…", "").replace("...", "").trim();
    }

    /** QA 钩子（1.4.7）：加载层是否可见，供六场景接入断言。 */
    public boolean isShowingForTests147() {
        return showing && layer.isVisible();
    }

    /** QA 钩子（1.4.7）：当前阶段文字，供阶段文案完整性断言。 */
    public String getStageTextForTests147() {
        return stageLabel.getText();
    }

    /** QA 钩子（1.4.7）：标题文字。 */
    public String getTitleTextForTests147() {
        return titleLabel.getText();
    }
}
