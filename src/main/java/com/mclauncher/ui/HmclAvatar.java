package com.mclauncher.ui;

import com.mclauncher.SkinStore;
import javafx.scene.image.Image;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import javax.imageio.ImageIO;

/**
 * 头像统一入口（1.5 正式实现）。
 *
 * <p>把皮肤 64×64 的头部 UV 取出来，用 <b>2D 像素硬边</b> 画成一个「能看出立方体体积」的头像：
 * 正面贴正面像素、斜上方叠一条<b>顶面</b>（偏亮）、右侧叠一条<b>侧面</b>（偏暗），
 * 明暗用像素级亮度乘子（顶面 ×1.18、右侧面 ×0.70、正面 ×1.0），不做任何模糊插值
 * （调用方 ImageView 已 {@code setSmooth(false)}）。
 *
 * <p>为什么要「手绘立体」而不是真 3D：1.4.7 用 {@code SubScene} 做的小头像在本机（Intel Arc +
 * JavaFX21）大量渲染空白，1.4.8 已整体回退。这里完全不用 {@code SubScene}、不开线程、不开
 * {@code AnimationTimer}，纯整数像素绘制，任何输入都返回非空图（null 字节 / 坏 PNG / 64×32 老皮 /
 * HD 128×256 皮全部兜底），绝不复现 1.4.7 的空白头像。
 *
 * <p>投影方式（等距感的斜投影，硬边像素风）：
 * <pre>
 *     depth 轴指向「右上 45°」。正面是一个 side×side 的正方形，
 *     顶面 = 正面上沿沿 depth 挤出、右侧面 = 正面右沿沿 depth 挤出。
 *     depth 偏移 D 像素；整块按 64×64 画布居中。
 * </pre>
 *
 * <p>对外契约（调用方只认这两个签名，改签名必须同步 {@code ShellView}）：
 * <ul>
 *   <li>{@link #head(String, byte[])}：{@code model} 取 {@code "slim"} / {@code "default"}
 *       （头本身无臂，两模型共用同一套头部 UV，所以 model 只作语义标注）；{@code skinPng} 是整张皮肤 PNG。</li>
 *   <li>{@link #headOf(String)}：取不到皮肤时按账号名兜底（给默认史蒂夫立体头，绝不留空白）。</li>
 * </ul>
 */
public final class HmclAvatar {

    /** 1.5 指纹：构建门禁扫常量池用，最终实现保留同一字符串（勿改这串字）。 */
    public static final String FP_1_5_AVATAR = "GBL 1.5 头像统一入口（2D 立体光影）";
    static { System.err.println("[ui] " + FP_1_5_AVATAR); }

    /** 细臂模型的 model 关键字（Minecraft 的 alex 模型）。 */
    public static final String MODEL_SLIM = "slim";

    /** 宽臂 / 经典模型的 model 关键字。 */
    public static final String MODEL_DEFAULT = "default";

    /** 输出边长（像素）：调用方 setSmooth(false) 放大后仍是像素级锐利。 */
    private static final int OUT = 64;

    /** 正面正方形的边长（像素）。 */
    private static final int SIDE = 40;
    /** depth 轴在 2D 上的偏移（像素），指向右上 45°：每前进 1 像素深度，x+1、y-1。 */
    private static final int DEPTH = 14;
    /** 正面正方形左上角：整块（SIDE+DEPTH 见方 = 54）在 64 画布内居中 → 边距 (64-54)/2 = 5。 */
    private static final int FRONT_X = 5;
    private static final int FRONT_Y = 5 + DEPTH;   // 顶面从 FRONT_Y-DEPTH 起，正好贴到画布上沿留白

    /** 明暗乘子：顶面偏亮、右侧面偏暗、正面中性 —— 像素级亮度乘，不做模糊。 */
    private static final double SHADE_FRONT = 1.0;
    private static final double SHADE_TOP = 1.18;
    private static final double SHADE_RIGHT = 0.70;

    // 64×64 头部各面 UV 起点（老式 64×32 头/帽坐标与 64×64 一致）。
    private static final int TOP_X = 8, TOP_Y = 0;      // 顶面 (8,0) 8×8
    private static final int FRONT_FACE_X = 8, FRONT_FACE_Y = 8;  // 正面 (8,8) 8×8
    private static final int RIGHT_X = 0, RIGHT_Y = 8;  // 右侧面 (0,8) 8×8
    // 帽子层（overlay）起点 = 基面 + 32（标准 64×64 布局）。
    private static final int HAT_TOP_X = 40, HAT_TOP_Y = 0;
    private static final int HAT_FRONT_X = 40, HAT_FRONT_Y = 8;
    private static final int HAT_RIGHT_X = 32, HAT_RIGHT_Y = 8;

    private HmclAvatar() {
    }

    /**
     * 按皮肤字节渲染一枚「带顶面 + 侧面明暗」的立体头像。
     *
     * @param model    {@code "slim"} 或 {@code "default"}；头本身无臂，两模型共用头部 UV（仅语义标注）
     * @param skinPng  整张皮肤 PNG 的原始字节，可为 {@code null}（退化为默认头像）
     * @return 头像图，永远非 {@code null}
     */
    public static Image head(String model, byte[] skinPng) {
        BufferedImage skin = decode(skinPng);
        if (skin == null) {
            // 解码失败 / null / 超大 PNG：退回默认史蒂夫立体头（不递归 head，避免再次失败时栈深）。
            BufferedImage steve = decode(defaultSteveBytes());
            return render(steve);   // steve 也可能为 null → render 里再给纯色立体兜底
        }
        return render(skin);
    }

    /**
     * 取不到皮肤字节时的兜底头像（默认史蒂夫立体头）。
     *
     * @param accountName 账号名（本实现不使用；保留形参以兼容调用方，将来可按名取皮肤）
     * @return 头像图，永远非 {@code null}
     */
    public static Image headOf(String accountName) {
        return render(decode(defaultSteveBytes()));   // decode 失败 → render 纯色立体兜底
    }

    // ---------------------------------------------------------------- 解码（同步、防超大图、防异常）

    /** PNG 签名；IHDR 宽高在字节 16..23（大端）。 */
    private static final byte[] PNG_SIG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final int MAX_PNG_DIM = 4096;

    /** 同步解码；null / 超大图 / 坏格式一律返回 null（由 render 兜底，不抛到 UI 线程）。 */
    private static BufferedImage decode(byte[] png) {
        if (png == null || png.length == 0 || isOversizedPng(png)) {
            return null;
        }
        try {
            return ImageIO.read(new ByteArrayInputStream(png));
        } catch (Exception ex) {
            return null;
        }
    }

    /** 只读 PNG 头判超大图，避免 OutOfMemoryError 打爆 JVM；非 PNG 不误判。 */
    private static boolean isOversizedPng(byte[] png) {
        if (png.length < 24) {
            return false;
        }
        for (int i = 0; i < PNG_SIG.length; i++) {
            if (png[i] != PNG_SIG[i]) {
                return false;
            }
        }
        int w = ((png[16] & 0xFF) << 24) | ((png[17] & 0xFF) << 16) | ((png[18] & 0xFF) << 8) | (png[19] & 0xFF);
        int h = ((png[20] & 0xFF) << 24) | ((png[21] & 0xFF) << 16) | ((png[22] & 0xFF) << 8) | (png[23] & 0xFF);
        return w > MAX_PNG_DIM || h > MAX_PNG_DIM;
    }

    private static byte[] defaultSteveBytes() {
        try {
            return SkinStore.defaultBytes("steve");
        } catch (Exception ex) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 绘制

    /**
     * 把皮肤画成立体头像。skin 为 null 时用纯色立体兜底（正面中灰、顶面偏亮、右侧偏暗），
     * 保证任何情况下都返回一张非空、可辨认的立方体头像。
     */
    private static WritableImage render(BufferedImage skin) {
        WritableImage out = new WritableImage(OUT, OUT);
        PixelWriter pw = out.getPixelWriter();
        // 先整张透明（斜投影后四角会留出透明背景，和 HMCL 一致）。
        for (int y = 0; y < OUT; y++) {
            for (int x = 0; x < OUT; x++) {
                pw.setArgb(x, y, 0);
            }
        }
        if (skin == null) {
            drawSolidCube(pw);
            return out;
        }
        int scale = skin.getWidth() / 64;   // HD 皮肤按 width/64 缩放取像素
        if (scale < 1) {
            scale = 1;
        }
        boolean hasHat = skin.getWidth() >= 48 && skin.getHeight() >= 16;

        for (int y = 0; y < OUT; y++) {
            for (int x = 0; x < OUT; x++) {
                int argb = pickPixel(skin, scale, hasHat, x, y);
                if (argb != 0) {
                    pw.setArgb(x, y, argb);
                }
            }
        }
        return out;
    }

    /**
     * 对一个输出像素判定它落在哪个面、取皮肤哪个 texel、套多少明暗。
     * 判定顺序：正面 → 顶面 → 右侧面；都不落在立方体上返回 0（透明）。
     */
    private static int pickPixel(BufferedImage skin, int scale, boolean hasHat, int x, int y) {
        // 正面：正对镜头的大正方形
        if (x >= FRONT_X && x < FRONT_X + SIDE && y >= FRONT_Y && y < FRONT_Y + SIDE) {
            int u = x - FRONT_X;   // 0..SIDE-1
            int v = y - FRONT_Y;
            int argb = facePixel(skin, scale, hasHat,
                    FRONT_FACE_X, FRONT_FACE_Y, HAT_FRONT_X, HAT_FRONT_Y, map8(u, SIDE), map8(v, SIDE));
            return shade(argb, SHADE_FRONT);
        }
        // 顶面：位于正面上方，向右上挤出的平行四边形
        if (y < FRONT_Y) {
            int w = FRONT_Y - y;                 // 深度 1..DEPTH
            if (w >= 0 && w <= DEPTH) {
                int xStart = FRONT_X + w;        // 越深越偏右
                if (x >= xStart && x < xStart + SIDE) {
                    int u = x - xStart;          // 沿正面宽方向
                    int argb = facePixel(skin, scale, hasHat,
                            TOP_X, TOP_Y, HAT_TOP_X, HAT_TOP_Y, map8(u, SIDE), map8(w, DEPTH));
                    return shade(argb, SHADE_TOP);
                }
            }
        }
        // 右侧面：位于正面右侧，向下右挤出的平行四边形
        if (x >= FRONT_X + SIDE) {
            int v = x - (FRONT_X + SIDE);        // 深度 0..DEPTH
            if (v >= 0 && v <= DEPTH) {
                int yStart = FRONT_Y - v;        // 越深越偏上
                if (y >= yStart && y < yStart + SIDE) {
                    int h = y - yStart;          // 沿正面高方向
                    int argb = facePixel(skin, scale, hasHat,
                            RIGHT_X, RIGHT_Y, HAT_RIGHT_X, HAT_RIGHT_Y, map8(v, DEPTH), map8(h, SIDE));
                    return shade(argb, SHADE_RIGHT);
                }
            }
        }
        return 0;
    }

    /** 把面内局部坐标（0..faceSize-1）线性映到 8 宽 texel（最近邻，钳到 0..7）。 */
    private static int map8(int local, int faceSize) {
        int idx = (local * 8) / faceSize;
        if (idx < 0) {
            return 0;
        }
        if (idx > 7) {
            return 7;
        }
        return idx;
    }

    /**
     * 取某面某 texel：优先帽子层（overlay）不透明像素，否则用基面像素。
     * 越界 / 透明一律返回 0（该像素透明）。
     */
    private static int facePixel(BufferedImage skin, int scale, boolean hasHat,
                                 int baseX, int baseY, int hatX, int hatY, int u, int v) {
        int argb = safeRgb(skin, (baseX + u) * scale, (baseY + v) * scale);
        if (hasHat) {
            int hat = safeRgb(skin, (hatX + u) * scale, (hatY + v) * scale);
            if ((hat >>> 24) != 0) {   // 帽子层不透明才覆盖
                argb = hat;
            }
        }
        return argb;
    }

    /** 带界防御的 getRGB；越界返回 0（透明）。 */
    private static int safeRgb(BufferedImage img, int px, int py) {
        if (px < 0 || py < 0 || px >= img.getWidth() || py >= img.getHeight()) {
            return 0;
        }
        return img.getRGB(px, py);
    }

    /** 像素级亮度乘子：透明像素保持透明；RGB 各通道乘 f 后钳到 0..255。 */
    private static int shade(int argb, double f) {
        int a = (argb >>> 24) & 0xFF;
        if (a == 0) {
            return 0;
        }
        int r = clamp255((int) Math.round(((argb >> 16) & 0xFF) * f));
        int g = clamp255((int) Math.round(((argb >> 8) & 0xFF) * f));
        int b = clamp255((int) Math.round((argb & 0xFF) * f));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** skin 为 null 时的纯色立体兜底：正面 #9AA3AD、顶面更亮、右侧更暗，仍是一个立方体头。 */
    private static void drawSolidCube(PixelWriter pw) {
        int base = 0xFF9AA3AD;
        for (int y = 0; y < OUT; y++) {
            for (int x = 0; x < OUT; x++) {
                int argb = pickSolid(x, y, base);
                if (argb != 0) {
                    pw.setArgb(x, y, argb);
                }
            }
        }
    }

    private static int pickSolid(int x, int y, int base) {
        if (x >= FRONT_X && x < FRONT_X + SIDE && y >= FRONT_Y && y < FRONT_Y + SIDE) {
            return shade(base, SHADE_FRONT);
        }
        if (y < FRONT_Y) {
            int w = FRONT_Y - y;
            if (w >= 0 && w <= DEPTH && x >= FRONT_X + w && x < FRONT_X + w + SIDE) {
                return shade(base, SHADE_TOP);
            }
        }
        if (x >= FRONT_X + SIDE) {
            int v = x - (FRONT_X + SIDE);
            if (v >= 0 && v <= DEPTH) {
                int yStart = FRONT_Y - v;
                if (y >= yStart && y < yStart + SIDE) {
                    return shade(base, SHADE_RIGHT);
                }
            }
        }
        return 0;
    }
}
