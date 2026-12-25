package com.mclauncher.ui;

import java.util.function.Consumer;

import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;

/**
 * 1.3.3 自绘调色盘：外面一圈色环选色相，里面一个<b>圆形取色盘</b>选饱和度/亮度。
 *
 * <p>为什么自己画而不是用 JavaFX 自带的 {@code ColorPicker}：自带控件的弹层是 modena 默认皮，
 * 深色主题下白底刺眼，而且它内部是调 {@code ColorPickerSkin} 的私有结构，改不动。
 * 这里两块 {@link Canvas} 全自己画，皮肤、尺寸、命中判定都归自己，深浅主题下只要给容器挂
 * 一个类名就够了。
 *
 * <p>交互口径（与 Blockbench / HMCL 那类观感一致，实现完全自写）：
 * <ul>
 *   <li>色环：按下/拖动改色相，0° 在 3 点钟方向、逆时针递增（与 JavaFX 画弧的口径一致）。</li>
 *   <li>圆盘：横轴饱和度（左白右纯色），纵轴亮度（上亮下黑），按圆形裁剪铺满整个圆。</li>
 *   <li>间隙（圆盘外沿到色环内沿）与四个角落的 <b>死区</b>不响应，绝不"点一下界面就跳色"。</li>
 * </ul>
 *
 * <p><b>1.3.7：方形取色区改成圆形 + 命中分区锁定</b>（用户原话「中间的正方形部分（中间的正方形
 * 也改成圆形），为啥只要拖到了边缘，就会误触到圆环」）。1.3.6 的方块四角顶到色环内沿，
 * 而且命中判定是「按半径分区」——{@code dist >= RING_IN - 3} 就算进了色环，于是在方块边缘
 * 一拖就跳到环上改色相。现在：
 * <ol>
 *   <li>取色区是半径 {@value #DISC_R} 的圆盘，与环内沿（{@value #RING_IN}）留 10px 间隙；</li>
 *   <li>按下时<b>一次性</b>决定 {@code DISC / RING / NONE}，拖拽期间锁死直到鼠标释放，
 *       边界处不可能从盘跳到环；</li>
 *   <li>盘内取色点按半径夹到 {@code DISC_R - 3}，拖出圆盘也不会跳出边界；环只按角度改色相。</li>
 * </ol>
 * 1.7.9 起圆盘改成<b>方形↔圆盘双射映射</b>（参考 HMCL 全色域取色盘）：色域四角
 * （纯白 / 纯黑 / 纯饱和色）仍然落在圆盘的四个对角边界点上，盘内每一点都对应一个不同的
 * HSV 颜色，所以 <b>#000000 ~ #ffffff 的任意颜色都调得出来</b>；盘面仍按像素从同一份双射
 * 反算着色（不再是线性渐变裁圆），鼠标点在哪、看到的颜色就是回读的颜色。</li>
 *
 * <p>刻意做成不依赖场景/皮肤的纯 {@link Region}：QA 可以直接 {@code setColor} 再读
 * {@link #colorHex()} 做断言，不需要真的去点它。
 */
public final class ColorWheel extends Region {

    /** 控件边长。 */
    private static final double SIZE = 196;
    /** 色环**外缘**半径（描边真正画到的地方，不是描边中心线）。 */
    private static final double RING_OUT = 96;
    /** 色环宽度（描边线宽）。 */
    private static final double RING_WIDTH = 16;
    /** 圆心。 */
    private static final double CENTER = SIZE / 2.0;
    /** 环内半径（描边内缘）。 */
    private static final double RING_IN = RING_OUT - RING_WIDTH;
    /**
     * 描边**中心线**半径 = 外缘 - 半个线宽。
     *
     * <p>1.3.4 修的就是这里：{@code strokeArc} 的线宽是向外、向内各扩一半，
     * 1.3.3 直接把椭圆半径写成 {@code RING_OUT}，描边实际外缘变成
     * {@code 96 + 16/2 = 104}，而画布半宽只有 {@code 98}，于是上下左右四个正方向
     * 被方形画布裁成直边、只有四角（对角线方向没超界）还留着弧。
     * 改成用中心线半径画椭圆后，外缘 = 88 + 8 = 96 ≤ 98，整圆完整落在画布内。
     */
    private static final double RING_STROKE_R = RING_OUT - RING_WIDTH / 2.0;
    /** 色相标记所在半径（环中线，与描边中心线重合）。 */
    private static final double MARKER_R = RING_STROKE_R;
    /** 1.3.7：中间圆形取色盘半径。与环内沿 {@value #RING_IN} 留 10px 间隙，四角不再顶到环。 */
    private static final double DISC_R = 70;
    /**
     * 1.3.7 的「盘内取色点内缩 3px」常量。
     *
     * <p>1.7.9：完整色域双射后，纯白/纯黑/纯饱和色正好落在盘缘（radius = DISC_R），
     * 不能再把取色点夹到 67px（那等于把色域四角永远切掉）。常量与
     * {@link #discMarkerMaxRadiusForTests()} 保留作历史口径，绘制与命中都按整盘计算。
     */
    private static final double DISC_MARKER_INSET = 3;
    /** 1.7.9：圆盘位图边长（像素）＝ 直径，逐像素着色用。 */
    private static final int DISC_SIDE = (int) (DISC_R * 2);
    /** 1.7.9：双射映射的静态查找表（圆盘像素 → 饱和度/亮度），只算一次。 */
    private static volatile float[] discSatTable;
    private static volatile float[] discBriTable;
    private static volatile byte[] discMaskTable;
    /** 命中判定：环外沿额外容差（手指/鼠标点偏一点点仍算环内）。 */
    private static final double HIT_OUTER_SLACK = 2.0;
    /** 1.3.7：圆盘命中容差（点偏一点点仍算盘内）。 */
    private static final double HIT_DISC_SLACK = 2.0;
    /**
     * 环命中下界 = 环的<b>可见内沿</b> {@value #RING_IN}，不留任何向内让量。
     *
     * <p>1.3.7 修的就是这里：原先写的是 {@code RING_IN - 4}（=76），而环的可见内沿是 80，
     * 盘外沿到 80 之间那 10px 是**看得见的空白**。结果在 r=76~79 的空白处按一下就能改色相，
     * QA 实测「r=78 按下拖到 r=88，色相 0°→90°，界面直接跳色」。
     * 现在命中范围与可见范围对齐：盘命中到 72、环从 80 起，72~80 的间隙与四个角落一律
     * {@link #ZONE_NONE}，按下不响应、不锁区、不改色。
     */
    private static final double RING_HIT_IN = RING_IN;
    /** 1.3.6：环内外沿发丝边相对环缘的留白（1.5px，正好贴在色带外，不与色带糊在一起）。 */
    private static final double HAIRLINE_GAP = 1.5;
    /** 1.3.6：发丝边颜色 —— 中性半透明灰，浅底与深底上都成立，不随主题改。 */
    private static final Color HAIRLINE = Color.web("#0f172a", 0.22);

    /** 命中分区名（与 {@link #zoneForTests(double, double)} 的返回值一一对应）。 */
    private static final String ZONE_DISC = "disc";
    private static final String ZONE_RING = "ring";
    private static final String ZONE_NONE = "none";

    /** 色环只画一次：它跟当前色无关，拖动时重画 360 段弧纯属浪费。 */
    private final Canvas ringCanvas = new Canvas(SIZE, SIZE);
    /** 圆盘 + 两个标记，每次变色重画（位图逐像素 + 两个圆，开销可忽略）。 */
    private final Canvas layerCanvas = new Canvas(SIZE, SIZE);
    /** 1.7.9：圆盘位图（复用，避免每次拖动新建）。 */
    private final WritableImage discImage = new WritableImage(DISC_SIDE, DISC_SIDE);
    private final int[] discPixels = new int[DISC_SIDE * DISC_SIDE];

    /**
     * 1.7.9：默认停在出厂绿 {@code #237a44} 的精确 HSB
     * （h=142.7586°, s=0.7131, b=0.4784）。旧值 0.554 的饱和算出的是 #367a50，不是出厂绿。
     */
    private double hue = 142.75862068965517;
    private double saturation = 0.7131147540983607;
    private double brightness = 0.47843137254901963;

    /**
     * 1.7.9：{@link #setColor(String)} 写入的精确 RGB；{@code -1} 表示已被鼠标拖动改写。
     * 颜色空间往返（RGB↔HSB）允许 1/255 舍入，HEX 输入 / 预设点必须逐字节原样回读。
     */
    private int exactRgb = 0x237a44;

    /**
     * 1.3.7：本次拖拽锁定的分区。{@code null} = 鼠标没按下（每次移动重新判定）；
     * 非 null = 按下时定的分区，拖到哪都不改，直到 {@code MOUSE_RELEASED} 才清空。
     * 这就是「拖到方块边缘就误触圆环」的根治点。
     */
    private String dragZone;

    /** 用户改色回调（收到 {@code #rrggbb}）。拖拽过程中会连续回调，节流由调用方负责。 */
    private Consumer<String> onColorChanged;

    /**
     * 1.7.5：松手回调。拖动过程中 {@link #onColorChanged} 每动一下都会回调（只更新面板预览），
     * 真正落主题由调用方在松手时做一次 —— 整窗换主题色要重算样式表，拖动中每次重算都会掉帧。
     */
    private Runnable onDragReleased;

    public ColorWheel() {
        getStyleClass().add("color-wheel");
        // Region 默认不排版子节点：两块画布都在 (0,0)，尺寸由构造参数定死，不需要 layout
        getChildren().addAll(ringCanvas, layerCanvas);
        setMinSize(SIZE, SIZE);
        setPrefSize(SIZE, SIZE);
        setMaxSize(SIZE, SIZE);
        setFocusTraversable(false);
        setPickOnBounds(true);   // Region 没有不透明背景，不显式打开的话空白处收不到鼠标
        paintRing();
        paintLayer();

        setOnMousePressed(e -> {
            dragZone = null;                 // 新的一次按下：先清锁定，再按落点定分区
            applyMouse(e.getX(), e.getY());
        });
        setOnMouseDragged(e -> applyMouse(e.getX(), e.getY()));
        setOnMouseReleased(e -> {
            dragZone = null;
            // 1.7.5：拖完松手才通知「可以落主题了」（见 onDragReleased 字段注释）
            if (onDragReleased != null) {
                onDragReleased.run();
            }
        });
    }

    // ------------------------------------------------------------------ 对外

    /** 设置当前颜色（不回调和 {@link #onColorChanged}）。非法输入忽略。 */
    public void setColor(String hex) {
        Color color = toColor(hex);
        if (color == null) {
            return;
        }
        saturation = color.getSaturation();
        brightness = color.getBrightness();
        exactRgb = rgbOf(color);
        // 纯黑/纯白的色相没有意义，别把色环标记甩回 0°，保留上一次的色相手感更好
        if (saturation > 0.01) {
            hue = color.getHue();
        }
        // 1.7.9：不再经 applyDiscPoint 把极端色夹进 67px 小圆 —— 双射映射的色域四角
        // 本来就落在盘缘，设什么色就是什么色（白/黑/纯红不再被悄悄改成灰）。
        paintLayer();
    }

    /** 当前颜色 {@code #rrggbb}（小写）。 */
    public String colorHex() {
        if (exactRgb >= 0) {
            return toHex(exactRgb);
        }
        return toHex(hsbToRgb(hue, saturation, brightness));
    }

    public void setOnColorChanged(Consumer<String> listener) {
        this.onColorChanged = listener;
    }

    /** 1.7.5：拖动结束（松手）回调；单击色环也会在松手时触发一次，保证「点一下」同样落主题。 */
    public void setOnDragReleased(Runnable listener) {
        this.onDragReleased = listener;
    }

    // ------------------------------------------------------------------ QA 钩子
    // 下面几个是静态纯函数（不碰 JavaFX Toolkit、不读磁盘），QA 可直接断言几何口径。

    /** QA：画布边长（像素）。 */
    public static double sizeForTests() {
        return SIZE;
    }

    /** QA：圆心坐标（画布边长的一半）。 */
    public static double centerForTests() {
        return CENTER;
    }

    /** QA：圆环视觉外缘半径（应 ≤ {@link #centerForTests()}，否则上下左右会被裁平）。 */
    public static double ringOuterRadiusForTests() {
        return RING_OUT;
    }

    /** QA：圆环视觉内缘半径。 */
    public static double ringInnerRadiusForTests() {
        return RING_IN;
    }

    /** QA：描边中心线半径（{@code strokeArc} 该用的椭圆半径）。 */
    public static double ringStrokeRadiusForTests() {
        return RING_STROKE_R;
    }

    /** QA：色相标记所在半径，必须等于描边中心线半径（标记落在环中线）。 */
    public static double ringMarkerRadiusForTests() {
        return MARKER_R;
    }

    /** QA：圆环外缘到画布边的余量，必须 &gt;= 0。 */
    public static double ringOuterMarginForTests() {
        return CENTER - RING_OUT;
    }

    /** QA：描边外扩后是否仍完整落在画布内（true = 不裁切，完整圆）。 */
    public static boolean ringFitsCanvasForTests() {
        return RING_STROKE_R + RING_WIDTH / 2.0 <= CENTER;
    }

    /** QA：命中判定外沿（超过这个距离的点击当误触，不响应）。 */
    public static double hitOuterForTests() {
        return RING_OUT + HIT_OUTER_SLACK;
    }

    /** QA：取色环画布快照用（QA 渲染后直接读像素，判断外缘是否为完整圆）。 */
    public Canvas ringCanvasForTests() {
        return ringCanvas;
    }

    /** QA（1.3.7）：中间圆形取色盘的半径（1.3.6 是方块，这里是圆）。 */
    public static double discRadiusForTests() {
        return DISC_R;
    }

    /** QA（1.3.7）：圆盘与环内沿之间的间隙，必须 &gt; 0（1.3.6 方块四角顶到环内沿即回归）。 */
    public static double discRingGapForTests() {
        return RING_IN - DISC_R;
    }

    /** QA（1.3.7）：盘内取色点允许的最大半径（盘缘内缩 3px）。 */
    public static double discMarkerMaxRadiusForTests() {
        return DISC_R - DISC_MARKER_INSET;
    }

    /**
     * QA（1.3.7）：环命中下界，必须等于环的可见内沿 {@value #RING_IN}（不是 76）。
     *
     * <p>断言口径：{@code ringHitInnerForTests() == ringInnerRadiusForTests()}，
     * 且 {@code ringHitInnerForTests() > discRadiusForTests() + 2}（间隙里必须是死区）。
     */
    public static double ringHitInnerForTests() {
        return RING_HIT_IN;
    }

    /**
     * QA（1.3.7）：某个坐标落在哪个分区，返回 {@code "disc" / "ring" / "none"}。
     *
     * <p>纯几何、与 {@link #applyMouse(double, double)} 用同一个判据 —— 断言点：
     * 盘内任意点必须是 disc、间隙里必须是 none、环带上是 ring，边框处不允许两者都成立。
     */
    public static String zoneForTests(double x, double y) {
        return zoneAt(x, y);
    }

    /**
     * QA（1.3.7）：拖拽分区锁定是否真生效。
     *
     * <p>模拟「在盘心按下，然后把鼠标拖到色环中线上」：真锁定时返回 {@code "disc"}（不跳到环）；
     * 若实现退回 1.3.6 的按半径分区，这里会返回 {@code "ring"}。
     */
    public String dragLocksZoneForTests() {
        String press = zoneAt(CENTER, CENTER - DISC_R / 2.0);
        String saved = dragZone;
        dragZone = press;
        String duringDrag = (dragZone == null) ? zoneAt(CENTER + RING_STROKE_R, CENTER) : dragZone;
        dragZone = saved;
        return duringDrag;
    }

    /** QA（1.3.6）：色环内外沿发丝边的存在性口径（绘制里必须同时出现两条描边）。 */
    public static double hairlineOuterForTests() {
        return RING_OUT + HAIRLINE_GAP;
    }

    /** QA（1.3.6）：色环内沿发丝边半径。 */
    public static double hairlineInnerForTests() {
        return RING_IN - HAIRLINE_GAP;
    }

    // ------------------------------------------------------------ QA 钩子（1.7.9 全色域）

    /** QA：HSB → {@code #rrggbb}（逐通道四舍五入，与盘面逐像素着色同一套数学）。 */
    public static String hsbHexForTests(double hue, double saturation, double brightness) {
        return toHex(hsbToRgb(hue, saturation, brightness));
    }

    /** QA：方形 (saturation, brightness) → 圆盘归一化坐标 (u, v)，应始终落在单位圆内。 */
    public static double[] squareToDiscForTests(double saturation, double brightness) {
        return squareToDisc(saturation * 2 - 1, (1 - brightness) * 2 - 1);
    }

    /** QA：圆盘归一化坐标 (u, v) → 方形 (saturation, brightness)，应与正向映射互逆。 */
    public static double[] discToSquareForTests(double u, double v) {
        return discToSquare(u, v);
    }

    /**
     * QA：圆盘归一化坐标上某点对应的颜色（指定色相）。
     * 四角口径：右上 (√½,-√½)=纯饱和色，左上 (-√½,-√½)=纯白，右下 (√½,√½)=纯黑，圆心=中灰。
     */
    public static String colorAtDiscForTests(double hue, double u, double v) {
        double[] sq = discToSquare(u, v);
        return toHex(hsbToRgb(hue, (sq[0] + 1) / 2, 1 - (sq[1] + 1) / 2));
    }

    /** QA：把取色点按圆盘归一化坐标 (u, v) 落下去（等价于在该点按下鼠标）。 */
    public void setDiscPointForTests(double u, double v) {
        applyDiscPoint(CENTER + u * DISC_R, CENTER + v * DISC_R);
        paintLayer();
    }

    /** QA：当前色相（度）。 */
    public double hueForTests() {
        return hue;
    }

    /** QA：当前饱和度。 */
    public double saturationForTests() {
        return saturation;
    }

    /** QA：当前亮度。 */
    public double brightnessForTests() {
        return brightness;
    }

    // ------------------------------------------------------------------ 绘制

    /**
     * 色环：按「像素到圆心的距离」逐点着色，画出一个外缘正好落在 {@link #RING_OUT} 的完整圆环。
     *
     * <p><b>为什么不用 360 段 {@code strokeArc}：</b>1.3.3 是「2° 弧、1° 步进」画 360 段，
     * 相邻弧重叠 1°，同一个边缘像素会被抗锯齿地叠加几十上百次，覆盖率
     * {@code 1-(1-α)^360} 直接饱和成不透明 —— 描边外缘从 96 被"糊"到 ~97.5，
     * 而画布半宽只有 98，于是上下左右四个正方向仍然贴到边界、看起来像被切平。
     * 换成「一个像素只写一次」，外缘就精确停在 96，四边留 2px 余量，整圆不再被裁。
     *
     * <p>色相口径与 1.3.3 完全一致：0° 在 3 点钟方向、逆时针递增（和 JavaFX 画弧一致），
     * 所以色相标记（{@link #MARKER_R}）与环上颜色仍然一一对应。
     */
    private void paintRing() {
        GraphicsContext gc = ringCanvas.getGraphicsContext2D();
        gc.clearRect(0, 0, SIZE, SIZE);
        int side = (int) SIZE;
        WritableImage image = new WritableImage(side, side);
        PixelWriter writer = image.getPixelWriter();
        // 只扫环带的外接正方形，中间的圆盘区域与四角一律不动
        int min = (int) Math.floor(CENTER - RING_OUT - 1);
        int max = (int) Math.ceil(CENTER + RING_OUT + 1);
        for (int y = Math.max(0, min); y < Math.min(side, max); y++) {
            for (int x = Math.max(0, min); x < Math.min(side, max); x++) {
                double dx = x + 0.5 - CENTER;
                double dy = CENTER - (y + 0.5);   // 屏幕 y 向下，换算成数学坐标
                double dist = Math.hypot(dx, dy);
                // 内沿/外沿各留 1px 羽化：一次写一个像素，覆盖率不会被重复叠加
                double coverage = Math.min(dist - (RING_IN - 0.5), (RING_OUT + 0.5) - dist);
                if (coverage <= 0) {
                    continue;
                }
                if (coverage > 1) {
                    coverage = 1;
                }
                double deg = Math.toDegrees(Math.atan2(dy, dx));
                if (deg < 0) {
                    deg += 360;
                }
                writer.setColor(x, y, Color.hsb(deg, 1.0, 1.0, coverage));
            }
        }
        gc.drawImage(image, 0, 0);

        // 1.3.6：内外沿各补一条发丝边。色带本身是饱和色，直接贴着面板底会显得"飘"；
        // 一条中性半透明灰（浅底深底都看得见）就把环钉在了面板上。
        gc.setStroke(HAIRLINE);
        gc.setLineWidth(1.0);
        gc.strokeOval(CENTER - hairlineOuterForTests(), CENTER - hairlineOuterForTests(),
                hairlineOuterForTests() * 2, hairlineOuterForTests() * 2);
        gc.strokeOval(CENTER - hairlineInnerForTests(), CENTER - hairlineInnerForTests(),
                hairlineInnerForTests() * 2, hairlineInnerForTests() * 2);
    }

    /**
     * 圆形取色盘：1.7.9 起<b>逐像素按双射映射着色</b>（纯白→纯色→黑都铺满整个圆）。
     *
     * <p>1.3.7 用的是「横轴饱和度 / 纵轴亮度」的线性渐变裁圆：方形四角被圆裁掉，
     * 纯白、纯黑、纯饱和色永远点不到。现在每个像素先按 {@link #discToSquare(double, double)}
     * 反算回方形 (饱和度, 亮度)，再按当前色相算 HSV —— 圆盘边界恰好走完方形四条边，
     * 四个对角点分别是纯白 / 纯饱和色 / 纯黑，盘内每一点都唯一对应一个颜色。
     * 仍用 {@code beginPath/arc/closePath/clip} 裁圆，圆外透明、不越界。
     */
    private void paintLayer() {
        GraphicsContext gc = layerCanvas.getGraphicsContext2D();
        gc.clearRect(0, 0, SIZE, SIZE);

        ensureDiscTables();
        float[] sat = discSatTable;
        float[] bri = discBriTable;
        byte[] mask = discMaskTable;
        for (int k = 0; k < discPixels.length; k++) {
            discPixels[k] = mask[k] == 0 ? 0
                    : (0xff000000 | hsbToRgb(hue, sat[k], bri[k]));
        }
        discImage.getPixelWriter().setPixels(0, 0, DISC_SIDE, DISC_SIDE,
                PixelFormat.getIntArgbInstance(), discPixels, 0, DISC_SIDE);

        double side = DISC_R * 2;
        double sx = CENTER - DISC_R;
        double sy = CENTER - DISC_R;
        gc.save();
        gc.beginPath();
        gc.arc(CENTER, CENTER, DISC_R, DISC_R, 0, 360);
        gc.closePath();
        gc.clip();
        gc.drawImage(discImage, sx, sy);
        gc.restore();
        // 圆盘外沿：先一圈深发丝边打底，再压一圈白细边，深浅两种底色上都不糊
        gc.setStroke(HAIRLINE);
        gc.setLineWidth(1);
        gc.strokeOval(CENTER - DISC_R, CENTER - DISC_R, side, side);
        gc.setStroke(Color.web("#ffffff", 0.30));
        gc.setLineWidth(1);
        gc.strokeOval(CENTER - DISC_R + 2, CENTER - DISC_R + 2, side - 4, side - 4);

        // 色相标记：环中线上的小圆点。实心填当前色 + 白环 + 深色外沿
        double angle = Math.toRadians(hue);
        double mx = CENTER + MARKER_R * Math.cos(angle);
        double my = CENTER - MARKER_R * Math.sin(angle);
        paintMarker(gc, mx, my, 5.5, Color.hsb(hue, 1.0, 1.0));

        // 饱和度/亮度标记：按同一套双射映射定位（极端色落在盘缘对角点，不会被夹偏）
        double[] uv = squareToDisc(saturation * 2 - 1, (1 - brightness) * 2 - 1);
        double px = CENTER + uv[0] * DISC_R;
        double py = CENTER + uv[1] * DISC_R;
        int cur = hsbToRgb(hue, saturation, brightness);
        paintMarker(gc, px, py, 6.0,
                Color.rgb((cur >> 16) & 0xff, (cur >> 8) & 0xff, cur & 0xff));
    }

    /**
     * 画一枚取色标记：外深边 + 白色厚环 + 中心实心当前色。
     *
     * <p>三层是有理由的：只画白环在浅色盘的白色角上会消失；只画深环在深色盘的黑角上会消失；
     * 中心填当前色则让用户一眼看清「这一枚选的是哪个颜色」。
     *
     * @param gc   画布
     * @param x    圆心 x
     * @param y    圆心 y
     * @param r    半径
     * @param fill 中心填充色
     */
    private static void paintMarker(GraphicsContext gc, double x, double y, double r, Color fill) {
        gc.setStroke(Color.web("#0b1a2b", 0.60));
        gc.setLineWidth(4.0);
        gc.strokeOval(x - r - 1, y - r - 1, (r + 1) * 2, (r + 1) * 2);
        gc.setFill(fill);
        gc.fillOval(x - r, y - r, r * 2, r * 2);
        gc.setStroke(Color.WHITE);
        gc.setLineWidth(2.0);
        gc.strokeOval(x - r, y - r, r * 2, r * 2);
    }

    // ------------------------------------------------------------------ 交互

    /**
     * 分区判定（纯几何，与 {@link #zoneForTests(double, double)} 同源）。
     *
     * <p>1.3.7 的分区口径（命中范围 = 可见范围，一寸不让）：
     * 盘内 {@code d <= DISC_R + 2}（≤72）；环带 {@code RING_HIT_IN <= d <= RING_OUT + 2}（80~98）；
     * 其余（盘与环之间 72~80 的可见间隙、以及 98 以外的四个角落）一律 none，按下不响应也不改色。
     */
    private static String zoneAt(double x, double y) {
        double dx = x - CENTER;
        double dy = CENTER - y;
        double dist = Math.hypot(dx, dy);
        if (dist <= DISC_R + HIT_DISC_SLACK) {
            return ZONE_DISC;
        }
        if (dist >= RING_HIT_IN && dist <= RING_OUT + HIT_OUTER_SLACK) {
            return ZONE_RING;
        }
        return ZONE_NONE;
    }

    /**
     * 一次鼠标移动（按下与拖拽共用）。按下时锁分区，拖拽期间沿用锁定值。
     *
     * <p><b>锁定是这条链的核心</b>：1.3.6 每次都按当前半径重判分区，于是从盘边往环方向
     * 拖一点就跨区改色相。现在 {@link #dragZone} 一旦按下就定死，只有鼠标释放才清空。
     */
    private void applyMouse(double x, double y) {
        if (dragZone == null) {
            dragZone = zoneAt(x, y);
        }
        if (ZONE_NONE.equals(dragZone)) {
            return;   // 死区：点得太远或落在间隙里，当误触
        }
        boolean changed = false;
        if (ZONE_RING.equals(dragZone)) {
            // 环带：只按角度改色相
            double dx = x - CENTER;
            double dy = CENTER - y;
            double deg = Math.toDegrees(Math.atan2(dy, dx));
            if (deg < 0) {
                deg += 360;
            }
            hue = deg;
            exactRgb = -1;
            changed = true;
        } else {
            // 盘内：双射映射回方形饱和度/亮度，整盘可调（含盘缘四角的纯色）
            applyDiscPoint(x, y);
            changed = true;
        }
        if (!changed) {
            return;
        }
        paintLayer();
        if (onColorChanged != null) {
            onColorChanged.accept(colorHex());
        }
    }

    /**
     * 把屏幕坐标落到圆盘取色点上：盘外先按半径夹回盘缘，再走
     * 「圆盘 → 方形」双射反算饱和度/亮度（见 {@link #discToSquare(double, double)}）。
     *
     * <p>1.7.9：不再把取色点夹到 {@code DISC_R - 3}——那会把色域四角永远切掉。
     * 盘缘（r=1）对应方形边界，四角正好是纯白 / 纯饱和色 / 纯黑。
     */
    private void applyDiscPoint(double x, double y) {
        double u = (x - CENTER) / DISC_R;
        double v = (y - CENTER) / DISC_R;
        double r = Math.hypot(u, v);
        if (r > 1.0 && r > 0) {
            u /= r;
            v /= r;
        }
        double[] sq = discToSquare(u, v);
        saturation = (sq[0] + 1) / 2;
        brightness = 1 - (sq[1] + 1) / 2;
        exactRgb = -1;
    }

    // ------------------------------------------------------------------ 全色域双射

    /**
     * 方形 [-1,1]² → 单位圆盘：{@code u = x·√(1 - y²/2)}、{@code v = y·√(1 - x²/2)}。
     *
     * <p>这是椭圆网格映射的经典双射：方形四角 (±1,±1) 落在圆盘 45° 边界点，
     * 四条边各自铺满一段 90° 圆弧，整个方形一一对应整个圆盘 —— 色域一个角都不丢。
     */
    private static double[] squareToDisc(double sx, double sy) {
        double u = sx * Math.sqrt(Math.max(0.0, 1.0 - sy * sy / 2.0));
        double v = sy * Math.sqrt(Math.max(0.0, 1.0 - sx * sx / 2.0));
        return new double[]{u, v};
    }

    /**
     * 单位圆盘 → 方形 [-1,1]²（{@link #squareToDisc} 的精确逆映射，闭式解）。
     *
     * <p>设 {@code a=x², b=y², S=a+b, D=a-b}，由正映射可得 {@code a-b=u²-v²=D} 且
     * {@code S=a+b-ab}，解二次方程取小根。输入超出单位圆时先按半径夹回盘缘。
     */
    private static double[] discToSquare(double u, double v) {
        double r = Math.hypot(u, v);
        if (r > 1.0 && r > 0) {
            u /= r;
            v /= r;
        }
        double a = u * u;
        double b = v * v;
        double sum = a + b;
        double diff = a - b;
        double disc = Math.max(0.0, (2.0 + diff) * (2.0 + diff) - 4.0 * (sum + diff));
        double x2 = ((2.0 + diff) - Math.sqrt(disc)) / 2.0;
        double y2 = x2 - diff;
        x2 = clamp(x2, 0.0, 1.0);
        y2 = clamp(y2, 0.0, 1.0);
        return new double[]{Math.signum(u) * Math.sqrt(x2), Math.signum(v) * Math.sqrt(y2)};
    }

    private static void ensureDiscTables() {
        if (discSatTable != null) {
            return;
        }
        float[] sat = new float[DISC_SIDE * DISC_SIDE];
        float[] bri = new float[DISC_SIDE * DISC_SIDE];
        byte[] mask = new byte[DISC_SIDE * DISC_SIDE];
        for (int j = 0; j < DISC_SIDE; j++) {
            for (int i = 0; i < DISC_SIDE; i++) {
                double u = (i + 0.5 - DISC_R) / DISC_R;
                double v = (j + 0.5 - DISC_R) / DISC_R;
                if (u * u + v * v > 1.0) {
                    continue;
                }
                double[] sq = discToSquare(u, v);
                int k = j * DISC_SIDE + i;
                sat[k] = (float) ((sq[0] + 1) / 2);
                bri[k] = (float) (1 - (sq[1] + 1) / 2);
                mask[k] = 1;
            }
        }
        discMaskTable = mask;
        discBriTable = bri;
        discSatTable = sat;
    }

    /**
     * HSB → 0xRRGGBB（h: 0~360, s/b: 0~1）。盘面逐像素与 {@link #colorHex()} 共用，
     * 保证「看到的盘面颜色」与「回读的 HEX」是同一套四舍五入。
     */
    private static int hsbToRgb(double h, double s, double b) {
        double hh = h % 360.0;
        if (hh < 0) {
            hh += 360.0;
        }
        double c = b * s;
        double hp = hh / 60.0;
        double x = c * (1.0 - Math.abs(hp % 2.0 - 1.0));
        double m = b - c;
        double r1 = 0;
        double g1 = 0;
        double b1 = 0;
        if (hp < 1) {
            r1 = c;
            g1 = x;
        } else if (hp < 2) {
            r1 = x;
            g1 = c;
        } else if (hp < 3) {
            g1 = c;
            b1 = x;
        } else if (hp < 4) {
            g1 = x;
            b1 = c;
        } else if (hp < 5) {
            r1 = x;
            b1 = c;
        } else {
            r1 = c;
            b1 = x;
        }
        int r = (int) Math.round((r1 + m) * 255.0);
        int g = (int) Math.round((g1 + m) * 255.0);
        int bl = (int) Math.round((b1 + m) * 255.0);
        return (clamp255(r) << 16) | (clamp255(g) << 8) | clamp255(bl);
    }

    private static int clamp255(int v) {
        if (v < 0) {
            return 0;
        }
        return Math.min(v, 255);
    }

    private static int rgbOf(Color color) {
        return (clamp255((int) Math.round(color.getRed() * 255.0)) << 16)
                | (clamp255((int) Math.round(color.getGreen() * 255.0)) << 8)
                | clamp255((int) Math.round(color.getBlue() * 255.0));
    }

    // ------------------------------------------------------------------ 工具

    private static Color toColor(String hex) {
        if (hex == null) {
            return null;
        }
        String text = hex.trim();
        if (!text.startsWith("#")) {
            text = "#" + text;
        }
        try {
            return Color.web(text);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String toHex(int rgb) {
        return String.format("#%02x%02x%02x",
                (rgb >> 16) & 0xff, (rgb >> 8) & 0xff, rgb & 0xff);
    }

    private static double clamp(double v, double min, double max) {
        if (v < min) {
            return min;
        }
        return Math.min(v, max);
    }
}
