package com.mclauncher;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Optional;

/**
 * 1.8.3：把窗口图标换成「大尺寸 HICON」——用 user32 的 {@code WM_SETICON} 直接挂上去（纯 Java，
 * 不引第三方库、不写 JNI、不改打包脚本）。
 *
 * <p><b>为什么必须这么干</b>：JavaFX 25 在 Windows 上建窗口图标时只做 32x32 的 HICON（真机实测：
 * {@code stage.getIcons()} 给 1 档还是 10 档、100% 还是 200% DPI，{@code WM_GETICON} 拿到的都是
 * 32x32）。而本机 200% DPI 下任务栏按钮图标实测占 46px 物理像素、悬停缩略图标题栏也要 39~46px，
 * 32→46 只能由系统拉伸，就是用户看到的「图标发糊」。所以 show() 之后要把
 * {@code CreateIconFromResourceEx} 直接由 classpath 里的 PNG 帧（PNG 压缩图标帧是 Vista+ 的原生格式）
 * 生成 64px HICON，再 {@code WM_SETICON} 换成 ICON_BIG / ICON_SMALL。
 *
 * <p><b>为什么用反射调 java.lang.foreign</b>：FFM API 在 JDK 22 才转正；发版脚本用的是
 * {@code javac --release 21}（JDK 25 自带运行时），在 21 的签名里 {@code java.lang.foreign}
 * 还是预览 API，直接 new 出来写会编译失败（「Linker 是预览 API」）。反射绕过编译期检查、
 * 运行时跑在 JDK 25 上就是正式 API，因此<b>不需要改任何构建参数</b>。
 *
 * <p>任何一环不成立（非 Windows / 找不到窗口 / 不是本进程的窗口 / API 返回 0 / FFM 不可用）都
 * 返回 false 且不抛异常，调用方保持 JavaFX 那套图标，绝不阻断启动。
 */
public final class WindowIconNative {

    /** WM_SETICON。 */
    private static final int WM_SETICON = 0x0080;
    /** WM_SETICON 的 wParam：0 = 小图标（缩略图标题栏 / Alt+Tab 小图），1 = 大图标（任务栏按钮 / Alt+Tab）。 */
    private static final long ICON_SMALL = 0L;
    private static final long ICON_BIG = 1L;
    /** 图标资源版本：Vista 起才支持 PNG 压缩帧，必须给 0x00030000。 */
    private static final int ICON_RES_VERSION = 0x00030000;

    private WindowIconNative() {
        // 工具类
    }

    /**
     * 给标题为 {@code windowTitle} 的<b>本进程</b>顶层窗口挂上大尺寸图标。
     *
     * @param windowTitle 窗口标题（必须与 {@code Stage.getTitle()} 完全一致，按 UTF-16 传给 FindWindowW）
     * @param png         图标 PNG 原始字节（正方形、RGBA）
     * @param size        期望的 HICON 边长（像素），系统按它裁/放
     * @return 大图标或小图标至少挂上一个 → true；否则 false（调用方保持原有图标）
     */
    public static boolean setLargeIcon(String windowTitle, byte[] png, int size) {
        if (windowTitle == null || windowTitle.isEmpty() || png == null || png.length == 0 || size <= 0) {
            return false;
        }
        Object arena = null;
        try {
            Ffi ffi = new Ffi();
            arena = ffi.arenaCls.getMethod("ofConfined").invoke(null);
            Object user32 = ffi.lookupCls.getMethod("libraryLookup", String.class, ffi.arenaCls)
                    .invoke(null, "user32", arena);

            MethodHandle findWindow = ffi.bind(user32, "FindWindowW", ffi.layoutLong,
                    ffi.layoutAddr, ffi.layoutAddr);
            MethodHandle getWindowPid = ffi.bind(user32, "GetWindowThreadProcessId", ffi.layoutInt,
                    ffi.layoutLong, ffi.layoutAddr);
            MethodHandle sendMessage = ffi.bind(user32, "SendMessageW", ffi.layoutLong,
                    ffi.layoutLong, ffi.layoutInt, ffi.layoutLong, ffi.layoutLong);
            MethodHandle createIcon = ffi.bind(user32, "CreateIconFromResourceEx", ffi.layoutLong,
                    ffi.layoutAddr, ffi.layoutInt, ffi.layoutInt, ffi.layoutInt,
                    ffi.layoutInt, ffi.layoutInt, ffi.layoutInt);

            // 窗口标题按 UTF-16 传：FindWindowW 是宽字符版，按 UTF-8 塞会永远找不到窗口
            Object titleSeg = ffi.allocate.invoke(arena, (long) (windowTitle.length() + 1) * 2L, 1L);
            ffi.copy.invoke(null, windowTitle.toCharArray(), 0, titleSeg, ffi.layoutChar,
                    0L, windowTitle.length());
            long hwnd = ((Number) findWindow.invokeWithArguments(
                    Arrays.asList(ffi.nullSegment, titleSeg))).longValue();
            if (hwnd == 0L) {
                return false;
            }
            // 只认自己的窗口：标题撞名 / 别的进程的同名窗口一律不碰
            Object pidSeg = ffi.allocate.invoke(arena, 4L, 1L);
            getWindowPid.invokeWithArguments(Arrays.asList(hwnd, pidSeg));
            int pid = (Integer) ffi.getInt.invoke(pidSeg, ffi.layoutInt, 0L);
            if (pid != (int) ProcessHandle.current().pid()) {
                return false;
            }
            // PNG 帧原样交给 CreateIconFromResourceEx（它认 PNG 文件头，直接出 HICON）
            Object buf = ffi.allocate.invoke(arena, (long) png.length, 1L);
            ffi.copy.invoke(null, png, 0, buf, ffi.layoutByte, 0L, png.length);
            long big = ((Number) createIcon.invokeWithArguments(
                    Arrays.asList(buf, png.length, 1, ICON_RES_VERSION, size, size, 0))).longValue();
            long small = ((Number) createIcon.invokeWithArguments(
                    Arrays.asList(buf, png.length, 1, ICON_RES_VERSION, size, size, 0))).longValue();
            if (big == 0L && small == 0L) {
                return false;
            }
            if (big != 0L) {
                sendMessage.invokeWithArguments(Arrays.asList(hwnd, WM_SETICON, ICON_BIG, big));
            }
            if (small != 0L) {
                sendMessage.invokeWithArguments(Arrays.asList(hwnd, WM_SETICON, ICON_SMALL, small));
            }
            return big != 0L || small != 0L;
        } catch (Throwable ex) {
            System.err.println("[app] 窗口大图标挂载失败（保持 JavaFX 图标）: " + ex);
            return false;
        } finally {
            if (arena instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Throwable ignored) {
                    // Arena 关不掉不影响已经挂上的 HICON
                }
            }
        }
    }

    /** 解析好的一套 java.lang.foreign（JDK 22+ 定稿 API）反射句柄，只在启动时用一次，不做缓存。 */
    private static final class Ffi {

        final Class<?> linkerCls;
        final Class<?> optionCls;
        final Class<?> arenaCls;
        final Class<?> descriptorCls;
        final Class<?> valueLayoutCls;
        final Class<?> memoryLayoutCls;
        final Class<?> segmentCls;
        final Class<?> lookupCls;

        final Object linker;
        final Object layoutAddr;
        final Object layoutLong;
        final Object layoutInt;
        final Object layoutChar;
        final Object layoutByte;
        final Object nullSegment;

        final Method allocate;
        final Method copy;
        final Method getInt;

        Ffi() throws Exception {
            linkerCls = Class.forName("java.lang.foreign.Linker");
            optionCls = Class.forName("java.lang.foreign.Linker$Option");
            arenaCls = Class.forName("java.lang.foreign.Arena");
            descriptorCls = Class.forName("java.lang.foreign.FunctionDescriptor");
            valueLayoutCls = Class.forName("java.lang.foreign.ValueLayout");
            memoryLayoutCls = Class.forName("java.lang.foreign.MemoryLayout");
            segmentCls = Class.forName("java.lang.foreign.MemorySegment");
            lookupCls = Class.forName("java.lang.foreign.SymbolLookup");

            linker = linkerCls.getMethod("nativeLinker").invoke(null);
            layoutAddr = valueLayoutCls.getField("ADDRESS").get(null);
            layoutLong = valueLayoutCls.getField("JAVA_LONG").get(null);
            // 注意：MemorySegment.get 的形参类型是接口 ValueLayout$OfInt，而字段里放的是它的实现类
            // （jdk.internal.foreign.layout.ValueLayouts$OfIntImpl），所以得按「字段的声明类型」找方法
            java.lang.reflect.Field intField = valueLayoutCls.getField("JAVA_INT");
            layoutInt = intField.get(null);
            layoutChar = valueLayoutCls.getField("JAVA_CHAR").get(null);
            layoutByte = valueLayoutCls.getField("JAVA_BYTE").get(null);
            nullSegment = segmentCls.getField("NULL").get(null);

            allocate = arenaCls.getMethod("allocate", long.class, long.class);
            copy = segmentCls.getMethod("copy", Object.class, int.class,
                    segmentCls, valueLayoutCls, long.class, int.class);
            getInt = segmentCls.getMethod("get", intField.getType(), long.class);
        }

        /** 绑一个 user32 导出函数：{@code returnLayout (*params)}，返回可直接 invokeWithArguments 的句柄。 */
        MethodHandle bind(Object lookup, String symbol, Object returnLayout, Object... params)
                throws Exception {
            Optional<?> found = (Optional<?>) lookupCls.getMethod("find", String.class)
                    .invoke(lookup, symbol);
            Object fn = found == null ? null : found.orElse(null);
            if (fn == null) {
                throw new IllegalStateException("user32 没有导出函数 " + symbol);
            }
            Object tail = Array.newInstance(memoryLayoutCls, params.length);
            for (int i = 0; i < params.length; i++) {
                Array.set(tail, i, params[i]);
            }
            // FunctionDescriptor.of(MemoryLayout, MemoryLayout...)
            Object descriptor = descriptorCls
                    .getMethod("of", memoryLayoutCls, tail.getClass())
                    .invoke(null, returnLayout, tail);
            Object noOptions = Array.newInstance(optionCls, 0);
            Method downcall = linkerCls.getMethod("downcallHandle",
                    segmentCls, descriptorCls, noOptions.getClass());
            return (MethodHandle) downcall.invoke(linker, fn, descriptor, noOptions);
        }
    }
}
