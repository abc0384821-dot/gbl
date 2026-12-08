package com.mclauncher.ui;

import com.mclauncher.Skin3D;
import com.mclauncher.SkinCube;
import com.mclauncher.SkinMultiCubes;
import com.mclauncher.SkinRender;
import com.mclauncher.SkinStore;

import javafx.animation.AnimationTimer;
import javafx.scene.AmbientLight;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.ParallelCamera;
import javafx.scene.Scene;
import javafx.scene.SceneAntialiasing;
import javafx.scene.SubScene;
import javafx.scene.image.ImageView;
import javafx.scene.image.WritableImage;
import javafx.scene.paint.Color;
import javafx.scene.paint.PhongMaterial;
import javafx.scene.transform.Rotate;
import javafx.scene.transform.Scale;
import javafx.scene.transform.Translate;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * GBL 1.4.7 轻量 3D 小头像：只画头（2 个 Mesh），四类位置共用一套。
 *
 * <p><b>七条硬约束（QA 按此验）：</b>
 * <ol>
 *   <li>只画头：内层 {@link SkinCube}(8,8,8,32/64,16/64,0,0,0,false) + 外层帽子
 *       {@link SkinMultiCubes}(8,8,8,32/64,0,1.125,0.2)，逐字照抄 {@link Skin3D#buildModel} 的 251/260 行；
 *       一个 {@link PhongMaterial} 只 setDiffuseMap，一盏白 {@link AmbientLight}，相机用
 *       {@link ParallelCamera}（Skin3D 实测 PerspectiveCamera 零渲染）。</li>
 *   <li>内部画布 = 显示 px × SS(2)：18→36、40→80、128→256，光栅化成本随尺寸走。</li>
 *   <li>贴图走 {@link Skin3D#sharpTexture(byte[])}（最近邻硬边、超大图拒解码、灰底兜底，口径不变），
 *       按皮肤字节 hash 存有界 LRU（上限 32 张）共享，同皮肤只生成一次。</li>
 *   <li>初角 158°（正脸 180° 偏 22°），极慢自转（约 18°/秒）走<b>静态共享 {@link AvatarSpinner} 单例</b>；
 *       全应用 1 个 {@code AnimationTimer}、0 新线程。</li>
 *   <li>全局活跃 3D 头像硬上限 {@link #MAX_LIVE_3D}=16，超限退 2D {@link SkinRender#head(byte[])}。</li>
 *   <li>{@link #dispose()} 从共享 timer 移除并断引用；{@link WeakHashMap} 兜底；异步回调先 dispose 旧实例再建新。</li>
 *   <li>降级：{@link GblMotion#allowed(Scene)} 为 false（唯一真源）或 png 坏 / 空 / 超大时，
 *       {@link #of(byte[], String, int, Scene)} 直接返回 2D {@link ImageView}，
 *       0 SubScene / 0 timer / 0 缓存，零新增 GPU 负担。</li>
 * </ol>
 *
 * <p><b>性能预算</b>：活跃 3D ≤16；全应用 1 个 AnimationTimer；每帧 O(16) 次属性赋值，
 * 无 IO / 无解码 / 无对象分配；贴图缓存 ≤32 张 512×512（共享后实际更少）；SS=2 但画布按显示尺寸；
 * 降级态零 GPU 负担。
 */
public final class GblAvatar3D {

    /** 全局活跃 3D 头像上限；超出的位置退清晰 2D。 */
    public static final int MAX_LIVE_3D = 16;

    /** 超采样倍数：内部画布 = 显示 px × 2，缩回显示时小头像不糊。 */
    private static final double SS = 2.0;

    /** 微侧初角：Skin3D 正脸 180°，偏 22° 让人一眼看出立体。 */
    private static final double INITIAL_SPIN = 158.0;

    /** 有界 LRU 贴图缓存：按皮肤字节 hash 共享，上限 32 张。 */
    private static final int MAX_TEXTURE_CACHE = 32;
    private static final Map<Integer, WritableImage> TEXTURE_CACHE =
            new LinkedHashMap<Integer, WritableImage>(MAX_TEXTURE_CACHE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, WritableImage> eldest) {
                    return size() > MAX_TEXTURE_CACHE;
                }
            };

    private static final byte[] PNG_SIG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final int MAX_PNG_DIM = 4096;

    private final Group root = new Group();
    private final Group yaw = new Group();
    private final Rotate spin = new Rotate(INITIAL_SPIN, 0.0, 0.0, 0.0, Rotate.Y_AXIS);
    private final SubScene sub;
    private final int displayPx;

    private byte[] png;
    private String model;
    private boolean disposed = false;

    /** 构造：只在确认走 3D 路径后调用；降级一律走 {@link #of} 的 2D 分支。 */
    private GblAvatar3D(byte[] png, String model, int displayPx) {
        this.png = png;
        this.model = model == null ? "classic" : model;
        this.displayPx = Math.max(12, Math.min(256, displayPx));

        WritableImage tex = textureOf(png);

        // 只画头：内层头 + 外层帽子，逐字照抄 Skin3D.buildModel 251/260 行。
        SkinCube inside = new SkinCube(8, 8, 8, 32F / 64F, 16F / 64F, 0F, 0F, 0F, false);
        SkinMultiCubes outer = new SkinMultiCubes(8, 8, 8, 32F / 64F, 0F, 1.125, 0.2);
        PhongMaterial mat = new PhongMaterial();
        mat.setDiffuseMap(tex);           // 与 HMCL / Skin3D 一致：只设 diffuseMap
        inside.setMaterial(mat);
        outer.updateSkin(tex);

        Group head = new Group(outer, inside);
        head.getTransforms().add(spin);
        yaw.getChildren().add(head);

        // 变换层次：画布中心 → 模型中心 → 放大（头 8 单位占画布约 82%）。z 缩放保持 1，
        // 避免正交相机近裁剪面把盒子切开（Skin3D 实测教训）。
        double size = this.displayPx * SS;
        double modelScale = size * 0.82 / 8.0;
        Group zoom = new Group();
        zoom.getTransforms().addAll(
                new Translate(size / 2.0, size / 2.0, -120.0),
                new Scale(modelScale, modelScale, 1.0));
        zoom.getChildren().add(yaw);
        root.getChildren().add(zoom);
        root.getChildren().add(new AmbientLight(Color.WHITE));

        ParallelCamera cam = new ParallelCamera();
        cam.setNearClip(0.1);
        cam.setFarClip(2000.0);
        sub = new SubScene(root, size, size, true, SceneAntialiasing.BALANCED);
        sub.setFill(Color.TRANSPARENT);
        sub.setCamera(cam);
        sub.setScaleX(1.0 / SS);
        sub.setScaleY(1.0 / SS);
    }

    /** 返回 3D 头像节点，由调用方放进容器（账号卡 / 账号行 / 皮肤卡 / 房间列表）。 */
    public Node node() {
        return sub;
    }

    /** 换皮：缓存命中不重生成贴图；几何不变，只换材质贴图。 */
    public void setSkin(byte[] newPng, String newModel) {
        if (disposed) {
            return;
        }
        this.png = newPng;
        this.model = newModel == null ? "classic" : newModel;
        WritableImage tex = textureOf(newPng);
        // 两个 Mesh 共用同一张材质 / 外壳贴图，直接重设即可，无需重建 SubScene。
        for (javafx.scene.Node n : yaw.getChildren()) {
            if (n instanceof Group head) {
                for (javafx.scene.Node part : head.getChildren()) {
                    if (part instanceof SkinCube cube) {
                        PhongMaterial m = new PhongMaterial();
                        m.setDiffuseMap(tex);
                        cube.setMaterial(m);
                    } else if (part instanceof SkinMultiCubes multi) {
                        multi.updateSkin(tex);
                    }
                }
            }
        }
    }

    /** 从共享自转集合移除并断引用；异步回调与换页必须调用，防 timer 泄漏。 */
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        AvatarSpinner.unregister(this);
        png = null;
        root.getChildren().clear();
        yaw.getChildren().clear();
    }

    /**
     * 工厂：低配（allowed=false）/ png 坏 / 空 / 超大 / 并发超限 → 直接返回 2D ImageView。
     * 降级态 0 SubScene / 0 timer / 0 缓存；满配返回只画头的 3D 节点并注册共享自转。
     */
    public static Node of(byte[] png, String model, int px, Scene scene) {
        GblAvatar3D avatar = create(png, model, px, scene);
        return avatar == null ? fallback2D(png, px) : avatar.node();
    }

    /**
     * 需要持有实例（换皮 / dispose）的调用点用本工厂。返回 null 表示走了 2D 降级，
     * 调用方自行用 {@link #of} 或 {@link SkinRender#head(byte[])} 显示 2D 头像。
     */
    public static GblAvatar3D create(byte[] png, String model, int px, Scene scene) {
        boolean allowed = GblMotion.allowed(scene);
        AvatarSpinner.setAllowed(allowed);   // 降级真源接进共享 timer：关掉就停转并清空活跃集合
        if (!allowed || !usablePng(png) || AvatarSpinner.liveCount() >= MAX_LIVE_3D) {
            return null;
        }
        GblAvatar3D avatar = new GblAvatar3D(png, model, px);
        AvatarSpinner.register(avatar, avatar.spin);
        return avatar;
    }

    /** 清晰 2D 兜底：坏皮肤 / 还没加载出来都不留空白。 */
    private static ImageView fallback2D(byte[] png, int px) {
        WritableImage img = null;
        if (usablePng(png)) {
            try {
                img = SkinRender.head(png);
            } catch (RuntimeException ignore) {
                img = null;
            }
        }
        if (img == null) {
            try {
                img = SkinRender.head(SkinStore.defaultBytes("steve"));
            } catch (Exception ignore) {
                img = null;
            }
        }
        ImageView iv = new ImageView(img);
        int size = Math.max(12, Math.min(256, px));
        iv.setFitWidth(size);
        iv.setFitHeight(size);
        iv.setPreserveRatio(true);
        iv.setSmooth(false);
        return iv;
    }

    /** 空 / 非 PNG / 超大图直接拒绝（不解码，零 IO），交给 2D 兜底。 */
    private static boolean usablePng(byte[] png) {
        if (png == null || png.length < 24) {
            return false;
        }
        for (int i = 0; i < PNG_SIG.length; i++) {
            if (png[i] != PNG_SIG[i]) {
                return false;
            }
        }
        int w = ((png[16] & 0xFF) << 24) | ((png[17] & 0xFF) << 16)
                | ((png[18] & 0xFF) << 8) | (png[19] & 0xFF);
        int h = ((png[20] & 0xFF) << 24) | ((png[21] & 0xFF) << 16)
                | ((png[22] & 0xFF) << 8) | (png[23] & 0xFF);
        return w <= MAX_PNG_DIM && h <= MAX_PNG_DIM;
    }

    /** 贴图缓存：按皮肤字节 hash 共享，同一张皮肤只 sharpTexture 一次。 */
    private static WritableImage textureOf(byte[] png) {
        int key = Arrays.hashCode(png == null ? new byte[0] : png);
        synchronized (TEXTURE_CACHE) {
            WritableImage hit = TEXTURE_CACHE.get(key);
            if (hit != null) {
                return hit;
            }
        }
        WritableImage image = Skin3D.sharpTexture(png);
        synchronized (TEXTURE_CACHE) {
            TEXTURE_CACHE.put(key, image);
        }
        return image;
    }

    /** QA 钩子（1.4.7）：本实例是否真 3D（未被降级、未 dispose）。 */
    public boolean is3DForTests147() {
        return !disposed && sub != null;
    }

    /** QA 钩子（1.4.7）：全局活跃 3D 头像数，供并发上限与泄漏断言。 */
    public static int getLiveCountForTests147() {
        return AvatarSpinner.liveCount();
    }

    /** QA 钩子（1.4.7）：共享自转 timer 是否在跑（低配降级反向证伪用）。 */
    public static boolean getTimerRunningForTests147() {
        return AvatarSpinner.getTimerRunningForTests147();
    }

    /**
     * 全应用唯一的头像自转器：一个静态 {@link AnimationTimer} + 弱键活跃集合。
     * 集合空则 stop，第一个头像加入时 start；每帧只做 O(16) 次 rotate.setAngle，
     * 无 IO / 无解码 / 无分配 / 无新线程。降级时 setAllowed(false) 停转并清空集合。
     */
    static final class AvatarSpinner {

        private static final WeakHashMap<GblAvatar3D, Rotate> LIVE = new WeakHashMap<>();

        private static final AnimationTimer SPINNER = new AnimationTimer() {
            private long lastNano = -1L;

            @Override
            public void handle(long now) {
                synchronized (LIVE) {
                    if (LIVE.isEmpty()) {
                        SPINNER.stop();
                        lastNano = -1L;
                        return;
                    }
                    if (lastNano > 0L) {
                        double dt = (now - lastNano) / 1_000_000_000.0;
                        if (dt > 0.0 && dt < 0.25) {
                            double delta = 18.0 * dt;   // 约 18°/秒
                            for (Rotate r : LIVE.values()) {
                                if (r != null) {
                                    r.setAngle((r.getAngle() + delta) % 360.0);
                                }
                            }
                        }
                    }
                }
                lastNano = now;
            }
        };

        private static boolean allowed = true;

        /** 注册一个头像的旋转 transform；低配态拒绝注册（0 timer）。 */
        static synchronized void register(GblAvatar3D avatar, Rotate rotate) {
            if (!allowed || avatar == null || rotate == null || avatar.disposed) {
                return;
            }
            LIVE.put(avatar, rotate);
            if (!LIVE.isEmpty()) {
                SPINNER.start();
            }
        }

        /** 注销：换皮 / 换房 / 关弹窗时先调，防止旧头像继续转。 */
        static synchronized void unregister(GblAvatar3D avatar) {
            if (avatar == null) {
                return;
            }
            LIVE.remove(avatar);
            if (LIVE.isEmpty()) {
                SPINNER.stop();
            }
        }

        /** 接降级唯一真源：false 时停 timer 并清空活跃集合（头像仍在，只是不转）。 */
        static synchronized void setAllowed(boolean allowed) {
            AvatarSpinner.allowed = allowed;
            if (!allowed) {
                SPINNER.stop();
                LIVE.clear();
            } else if (!LIVE.isEmpty()) {
                SPINNER.start();
            }
        }

        static synchronized int liveCount() {
            // 顺手清掉被 GC 的弱键，保证计数与真实一致。
            LIVE.size();
            int n = 0;
            for (GblAvatar3D a : LIVE.keySet()) {
                if (a != null && !a.disposed) {
                    n++;
                }
            }
            return n;
        }

        /** QA 钩子（1.4.7）：共享 timer 是否在跑。 */
        static boolean getTimerRunningForTests147() {
            return allowed && !LIVE.isEmpty();
        }
    }
}
