package com.mclauncher.ui;

import com.mclauncher.SkinStore;
import javafx.scene.image.Image;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import javax.imageio.ImageIO;

/**
 * 账号头像统一入口（1.5.1：头像回退纯 2D 平面正脸，还原 1.4.8/1.4.9 的 {@code SkinRender.head}）。
 *
 * <p>绘制只取皮肤头部<b>正面</b>：基面 UV (8,8) 8×8 + 帽子层 (40,8) 8×8（仅帽子层非透明像素覆盖基面），
 * 按最近邻硬边放大到 64×64 的正方形平面头像。不做顶面、不做右侧面、不做斜投影，
 * 也不施加任何明暗乘子（旧 1.5 的顶面 ×1.18 / 右侧 ×0.70 一律去掉）。背景保持透明，
 * 调用方 ImageView 已 {@code setSmooth(false)}，放大后仍是像素锐利。
 *
 * <p>这版刻意不建 {@code SubScene}、不开线程、不开 {@code AnimationTimer}：1.4.7 的 3D 小头像
 * 在本机（Intel Arc + JavaFX21）大量渲染空白，1.4.8 已整体回退；这里整条路径同步整数像素绘制，
 * 任何输入都返回非空图（null 字节 / 坏 PNG / 64×32 老皮 / HD 128×256 皮 / 超大图全部兜底），
 * 绝不复现空白头像。
 *
 * <p>对外契约（调用方只认这两个签名，改签名必须同步 {@code ShellView}）：
 * <ul>
 *   <li>{@link #head(String, byte[])}：{@code model} 取 {@code "slim"} / {@code "default"}
 *       （平面正脸与臂宽无关，两模型共用同一套头部 UV，model 仅作语义标注）；
 *       {@code skinPng} 是整张皮肤 PNG 字节。</li>
 *   <li>{@link #headOf(String)}：取不到皮肤时按账号名兜底（默认史蒂夫正面脸，绝不留空白）。</li>
 * </ul>
 */
public final class HmclAvatar {

    /** 1.5 指纹：构建门禁扫常量池用，历史指纹逐字保留（勿改这串字）。 */
    public static final String FP_1_5_AVATAR = "GBL 1.5 头像统一入口（2D 立体光影）";
    /** 1.5.1 指纹：头像回退纯 2D 平面正脸（构建门禁扫常量池用，static 块引用保证进常量池）。 */
    public static final String FP_1_5_1_AVATAR = "GBL 1.5.1 头像回退纯2D平面正脸";
    static {
        System.err.println("[ui] " + FP_1_5_AVATAR);
        System.err.println("[ui] " + FP_1_5_1_AVATAR);
    }

    /** 细臂模型的 model 关键字（Minecraft 的 alex 模型）。 */
    public static final String MODEL_SLIM = "slim";

    /** 宽臂 / 经典模型的 model 关键字。 */
    public static final String MODEL_DEFAULT = "default";

    /** 输出边长（像素）：8×8 正脸 ×8 硬边放大 = 64×64；调用方 setSmooth(false) 放大后仍像素锐利。 */
    private static final int OUT = 64;
    /** 正脸 UV 边长（texel）。 */
    private static final int FACE = 8;
    /** 硬边放大倍数：8 → 64。 */
    private static final int SCALE = 8;

    // 64×64 头部正面 UV（老式 64×32 的头/帽正面坐标与 64×64 一致）。
    private static final int FRONT_X = 8, FRONT_Y = 8;    // 基面正面 (8,8) 8×8
    private static final int HAT_X = 40, HAT_Y = 8;       // 帽子层正面 (40,8) 8×8

    private HmclAvatar() {
    }

    /**
     * 按皮肤字节渲染一枚纯 2D 平面正脸头像。
     *
     * @param model    {@code "slim"} 或 {@code "default"}；平面正脸与臂宽无关（仅语义标注）
     * @param skinPng  整张皮肤 PNG 的原始字节，可为 {@code null}（退化为默认头像）
     * @return 头像图，永远非 {@code null}
     */
    public static Image head(String model, byte[] skinPng) {
        BufferedImage skin = decode(skinPng);
        if (skin == null) {
            // 解码失败 / null / 超大 PNG：退回默认史蒂夫正面脸（不递归 head，避免再次失败时栈深）。
            BufferedImage steve = decode(defaultSteveBytes());
            return render(steve);   // steve 也可能为 null → render 里再给纯色兜底
        }
        return render(skin);
    }

    /**
     * 取不到皮肤字节时的兜底头像（默认史蒂夫正面脸）。
     *
     * @param accountName 账号名（本实现不使用；保留形参以兼容调用方，将来可按名取皮肤）
     * @return 头像图，永远非 {@code null}
     */
    public static Image headOf(String accountName) {
        return render(decode(defaultSteveBytes()));   // decode 失败 → render 纯色兜底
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

    // ---------------------------------------------------------------- 绘制（纯 2D 正脸，无投影无明暗）

    /**
     * 把皮肤画成平面正脸头像。skin 为 null 时用纯色平面兜底，保证任何情况下都返回非空图。
     * 取色口径与 1.4.8/1.4.9 的 {@code SkinRender.head} 一致：基面 (8,8) + 帽子 (40,8) 覆盖，
     * 差别仅在按 {@code width/64} 支持 HD 皮肤、并按 8 倍硬边放大到 64×64。
     */
    private static WritableImage render(BufferedImage skin) {
        WritableImage out = new WritableImage(OUT, OUT);
        PixelWriter pw = out.getPixelWriter();
        if (skin == null) {
            drawSolidFace(pw);
            return out;
        }
        int scale = skin.getWidth() / 64;   // HD 皮肤按 width/64 缩放取像素
        if (scale < 1) {
            scale = 1;
        }
        boolean hasHat = skin.getWidth() >= 48 && skin.getHeight() >= 16;

        // 只有正脸：8×8 texel 各自放大成 8×8 方块，直接写满输出，不铺背景、不做任何面投影。
        for (int y = 0; y < FACE; y++) {
            for (int x = 0; x < FACE; x++) {
                int argb = facePixel(skin, scale, hasHat, x, y);
                for (int dy = 0; dy < SCALE; dy++) {
                    for (int dx = 0; dx < SCALE; dx++) {
                        pw.setArgb(x * SCALE + dx, y * SCALE + dy, argb);
                    }
                }
            }
        }
        return out;
    }

    /**
     * 取正脸某 texel：优先帽子层（overlay）不透明像素，否则用基面像素。
     * 越界一律返回 0（透明），绝不抛异常。
     */
    private static int facePixel(BufferedImage skin, int scale, boolean hasHat, int u, int v) {
        int argb = safeRgb(skin, (FRONT_X + u) * scale, (FRONT_Y + v) * scale);
        if (hasHat) {
            int hat = safeRgb(skin, (HAT_X + u) * scale, (HAT_Y + v) * scale);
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

    /** 皮肤完全不可用时给一张纯色平面脸（正方形、无投影无明暗），保证绝不留空白。 */
    private static void drawSolidFace(PixelWriter pw) {
        for (int y = 0; y < OUT; y++) {
            for (int x = 0; x < OUT; x++) {
                pw.setArgb(x, y, 0xFF9AA3AD);
            }
        }
    }
}
