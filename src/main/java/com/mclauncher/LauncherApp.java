package com.mclauncher;

import com.mclauncher.ui.ShellView;
import javafx.application.Application;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 启动器入口。目前只负责装配窗口外壳，业务逻辑后续接入服务层。 */
public class LauncherApp extends Application {

    /** 版本号。界面状态栏与打包脚本的 APP_VERSION 都以此为准，改版本只改这一处。 */
    public static final String VERSION = "1.8.6";

    /** 构建批次号。用于自动更新判断新旧，用户无需关心。 */
    public static final String BUILD = "1.8.6";

    /** 界面展示版本号：带 v 前缀的完整版本号（如 v1.0.1），窗口标题与状态栏都用它。 */
    public static final String DISPLAY_VERSION = "v" + VERSION;

    /** 0.9.5 r1 指纹：构建门禁扫 runtime/lib/modules 常量池，必须是当版独有的字符串常量，勿改这串字。 */
    public static final String FP_095_R1 = "0.9.5 r1 自动更新";
    static { System.err.println("[app] " + FP_095_R1); }

    /** 0.9.6 r1 指纹：构建门禁扫 runtime/lib/modules 常量池，必须是当版独有的字符串常量，勿改这串字。 */
    public static final String FP_096_R1 = "0.9.6 r1 自动更新";
    static { System.err.println("[app] " + FP_096_R1); }

    /** 0.9.6 r2：自动更新改为「原地覆盖安装 + 重启」，不再新建时间戳目录。 */
    public static final String FP_096_R2 = "0.9.6 r2 覆盖安装";
    static { System.err.println("[app] " + FP_096_R2); }

    /** 0.9.6 r3：内容页工具条统一 + 按钮放大 + logo 加回边框 + 开机自启写真实 Run 键。 */
    public static final String FP_096_R3 = "0.9.6 r3 工具条统一";
    static { System.err.println("[app] " + FP_096_R3); }

    /** 0.9.6 r4：启动页按钮等比回归并右移 + logo 高对比白环 + 皮肤 UV 镜像 + 内容页单例去重 + 模组首屏补刷。 */
    public static final String FP_096_R4 = "0.9.6 r4 五项修复";
    static { System.err.println("[app] " + FP_096_R4); }

    /** 0.9.6 r5：logo 原样回归 0.9.5 原件 + 删除启动页横线 + 按钮按 0.9.5 原件尺寸恢复。勿改这串字。 */
    public static final String FP_096_R5 = "0.9.6 r5 启动页与logo回归0.9.5";
    static { System.err.println("[app] " + FP_096_R5); }

    /** 0.9.6 r6 指纹：开机自启正常显示主窗口 + Run 值自愈。构建门禁扫常量池，勿改这串字。 */
    public static final String FP_096_R6 = "0.9.6 r6 自启正常显示窗口";
    static { System.err.println("[app] " + FP_096_R6); }

    /** 0.9.7 r1 指纹：下拉框回归 0.9.5 原件 + 任务栏与托盘互斥。构建门禁扫常量池，勿改这串字。 */
    public static final String FP_097_R1 = "0.9.7 r1 下拉框回归与托盘任务栏互斥";
    static { System.err.println("[app] " + FP_097_R1); }

    /** 0.9.8 r1 指纹：自动更新修复 + 皮肤 2D 平涂 + 按钮反馈 + 删除后台化。勿改这串字。 */
    public static final String FP_098_R1 = "0.9.8 r1 自动更新修复与皮肤平涂";
    static { System.err.println("[app] " + FP_098_R1); }

    /** 0.9.8 r2 指纹：HMCL 3D 皮肤预览 + 托盘实例复用 + 同批次自动更新。勿改这串字。 */
    public static final String FP_098_R2 = "0.9.8 r2 HMCL皮肤与托盘复用";
    static { System.err.println("[app] " + FP_098_R2); }

    /** 0.9.8 r3 主指纹：构建门禁扫 runtime/lib/modules 常量池，零引用也留在常量池，勿改这串字。 */
    public static final String FP_098_R3 = "0.9.8 r3 托盘常驻与HMCL拖拽皮肤";
    static { System.err.println("[app] " + FP_098_R3); }

    /** 0.9.8 r4 主指纹：皮肤拖拽完全照抄 HMCL（kx/kz 权重 + Z 轴翻滚 + 修饰键单轴）。勿改这串字。 */
    public static final String FP_098_R4 = "0.9.8 r4 全抄HMCL拖拽三轴皮肤";
    static { System.err.println("[app] " + FP_098_R4); }

    /** 0.9.8 r5 主指纹：皮肤几何 / UV / 外层壳整套移植 HMCL。勿改这串字。 */
    public static final String FP_098_R5 = "0.9.8 r5 皮肤几何UV与外壳移植HMCL";
    static { System.err.println("[app] " + FP_098_R5); }

    /** 0.9.8 r6 主指纹：单实例文件锁 + 本地唤醒，托盘图标不再累积。勿改这串字。 */
    public static final String FP_098_R6 = "0.9.8 r6 单实例托盘图标不累积";
    static { System.err.println("[app] " + FP_098_R6); }

    /** 0.9.9 r1 主版本指纹：构建门禁扫 runtime/lib/modules 常量池，零引用也留在常量池，勿改这串字。 */
    public static final String FP_099_R1 = "0.9.9 r1 皮肤坏图不崩溃与光影启动";
    static { System.err.println("[app] " + FP_099_R1); }

    /** 0.9.9 r1 本批修复指纹：皮肤坏图不崩溃 / OptiFine 光影可启动 / 老版本 Java 选对 / 浅色下拉与键盘焦点。勿改这串字。 */
    public static final String FP_099_R1_FIX = "0.9.9 r1 皮肤坏图光影Java选对与浅色下拉焦点";
    static { System.err.println("[app] " + FP_099_R1_FIX); }

    /** 0.9.9 r1 更新链路指纹：点取消真正中断下载与安装、全局安装互斥。勿改这串字。 */
    public static final String FP_099_R1_UPDATE = "0.9.9 r1 更新取消真生效与安装互斥";
    static { System.err.println("[app] " + FP_099_R1_UPDATE); }

    /** 0.9.9 r2 主版本指纹：同版本重发，只升 BUILD，更新下载重试与失败提示。勿改这串字。 */
    public static final String FP_099_R2 = "0.9.9 r2 更新下载重试与失败提示";
    static { System.err.println("[app] " + FP_099_R2); }

    /** 0.9.9 r3 主版本指纹：装完新游戏后新手引导消失。构建门禁扫 class 常量池核验，勿改这串字。 */
    public static final String FP_099_R3 = "0.9.9 r3 装完游戏新手引导消失";
    static { System.err.println("[app] " + FP_099_R3); }

    /**
     * 0.9.9 r4 主版本指纹：修「别人一启动就报 53 个依赖库全没下来 / 下载游戏失败 / 更新不成功」。
     *
     * <p>三件事同源：国内镜像 BMCLAPI 现在对每个文件都回 302 跳去签名直链，而竞速那条
     * 连接是 Redirect.NEVER，302 被判成「这一路失败」，镜像整条路 100% 死；官方
     * libraries.minecraft.net 在国内多半连不上，于是两路全灭，要补的库一个都下不来。
     * 本版让竞速的两路各自跟随重定向，四个下载链路（依赖库 / 资源 / 游戏本体 / 内容文件）
     * 一起恢复；顺带把更新链路的真实失败原因送到界面上，并摘掉整窗阴影与结果网格位图缓存。
     * 构建门禁扫 class 常量池核验，勿改这串字。
     */
    public static final String FP_099_R4 = "0.9.9 r4 镜像302跟随与更新失败原因";
    static { System.err.println("[app] " + FP_099_R4); }

    /** 0.9.9 r5：取消首启自动建离线账号，账号改由用户在「账号」页自行添加。 */
    public static final String FP_099_R5_NO_AUTO_ACCOUNT = "0.9.9 r5 取消首启自动建离线账号";
    static { System.err.println("[app] " + FP_099_R5_NO_AUTO_ACCOUNT); }

    /** 0.9.9 r5：更新生效判定与弹窗去重修复。构建门禁扫常量池，勿改这串字。 */
    public static final String FP_099_R5_UPDATE_STAMP = "0.9.9 r5 更新生效判定与弹窗去重";
    static { System.err.println("[app] " + FP_099_R5_UPDATE_STAMP); }

    /** 0.9.9 r6：游戏启动流畅优化。构建门禁扫常量池，勿改这串字。 */
    public static final String FP_099_R6_LAUNCH = "0.9.9 r6 游戏启动流畅优化";
    static { System.err.println("[app] " + FP_099_R6_LAUNCH); }

    /** 0.9.9 r6：全链路无 bug 确认。构建门禁扫常量池，勿改这串字。 */
    public static final String FP_099_R6_STABLE = "0.9.9 r6 全链路无bug确认";
    static { System.err.println("[app] " + FP_099_R6_STABLE); }

    /** 0.9.9 r11 指纹：更新改两阶段暂存，旧进程不再覆盖被 JVM 锁住的自身文件。勿改这串字。 */
    public static final String FP_099_R11_STAGED_UPDATE = "0.9.9 r11 两阶段更新不再锁死自身文件";
    static { System.err.println("[app] " + FP_099_R11_STAGED_UPDATE); }

    /** r11 滚动条指纹：长列表滚动条恢复可抓握尺寸。勿改这串字。 */
    public static final String FP_099_R11_SCROLLBAR = "0.9.9 r11 长列表滚动条可抓握尺寸";
    static { System.err.println("[app] " + FP_099_R11_SCROLLBAR); }

    /** r12 指纹：详情弹窗滚动条统一加粗（全局 .scroll-bar 规则、浅深一致）。勿改这串字。 */
    public static final String FP_099_R12_SCROLLBAR_ALL = "0.9.9 r12 详情弹窗滚动条统一加粗";
    static { System.err.println("[app] " + FP_099_R12_SCROLLBAR_ALL); }

    /** 0.9.9 r13 主指纹：浮动滚动条 skin（长列表 thumb 不再缩成小点）+ 下载队列重设计。勿改这串字。 */
    public static final String FP_099_R13 = "0.9.9 r13 浮动滚动条与下载队列重设计";
    static { System.err.println("[app] " + FP_099_R13); }

    /** GBL 1.0 正式版指纹：全功能稳定版，含浮动滚动条、下载队列重设计、更新暂存清理。勿改这串字。 */
    public static final String FP_1_0 = "GBL 1.0 正式版";
    static { System.err.println("[app] " + FP_1_0); }

    /** GBL 1.0.1 指纹：修复所有滚动条滑块越界（CSS 按方向设 min + skin 绝对定位）。勿改这串字。 */
    public static final String FP_1_0_1 = "GBL 1.0.1 滚动条越界修复";
    static { System.err.println("[app] " + FP_1_0_1); }

    /** 1.0.2 指纹：修复语义版本被误判补丁号导致自动更新失效。勿改这串字。 */
    public static final String FP_1_0_2 = "GBL 1.0.2 自动更新判断修复";
    static { System.err.println("[app] " + FP_1_0_2); }

    /** 1.0.3 指纹：自绘滚动条皮肤，拖动与定位共用原生同一套公式，不再乱跳。勿改这串字。 */
    public static final String FP_1_0_3 = "GBL 1.0.3 滚动条拖动跟手修复";
    static { System.err.println("[app] " + FP_1_0_3); }

    /** 1.0.4 指纹：隐藏水平滚动条不再绘制灰色横线（自绘皮肤尊重 visible/managed/parent 可见性）。勿改这串字。 */
    public static final String FP_1_0_4 = "GBL 1.0.4 隐藏滚动条横线修复";
    static { System.err.println("[app] " + FP_1_0_4); }

    /** 1.0.5 指纹：单 thumb 无原生残留 + 点击涟漪覆盖全场景 / 关闭即取消。勿改这串字。 */
    public static final String FP_1_0_5 = "GBL 1.0.5 单thumb与涟漪全场景";
    static { System.err.println("[app] " + FP_1_0_5); }

    /** 1.0.6 指纹：涟漪坐标修复（localToParent）+ 开弹窗前清涟漪 + 低配机流畅运行。勿改这串字。 */
    public static final String FP_1_0_6 = "GBL 1.0.6 涟漪坐标与卡顿修复";
    static { System.err.println("[app] " + FP_1_0_6); }

    /** 1.0.7 指纹：按钮特效开关（设置页可关，默认开）。勿改这串字。 */
    public static final String FP_1_0_7 = "GBL 1.0.7 按钮特效开关";
    static { System.err.println("[app] " + FP_1_0_7); }

    /** 1.0.8 指纹：整合包体验修复与导航图标优化。勿改这串字。 */
    public static final String FP_1_0_8 = "GBL 1.0.8 整合包体验与涟漪图标优化";
    static { System.err.println("[app] " + FP_1_0_8); }

    /** 1.0.9 指纹：启动卡死修复、流畅度优化与导航图标描边。勿改这串字。 */
    public static final String FP_1_0_9 = "GBL 1.0.9 启动卡死修复与流畅度图标优化";
    static { System.err.println("[app] " + FP_1_0_9); }

    /** 1.1 指纹：图标照抄参考图与开关 HMCL 平滑滑动动画。勿改这串字。 */
    public static final String FP_1_1 = "GBL 1.1 图标照抄与开关滑动动画";
    static { System.err.println("[app] " + FP_1_1); }

    /** 1.1.1 指纹：启动异常路径 FX 线程违规与看门狗兜底修复。勿改这串字。 */
    public static final String FP_1_1_1 = "GBL 1.1.1 启动校验卡顿修复";
    static { System.err.println("[app] " + FP_1_1_1); }

    /** 1.1.2 指纹：Java 精确匹配自动下载、整合包启停与三导航图标重画。勿改这串字。 */
    public static final String FP_1_1_2 = "GBL 1.1.2 Java匹配下载与整合包启停";
    static { System.err.println("[app] " + FP_1_1_2); }

    /** 1.1.3 指纹：Java 提速、整合包独立与光影封面。勿改这串字。 */
    public static final String FP_1_1_3 = "GBL 1.1.3 Java提速整合包独立与光影封面";
    static { System.err.println("[app] " + FP_1_1_3); }

    /** 1.1.4 指纹：多人联机（HMCL 陶瓦式房间、邀请码、L2 局域网发现）。勿改这串字。 */
    public static final String FP_1_1_4 = "GBL 1.1.4 多人联机陶瓦式房间";
    static { System.err.println("[app] " + FP_1_1_4); }

    /** 1.1.5 指纹：界面收敛与流畅度修复。勿改这串字。 */
    public static final String FP_1_1_5 = "GBL 1.1.5 界面收敛与流畅度修复";
    static { System.err.println("[app] " + FP_1_1_5); }

    /** 1.1.6 指纹：多人联机网络受限文案优化（CGNAT 场景给可操作建议而非致命错误）。勿改这串字。 */
    public static final String FP_1_1_6 = "GBL 1.1.6 多人联机文案优化";
    static { System.err.println("[app] " + FP_1_1_6); }
    /** 1.1.7 指纹：多人联机页 UI 重写（抄 HMCL 风格）+ exceptionType=3 卡死修复。勿改这串字。 */
    public static final String FP_1_1_7 = "GBL 1.1.7 多人联机页 UI 重写与卡顿修复";
    static { System.err.println("[app] " + FP_1_1_7); }
    /** 1.1.8 指纹：多人联机页按 HMCL ComponentList 骨架重写（分组卡/两行体检/结构化身份）。勿改这串字。 */
    public static final String FP_1_1_8 = "GBL 1.1.8 多人联机页 HMCL 风格重写";
    static { System.err.println("[app] " + FP_1_1_8); }
    /**
     * 1.1.9 指纹：多人联机页按 Terracotta 陶瓦联机窗口重写（紫色侧栏 / 毛玻璃大厅卡 /
     * 房主客人两大宽行），并修复 CGNAT、中继、游戏内已开局域网仍误报「异常」的问题。勿改这串字。
     */
    public static final String FP_1_1_9 = "GBL 1.1.9 多人联机页 Terracotta 风格重写与局域网误报修复";
    static { System.err.println("[app] " + FP_1_1_9); }
    /** 1.2 指纹：联机页回归 GBL 风格 + 引擎失联误报修复。勿改这串字。 */
    public static final String FP_1_2 = "GBL 1.2 联机页回归 GBL 风格与引擎失联误报修复";
    static { System.err.println("[app] " + FP_1_2); }
    /**
     * 1.2.1 指纹：联机大厅卡三段紧凑化（空闲/忙/完成互斥切换）+ 八个动作按钮全部接上
     * setOnAction（修复「取消」按钮点了没反应）+ 取消走 resetIdleAsync + 邀请弹窗取代
     * 内联拼房输入 + 内置 Terracotta 引擎二进制（三级解析：内置 → ~/.gbl → 联网兜底）。勿改这串字。
     */
    public static final String FP_1_2_1 = "GBL 1.2.1 联机页紧凑化·取消可用·引擎内置";
    static { System.err.println("[app] " + FP_1_2_1); }
    /**
     * 1.2.2 指纹：恢复「我想当房主 / 我想当客人」两大宽行且常驻可见；删除 license 脚注；
     * 客人入口直接弹邀请码模态（不检查游戏）；两个模态紧凑居中；版本升 1.2.2。勿改这串字。
     */
    public static final String FP_1_2_2 = "GBL 1.2.2 恢复我想当房主客人宽行·删license·修二次启动·模态紧凑";
    static { System.err.println("[app] " + FP_1_2_2); }
    /**
     * 1.2.3 指纹：联机页重设计为「卡顶常驻就绪条 + 两个大宽行」，整行删除玩家身份行，
     * 浅色 / 深色两套主题全部做对，弹窗红字文案对齐参考视频（必填项 / 邀请码错误），
     * 不重新引入任何版权授权说明段落。勿改这串字。
     */
    public static final String FP_1_2_3 = "GBL 1.2.3 联机页重设计·删玩家行·就绪条·双主题弹窗";
    static { System.err.println("[app] " + FP_1_2_3); }
    /**
     * 1.2.4 指纹：短提示统一回窗口左下角；半透明遮罩只盖操作区（顶栏和左侧导航仍可操作）；
     * 房间成功态显示 HMCL 风格玩家列表；关闭/退出房间真正生效；扫描节点提速；涟漪切页清。勿改这串字。
     */
    public static final String FP_1_2_4 = "GBL 1.2.4 提示左下·遮罩仅操作区·玩家列表·关房真生效·扫描提速·涟漪切页清";
    /**
     * 1.2.5 指纹：短提示回右下；涟漪只在联机页内部弹层取消；联机弹窗 GBL 深灰；
     * 紧凑弹窗 + 遮罩铺满操作区 + Forge/NeoForge 跨机下载修复 + 弹层跨页隐藏恢复。
     */
    public static final String FP_1_2_5 =
            "GBL 1.2.5 提示右下·涟漪仅联机内部·深色GBL配色·弹窗紧凑·遮罩铺满·Forge下载修复·弹层跨页恢复";
    /**
     * 1.2.6 指纹：弹窗高度由内容撑开（游戏检查/邀请码不再留大片空白）；
     * 扫描忙态改横向紧凑卡（不再竖向拉满）；弹层跨主菜单恢复换全局登记表（废世代计数）；
     * UI 结构对齐 HMCL、配色仍 GBL。勿改这串字。
     */
    public static final String FP_1_2_6 =
            "GBL 1.2.6 弹窗内容自适应·忙态横向紧凑·弹层全局登记表跨页恢复·HMCL结构GBL配色";
    static { System.err.println("[app] " + FP_1_2_4);
        System.err.println("[app] " + FP_1_2_5);
        System.err.println("[app] " + FP_1_2_6); }

    /**
     * 1.2.7 指纹：启动自动检查更新失败改为右下角非阻断短提示，绝不再弹「这次没更新成功」
     * 模态框；无网络时 GBL 本体功能完全可用，仅联网功能不可用；检查失败静默降级。
     * R126 及更早指纹一条不删，本版独立新增。勿改这串字。
     */
    public static final String FP_1_2_7 =
            "GBL 1.2.7 更新失败不弹框·离线可用·检查静默降级·联网失败不阻断";
    static { System.err.println("[app] " + FP_1_2_7); }

    /**
     * 1.2.8 指纹：开关滑动动画播完再重建；版本行直接显示前置摘要；
     * 自导入皮肤可选宽臂 / 细臂并回写持久化。1.2.7 及更早指纹一条不删。勿改这串字。
     */
    public static final String FP_1_2_8 =
            "GBL 1.2.8 滑动可见·版本前置摘要·自定义皮肤臂宽";
    static { System.err.println("[app] " + FP_1_2_8); }

    /**
     * 1.2.9 指纹：HMCL 式下载确认框，点版本先确认，框内按分区逐条列前置模组；
     * 前置区限高滚动，1 条与 70+ 条都不会拉长列表。历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_2_9 =
            "GBL 1.2.9 HMCL式下载确认框·逐条前置清单·限高不拉长";
    static { System.err.println("[app] " + FP_1_2_9); }

    /**
     * 1.3.0 指纹：前置卡「查看」跳模组页并关掉下载确认框；启动前扫描已装模组的 Java 要求，
     * 与 Minecraft 本身要求取最大值，精确选 Java / 必要时自动下载。历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_0 =
            "GBL 1.3.0 查看跳模组页并关确认框·整合包Java版本自动适配";
    static { System.err.println("[app] " + FP_1_3_0); }

    /**
     * 1.3.1 指纹：细臂预览修复 / 动画流畅化 / 窗口自适应 / 联机皮肤头像 / 界面精简。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_1 =
            "GBL 1.3.1 细臂预览修复·动画流畅化·窗口自适应·联机皮肤头像·界面精简";
    static { System.err.println("[app] " + FP_1_3_1); }

    /**
     * 1.3.2 指纹：撤销 1.3.1 新增的装饰动画（涟漪回 420ms、切页回淡入、去掉 hover 放大），
     * 1.3.1 的其它修复全部保留；源码从本版起同步发到 Gitee / GitHub，仓库不含密钥与 HMCL 源码。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_2 =
            "GBL 1.3.2 恢复原版动画·源码双仓库发布·密钥不入仓";
    static { System.err.println("[app] " + FP_1_3_2); }

    /**
     * 1.3.3 指纹：设置页「外观」自定义主题（壁纸 / 文字颜色 / 主题色 / 自绘调色盘），
     * 以及宝可梦整合包那种「找不到精确 Java、自动下载又失败」的场景改用本机更高的 Java 启动。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_3 =
            "GBL 1.3.3 自定义主题·Java下载失败兜底·源码双仓";
    static { System.err.println("[app] " + FP_1_3_3); }

    /**
     * 1.3.4 指纹：修两个真实 Bug —— 自定义壁纸第二次换图不生效（fixed 文件名覆盖写导致
     * 路径不变、被运行时误判成同一张而跳过重新解码），色环外圈被 196x196 方形画布
     * 上下左右裁成直边（描边外缘 104 > 画布半宽 98）。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_4 =
            "GBL 1.3.4 壁纸换图修复·色环完整圆";
    static { System.err.println("[app] " + FP_1_3_4); }

    /**
     * 1.3.5 指纹：三处改动 —— 壁纸回原图（撤掉盖住整图的蒙版，不加滤镜，可读性靠
     * 面板半透明底 + 文字极淡描边）；WebP / TIFF 真支持（JavaFX 21 两种都不认，
     * 解码改走 ThemeRuntime.decodeWallpaperFile → ImageIO）；主题下拉回 3 项、
     * 壁纸独立成「自定义壁纸」一行。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_5 =
            "GBL 1.3.5 壁纸原图·WebP/TIFF支持·主题壁纸拆分";
    static { System.err.println("[app] " + FP_1_3_5); }

    /**
     * 1.3.6 指纹：四处改动 —— 主题下拉四选一（跟随系统 / 浅色 / 深色 / 自定义），
     * 前三个是预设（壁纸强制关闭、主色回出厂绿、色环锁定），只有自定义放开；
     * 启动页撤掉压在壁纸上的整块半透明底（不再像盖了层布），可读性改由底部玻璃操作条承担；
     * 下载页版本行补实底（不再透出壁纸）；色环换圆角方块 + 发丝边 + 实心标记。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_6 =
            "GBL 1.3.6 四项主题预设锁定·启动页去盖布·版本行实底·色环美化";
    static { System.err.println("[app] " + FP_1_3_6); }

    /**
     * 1.3.7 指纹：四处改动 —— 主题回到三项（跟随系统 / 浅色 / 深色），壁纸与文字颜色、
     * 主题色搬进独立的「个性化」分组，三种模式下都能改，切换深浅不再清掉壁纸与自定义颜色；
     * 壁纸模式下的顶栏 / 侧栏 / 状态栏 / 底部操作条换成多层液态玻璃（高光 + 半透明底 + 发丝边 + 柔和阴影）；
     * 调色盘中间的方形取色区改成圆形，命中按分区锁定，拖到边缘不再误触色环；官网整站重做为单页毛玻璃。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_7 =
            "GBL 1.3.7 主题与个性化解耦·液态玻璃·圆形色盘·官网重做";
    static { System.err.println("[app] " + FP_1_3_7); }

    /**
     * 1.3.8 指纹：三处改动 ——
     * ① 壁纸层真的渲染到窗口上（1.3.3 起 .frame 的实色底一直把壁纸层盖在下面，
     *    状态全对但屏幕上是纯色 #f5f7fa，这就是用户说的「自定义壁纸开启了没用」）；
     * ② 壁纸模式下顶栏 / 状态栏 / 侧栏 / 底部操作条做成更通透、更有厚度的液态玻璃
     *    （四色标高光渐变 + 1px 非对称发丝边 + 更明显的柔和外阴影，深浅各一套）；
     * ③ 游戏启动器挑 Java 的口径改成「最接近所需主版本」并给整合包加主版本上限
     *    （1.3.3 的"挑最高主版本"会让 1.20.1 Fabric 整合包拿到 JDK 27 而 Mixin 崩溃）。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_8 =
            "GBL 1.3.8 壁纸渲染修复·液态玻璃加厚·整合包Java主版本上限";
    static { System.err.println("[app] " + FP_1_3_8); }

    /**
     * 1.3.9 指纹：启动过程中自动选择并补齐 Java —— 本机缺某个主版本时走国内镜像下载，
     * 补齐后直接用它接着启动；补不到仍按 1.3.8 的「最接近 + 整合包主版本上限 + 明确文案」
     * 拦下来，绝不拿版本过高的 Java 硬跑整合包。独立真实字符串常量（进 class 常量池），
     * 历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_3_9 =
            "GBL 1.3.9 启动过程自动补 Java·镜像优先·整合包免手动装";
    static { System.err.println("[app] " + FP_1_3_9); }

    /**
     * 1.4 指纹：下载确认框在取消与安装之间加「自动安装前置模组」——点一下把必装和选装前置
     * 全部自动装上并直接开装主内容；游戏管理页把模组 / 整合包 / 资源包 / 光影 / 世界拆成
     * 五个独立页面。独立真实字符串常量（进 class 常量池），历史指纹一条不删。勿改这串字。
     */
    public static final String FP_1_4 =
            "GBL 1.4 前置一键装·内容分五页·一步到位自动装";
    static { System.err.println("[app] " + FP_1_4); }

    /**
     * 1.4.1 指纹：内容子页与弹层开/关时立即停涟漪（父级页保留）；自动装前置改为
     * 按当前游戏真实加载器匹配、已装前置直接跳过；涟漪改 transform + 缓存走 60fps；
     * 长内容页滚动改视口懒挂载 + 卡片级缓存。独立真实字符串常量（进 class 常量池），
     * 历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_4_1 =
            "GBL 1.4.1 子页关特效·前置按加载器匹配·60帧顺滑";
    static { System.err.println("[app] " + FP_1_4_1); }

    /**
     * 1.4.2 指纹：五类内容详情弹窗简介末尾内联「简介翻译」入口，TextFlow 末位子节点随文字
     * 换行同步；无密钥公开接口后台翻译、术语保真、切回原文零网络；失败回原文不丢简介。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_4_2 =
            "GBL 1.4.2 简介末尾内联翻译·术语保真·失败回原文";
    static { System.err.println("[app] " + FP_1_4_2); }

    /**
     * 1.4.3 指纹：翻译提速（端点主备反转 + 块间并行 + 三层预算）、免代理直连、
     * 全语种自动识别译中、术语与中文标点保真。独立真实字符串常量（进 class 常量池），
     * 历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_4_3 =
            "GBL 1.4.3 直连秒翻·全语种自动识·术语保真";
    static { System.err.println("[app] " + FP_1_4_3); }

    /**
     * 1.4.4 指纹：MyMemory 同一语言对错误（源=目标）不再误报「免费额度用完」，
     * 按 responseDetails 区分额度/同语言/其它错误，中英混排里中文块原样保留、英文照译。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_4_4 =
            "GBL 1.4.4 同语言不误报额度·中英混排照译";
    static { System.err.println("[app] " + FP_1_4_4); }

    /**
     * 1.4.5 指纹：启动准备失败说人话 + 游戏内存自动分配。独立真实字符串常量
     * （进 class 常量池），历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_4_5 =
            "GBL 1.4.5 启动说人话·内存自动分配";
    static { System.err.println("[app] " + FP_1_4_5); }

    /**
     * 1.4.6 指纹：离线账号皮肤自己可见（含联机不掉）+ 外置皮肤站同名角色入口与说明。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_4_6 =
            "GBL 1.4.6 离线皮肤联机可见·外置站同名角色";
    static { System.err.println("[app] " + FP_1_4_6); }

    /**
     * 1.4.7 指纹：自有加载界面（六场景统一入口）+ 全头像 3D + 所有新动画低配降级。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_4_7 =
            "GBL 1.4.7 自有加载界面·全头像3D·低配降级";
    static { System.err.println("[app] " + FP_1_4_7); }

    /**
     * 1.4.8 指纹：细臂预览对齐 HMCL + 头像回退 2D + 加载动画撤除。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。
     */
    public static final String FP_1_4_8 =
            "GBL 1.4.8 细臂预览对齐HMCL·头像回退2D·加载动画撤除";
    static { System.err.println("[app] " + FP_1_4_8); }

    /**
     * 1.4.9 指纹：启动弹窗还原（回到 1.4.5 那张「正在启动 XX」卡）+ 下载断点续传 + 实时速度与剩余时间。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_4_9 =
            "GBL 1.4.9 启动弹窗还原·下载断点续传与实时速度";
    static { System.err.println("[app] " + FP_1_4_9); }

    /**
     * 1.5 指纹：账号卡回旧版（头像居左、名字在头像下方、卡片加宽）+ 头像立体感（HMCL 那种
     * 2D 贴图画出的明暗，不是 SubScene 重度 3D）+ 下载列表 HMCL 化（单行条目 / 细分隔线，
     * 保留原来的「下载」按钮）+ 开关与单选的 HMCL 动画 + 更新源走 Gitee。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_5 =
            "GBL 1.5 账号卡回旧版·头像立体感·下载列表HMCL化·开关HMCL动画·更新走Gitee";
    static { System.err.println("[app] " + FP_1_5); }

    /** 1.5.1 指纹：头像回退纯 2D 正脸 + 细臂三角缺口修复 + 涟漪 60 帧不加速 + 选择用圆形开关用药丸。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_5_1 =
            "GBL 1.5.1 头像回退2D·细臂缺口修复·涟漪60帧·选择圆形开关药丸";
    static { System.err.println("[app] " + FP_1_5_1); }

    /** 1.5.2 指纹：下载页删圆点·游戏列表账号圆形带动画·显示全部回胶囊·动画还原1.5。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_5_2 =
            "GBL 1.5.2 下载页删圆点·游戏列表账号圆形带动画·显示全部回胶囊·动画还原1.5";
    static { System.err.println("[app] " + FP_1_5_2); }

    /** 1.5.3 指纹：圆形按钮动画对齐 1.5 慢速 60 帧（22/环 8/点 4.5）· 游戏列表去涟漪。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_5_3 = "GBL 1.5.3 圆形按钮动画对齐1.5慢速60帧·游戏列表去涟漪";
    static { System.err.println("[app] " + FP_1_5_3); }

    /** 1.5.4 指纹：自动装缺失前置 · 本体一并安装 · GBL 启动动画。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_5_4 =
            "GBL 1.5.4 自动装缺失前置·本体一并安装·GBL启动动画";
    static { System.err.println("[app] " + FP_1_5_4); }

    /** 1.5.5 指纹：启动动画开场即播 · 不被「减少动效」吞掉 · 60 帧。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_5_5 = "GBL 1.5.5 启动动画开场即播·不被减少动效吞掉·60帧";
    static { System.err.println("[app] " + FP_1_5_5); }

    /** 1.5.6 指纹：GblTurbo 高速补全·大文件 8 段·必备优先放行·128+ 并发。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_5_6 = "GBL 1.5.6 GblTurbo高速补全·大文件8段·必备优先放行·128+并发";
    static { System.err.println("[app] " + FP_1_5_6); }

    /** 1.5.7 指纹：单层连接闸门（分段与整文件共用同一个名额池）· 哈希后置 · 乱序下载 · 峰值 256。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_5_7 = "GBL 1.5.7 GblTurbo单层连接闸门·哈希后置·乱序下载·峰值256";
    static { System.err.println("[app] " + FP_1_5_7); }

    /** 1.5.8 指纹：启动游戏不再播开场 · 26.4 起不锁图形后端 · 必备优先默认关。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_5_8 = "GBL 1.5.8 启动游戏不再播开场·26.4起不锁图形后端·必备优先默认关";
    static { System.err.println("[app] " + FP_1_5_8); }

    /** 1.5.9 指纹：必备资源反向定义（只推音效）· 闸门独立成类 + 17 条单测 · 分段规划抽成纯函数。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_5_9 = "GBL 1.5.9 必备反向定义只推音效·26.4首次安装7.3秒·闸门独立单测17条";
    static { System.err.println("[app] " + FP_1_5_9); }

    /** 1.6：GblTurbo 四项 turbo 收口——段级续传、校验台账零 sha1 启动、音效闸门、core 目录收拢。 */
    public static final String FP_1_6 = "GBL 1.6 段级续传·校验台账零sha1启动·音效闸门·core目录收拢·下载即启动核心";
    static { System.err.println("[app] " + FP_1_6); }

    /** 1.6.1：分段数改由实测吞吐自适应决定（≥10/≥15/≥20 MB/s 对应 2/4/8 段，滞回 0.8 下沿、禁止跳档）。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_6_1 = "GBL 1.6.1 自适应分段实测证伪改出厂恒单流·GBL_TURBO_ASSET_ADAPTIVE可开·滞回0.8禁跳档";
    static { System.err.println("[app] " + FP_1_6_1); }

    /** 1.6.2：整体改用 GNU GPL v3.0（含 HMCL 移植代码的合规处置）+ 包内随附全部许可证全文。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_6_2 = "GBL 1.6.2 整体GPLv3·包内licenses全文·HMCL移植声明·出厂恒单流";
    static { System.err.println("[app] " + FP_1_6_2); }

    /** 1.6.3：修复「增量包带 licenses/ 后自动更新全线装不上」——安装器的已知根目录加上 licenses，
     * 混写闸门不再把随附许可证当成 GBL/GBL 影子前缀；本机判据同时提成可打靶的纯函数。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_6_3 = "GBL 1.6.3 增量包licenses认作安装根·混写闸门不再误杀·更新判据可打靶";
    static { System.err.println("[app] " + FP_1_6_3); }

    public static final String FP_1_6_4 = "GBL 1.6.4 安装弹窗双按钮·只装本体不装前置·前置按被装对象加载器·启动动画不闪原界面";
    static { System.err.println("[app] " + FP_1_6_4); }

    public static final String FP_1_6_5 = "GBL 1.6.5 限速并发一步收敛32·段残渣按树回收·软404按字节sha判定";
    static { System.err.println("[app] " + FP_1_6_5); }

    /** 1.6.6：联机玩家列表改读引擎 /state.profiles 全量成员（房主/自己/成员+头像+行卡 UI），
     * 修掉房主退房按钮置忙后不复位、「退一次之后再开房退不了」的问题。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_6_6 = "GBL 1.6.6 玩家列表读profiles全员·房主关房可复点·列表行卡头像24";
    static { System.err.println("[app] " + FP_1_6_6); }

    /** 1.6.7：拖拽导入——把模组/整合包/资源包/光影/世界的压缩包或文件夹直接拖到游戏管理对应管理页，
     * 拖入窗口内显示提示叠加层（松开即添加），松手消失并落地导入。独立真实字符串常量（进 class 常量池），
     * 历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_6_7 = "GBL 1.6.7 拖拽导入模组整合包资源包光影世界·拖入提示叠加层·松手即消失";
    static { System.err.println("[app] " + FP_1_6_7); }

    /** 1.6.8：拖放只在游戏管理五个对应页面生效（其它界面无效）；拖入提示入场动画一次拖放只播一次，不闪。 */
    public static final String FP_1_6_8 = "GBL 1.6.8 拖放只在五个管理页生效·拖入提示动画只播一次·其它界面无效";
    static { System.err.println("[app] " + FP_1_6_8); }

    /** 1.6.9：垃圾网韧性下载——补依赖 / 下游戏 / 模组 / 整合包 / 资源包 / 光影 / 世界全链路
     *  加长重试与指数退避、断点保留自动续传、永久 4xx 快速换源（参考 HMCL FetchTask 5 次重试 +
     *  候选源回退 + 断点续传思路）。独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_6_9 = "GBL 1.6.9 垃圾网韧性下载·补依赖·下游戏·模组整合包资源包光影世界";
    static { System.err.println("[app] " + FP_1_6_9); }

    /** 1.7：下载中心 2.0（全局队列 / 暂停继续重试 / 限速 / HTTP·SOCKS5 代理与网络诊断 / 镜像测速 / 残段清理）
     *  + 内容更新与冲突检测（已装模组检查更新 / 一键更新与回滚 / 安装前预览）。独立真实字符串常量，勿改。 */
    public static final String FP_1_7 = "GBL 1.7 下载中心2.0·暂停继续重试限速代理诊断·内容更新冲突检测";
    static { System.err.println("[app] " + FP_1_7); }
    /** 1.7.1：去掉「内容更新与冲突检测」页，保留下载中心 2.0（全局队列 / 暂停继续重试 / 限速 / HTTP·SOCKS5 代理与网络诊断 / 镜像测速 / 残段清理）。独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_7_1 = "GBL 1.7.1 下载中心2.0·暂停继续重试限速代理诊断";
    static { System.err.println("[app] " + FP_1_7_1); }
    /** 1.7.2：全部动画 60 帧——脉冲对齐起播（布局后脉冲监听 + 请求下一拍）+ 预热帧，参照 HMCL TransitionPane；所有动画时长与缓动常量一字未改。独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_7_2 = "GBL 1.7.2 全部动画60帧·脉冲对齐起播不改速度";
    static { System.err.println("[app] " + FP_1_7_2); }
    /** 1.7.3：启动游戏时自动切换为高性能 GPU（仅限 GPU / 独显）偏好，退出游戏后自动恢复原值，无独显不切，设置里可关；参考 HMCL highPerformance。独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_7_3 = "GBL 1.7.3 启动游戏自动切仅限GPU·退出恢复原值·设置可关";
    static { System.err.println("[app] " + FP_1_7_3); }
    /** 1.7.4：左侧功能栏改成参考 Axolotl 的窄图标栏（选中实心主题绿圆角方块、栏边缘柔和阴影）+ 启动页改版（卡片主视觉 / 状态眉标 / 主题绿徽标 / 快捷入口卡）。独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_7_4 = "GBL 1.7.4 左侧图标栏实心主题绿·边缘阴影·启动页改版";
    static { System.err.println("[app] " + FP_1_7_4); }
    /** 1.7.5：主题色对齐所选色（出厂绿锚点映射，选中块/徽标/阴影同色）+ 调色盘去涟漪（色环/预设/HEX 零涟漪，左侧功能栏改专属轻弹动效不受「按钮特效」开关影响）+ 拖动色环只做本地预览、松手才落一次主题 + 全页面启动预热，消除首开页面卡顿。独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_7_5 = "GBL 1.7.5 主题色对齐所选·调色盘去涟漪·导航轻弹·全页预热";
    static { System.err.println("[app] " + FP_1_7_5); }
    /** 1.7.6：下载中心照 Axolotl 改版（正在进行/历史记录双页签、搜索筛选、提示卡、任务卡与历史卡）；
     *  左侧功能栏选中块改成录屏同款「液态拉伸形变」（圆→胶囊→收拢成圆），60 帧。 */
    public static final String FP_1_7_6 = "GBL 1.7.6 下载中心改版·左侧导航液态选中块";
    static { System.err.println("[app] " + FP_1_7_6); }
    /** 1.7.7：左侧功能栏按钮特效升到真 60 帧（统一 AnimationTimer 每帧一次推进：液态胶囊果冻收拢 +
     *  图标白色放大弹跳落位 + 白环爆闪 + 悬停光环缩放淡入）；深色分段控件对齐浅色（选中=同一颗主题色）；
     *  下载中心两个下拉框回归 GBL 既有 .setting-select 风格。独立真实字符串常量（进 class 常量池），
     *  历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_7_7 = "GBL 1.7.7 功能栏图标60帧动效·深色分段对齐浅色·下拉回归setting-select";
    static { System.err.println("[app] " + FP_1_7_7); }
    /** 1.7.8：左侧功能栏动画照 HMCL 对齐（时钟首帧定 t0、切页后起跑、动效期整页位图缓存、悬停光环缓存）；
     *  深色分段 / 新建下载 / 行内小按钮修复被 .dark .button 覆盖的胶囊圆角；新建下载分类菜单回归 GBL 菜单风格。
     *  独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。 */
    public static final String FP_1_7_8 = "GBL 1.7.8 功能栏AnimationTimer对齐HMCL·深色胶囊修复·新建下载菜单重做";
    static { System.err.println("[app] " + FP_1_7_8); }
    /** 1.7.9 新增：全色域调色盘·弹层深浅适配·出厂绿回正 */
    public static final String FP_1_7_9 = "GBL 1.7.9 全色域调色盘·弹层深浅适配·出厂绿回正";
    static { System.err.println("[app] " + FP_1_7_9); }

    /** 1.8 新增：房间票券联机页·胶囊动画不掉帧·JavaFX25·整包百兆内 */
    public static final String FP_1_8 = "GBL 1.8 房间票券联机页·胶囊动画不掉帧·JavaFX25·整包百兆内";
    static { System.err.println("[app] " + FP_1_8); }

    /** 1.8.1 指纹：实例隔离策略·按钮涟漪全取消·胶囊分段控件拉伸动画·自动选择下载源·托盘图标 64 · 托盘 64 图标 */
    public static final String FP_1_8_1 = "GBL 1.8.1 实例隔离三档·涟漪全取消·胶囊分段拉伸动画·自动选择下载源·托盘图标64";
    static { System.err.println("[app] " + FP_1_8_1); }

    /** 1.8.2 新增：实例隔离存量生效·旧数据迁移·托盘按 DPI 清晰·菜单跟随指针·隔离改下拉·窗口图标清晰 */
    public static final String FP_1_8_2 = "GBL 1.8.2 实例隔离存量生效·旧数据迁移·托盘按DPI清晰·菜单跟随指针·隔离改下拉·窗口图标清晰";
    static { System.err.println("[app] " + FP_1_8_2); }

    /** 1.8.3 指纹：实例隔离三档实时生效（照 HMCL 运行目录口径）＋窗口 / 任务栏图标全档高清。 */
    public static final String FP_1_8_3 = "GBL 1.8.3 实例隔离实时生效·图标全尺寸高清";
    static { System.err.println("[app] " + FP_1_8_3); }

    /** 1.8.4 指纹：独显开关双向生效（关＝撤掉高性能偏好）＋版本隔离照 HMCL 每实例覆盖项落盘。 */
    public static final String FP_1_8_4 = "GBL 1.8.4 独显开关双向生效·版本隔离照HMCL每实例覆盖";
    static { System.err.println("[app] " + FP_1_8_4); }

    /** 1.8.5 指纹：删单实例版本隔离开关（游戏管理页卡片与每实例覆盖文件全部移除），三档全局唯一真源即时生效。 */
    public static final String FP_1_8_5 = "GBL 1.8.5 删单实例版本隔离开关三档全局唯一真源即时生效";
    static { System.err.println("[app] " + FP_1_8_5); }

    /**
     * 1.8.6 指纹：升 JavaFX 27 + 原生扩展窗口（StageStyle.EXTENDED + HeaderBar），
     * 大窗口 / 最大化动画不再成片掉帧；不支持扩展窗口的系统自动回退透明圆角窗。
     * 独立真实字符串常量（进 class 常量池），历史指纹一条不删不改。勿改这串字。
     */
    public static final String FP_1_8_6 = "GBL 1.8.6 JavaFX27原生扩展窗口大窗口动画不掉帧";
    static { System.err.println("[app] " + FP_1_8_6); }

    private static final double MIN_WIDTH = 680;
    private static final double MIN_HEIGHT = 460;

    /** 主窗口 Stage：静默启动时先收好，供托盘唤回主窗口复用。 */
    private static Stage primaryStage;
    /** 主窗口是否已初始化过：防止重复点托盘时反复跑代理探测 / 建场景等重活。 */
    private static boolean uiInitialized = false;

    @Override
    public void start(Stage stage) {
        // 0.9.6 r3：先把传入的 Stage 收好，供托盘唤回主窗口复用。
        primaryStage = stage;

        // ★1.6：把随包大件收拢到 GBL/core/（engines、jre）。migrateAsync 只在守护线程里跑，
        // 不 join、不抛异常、失败只记状态，读取侧有老路径兜底——主线程一行调用后立刻往下走。
        // app/runtime 由 jpackage 的 exe 写死，代码层挪不动（见 CoreLayout 类注释）。
        CoreLayout.migrateAsync();

        // 0.9.9 r11：独立安装脚本写下的结果标记，下一次启动时显示（失败时可见，不再静默）。
        javafx.application.Platform.runLater(LauncherApp::showDeferredUpdateResult);

        // 0.9.6 r6 A3：启动即自愈旧版开机自启 Run 值（仅当值含 --silent 才重写，幂等）。
        BootAutostart.refreshIfStale();

        boolean silent = getParameters().getRaw().contains("--silent");
        if (silent) {
            // 0.9.8 r6：开机自启（--silent）照常显示主窗口、占用任务栏；这条启动路径不主动
            // 创建托盘图标。0.9.8 r3 起图标一旦创建就常驻，窗口可见时也不摘除，只有
            // 「关闭到托盘」那一下会 ensureIcon，真退出才 dispose（见 ShellView.closeWindow）。
            System.err.println("[app] 开机自启（--silent）：显示主窗口并占用任务栏，不挂托盘");
            // 关掉「最后一个窗口关闭就退出」：支持「关闭到托盘」，窗口 hide 后进程仍常驻托盘。
            // 本类在 com.mclauncher 包内，Platform 必须写全限定 javafx.application.Platform，
            // 裸写会被解析成 com.mclauncher.Platform 导致编译失败。
            javafx.application.Platform.setImplicitExit(false);
            initAndShowStage(primaryStage, false);
            return;
        }

        // 正常启动：同样关掉 implicitExit，保证「关闭到托盘」与托盘菜单弹出/收起都不会误退出进程。
        javafx.application.Platform.setImplicitExit(false);
        ShellView opened = initAndShowStage(primaryStage, true);
        // 1.6.4：开场层已经在 show() 之前挂好了，这里只负责「首屏稳 160ms 之后起表」。
        if (opened != null) opened.startOpeningSplash();
    }

    /**
     * 1.2.7：读独立安装脚本留下的结果标记，失败时只弹右下角非阻断短提示。
     *
     * <p>旧版用 {@code Alert.showAndWait()} 原生模态框，和自绘更新框叠加、会锁住整个窗口，
     * 是用户「卡住」的另一来源。现在绝不弹任何原生框；标记读后照旧改名留档
     * （单文件 move，不删除任何东西，符合零删除铁律）。
     */
    private static void showDeferredUpdateResult() {
        try {
            Path p = Platform.appDir().resolve("app").resolve("gbl-update-result.txt");
            if (!Files.isRegularFile(p)) {
                return;
            }
            String text = Files.readString(p, StandardCharsets.UTF_8).trim();
            try {
                Files.move(p, p.resolveSibling("gbl-update-result-read-" + System.nanoTime() + ".txt"));
            } catch (Exception ignore) {
                // 改名失败也无所谓：标记极小，下次启动最多再提示一次，不影响启动
            }
            if (!text.startsWith("FAIL")) {
                return;
            }
            String reason = text.length() > 4 ? text.substring(4).trim() : "";
            // 1.2.7：技术原因（连不上服务器 / TLS handshake…）只写日志，不堆给用户。
            System.err.println("[update] 上次安装结果标记: " + reason);
            ShellView.toastGlobal("上次自动更新未完成，已跳过；可在设置中检查更新");
        } catch (Exception ignore) {
            // 结果提示是辅助信息，绝不能因为它影响启动
        }
    }

    /**
     * 装配并显示主窗口：代理探测 / 索引回填 / 场景 / 自动更新检查都在这里。
     * 正常启动与静默启动共用这一条路径，避免逻辑分叉；成功后才把 uiInitialized 置位（C5 懒建失败可重试）。
     *
     * @param withOpeningSplash 是否播「打开启动器」开场。静默启动（--silent）传 false：
     *                          开机自启不该先给用户看 1.2 秒动画，那条路径也不调任何新方法。
     */
    private static ShellView initAndShowStage(Stage stage, boolean withOpeningSplash) {
        // 出海域名（Modrinth / CurseForge / GitHub / 各 maven）在后台先测一次线路：
        // 本机实测 cdn.modrinth.com 直连 13.6 KB/s、走 Clash 混合口 2.06 MB/s，差 150 倍。
        // 只影响这些域名，微软登录 / Mojang / BMCLAPI 仍按原样直连。
        ProxyRoute.prefetch();

        // 0.9.1 r3：老版本装的模组索引没有 requiresTitles 字段，报「缺前置」时只会显示
        // 一串 Modrinth 项目 ID（如 AANobbMI）。后台 best-effort 反查真名并回写，
        // 不阻塞窗口、失败静默；离线内置映射负责「立刻可见」，这里负责补齐长尾。
        ModIndex.backfillTitlesAsync();

        // 0.9.9 r5：不再首启自动建离线账号，账号一律由用户在「账号」页自行添加。

        // 自绘标题栏：最小化 / 最大化 / 关闭都在 UI 里实现（ShellView），不用系统窗口装饰。
        // 必须用 TRANSPARENT 而不是 UNDECORATED：UNDECORATED 的官方定义就是「solid white background」，
        // 窗口四角那块底色是白的，圆角外一圈就会露出白边（这也是自绘窗口最常见的假圆角）。
        // TRANSPARENT 才是真透明窗口，配合 scene.setFill(TRANSPARENT) 四角直接透桌面，外轮廓才真是圆弧。
        //
        // ★1.8.6：上面这套「透明圆角窗」是 1.8.5 的口径，也正是大窗口 / 最大化掉帧的根因 ——
        // 透明窗口每帧都要把整窗（含 alpha）合成上屏，成本正比于窗口像素面积（最大化 3200×2000
        // = 640 万像素）。升到 JavaFX 27 后改走「原生扩展窗口优先」：StageStyle.EXTENDED +
        // HeaderBar，窗口变成不透明窗口、走系统渲染快速路径（实测全屏导航动画慢帧 25 → 0），
        // 圆角 / 阴影 / 边框缩放 / 贴工作区交回系统，标题栏仍是 GBL 自绘那一条（ShellView 不变）。
        // 平台不支持扩展窗口（或 -Dgbl.nativeWindow=0 强制关、或读判据出异常）→ 回退 TRANSPARENT，
        // 与 1.8.5 完全一致；判据统一收在 NativeWindow.extendedSupported() 里，任何异常都只回退不抛。
        // initStyle 只能调一次，所以这里先判能力、再单次落定 —— 不做「先 try 再二次 initStyle」
        // 的兜底（二次 initStyle 会把 stage 的 style 再改一遍，风险比收益大）。
        boolean _ext186 = NativeWindow.extendedSupported();
        stage.initStyle(_ext186 ? StageStyle.EXTENDED : StageStyle.TRANSPARENT);
        // C4：系统窗口标题改中文文案（ShellView 自绘标题栏由 w1 改成同款，本文件不碰 ShellView）。
        stage.setTitle("GBL 启动器 " + DISPLAY_VERSION);
        // 1.8.2：窗口 / 任务栏缩略图图标 —— show 之前挂多尺寸高清原帧（正常与 --silent 两条路径都经这里）
        applyWindowIcons(stage);
        ShellView shell = new ShellView();
        stage.setScene(shell.createScene(stage));
        stage.setResizable(true);
        stage.setMinWidth(MIN_WIDTH);
        stage.setMinHeight(MIN_HEIGHT);
        stage.centerOnScreen();
        // 1.6.4：开场层必须在 show() 之前挂进场景——否则第一帧先画出完整主界面，
        // 下一帧才盖上黑底，30fps 录屏里就是「3.13s 完整界面 / 3.17s 变黑」那一闪。
        // 只在正常启动挂：静默启动不给用户看开场。
        if (withOpeningSplash) {
            shell.prepareOpeningSplash();
        }
        stage.show();
        // 1.8.3：JavaFX 在 Windows 上只会给窗口 32x32 的 HICON，而 200% DPI 的任务栏按钮 / 悬停缩略图
        // 要 ~46px，32→46 放大就是用户看到的"图标发糊"。show() 之后再用 user32 WM_SETICON 换成大图标；
        // 任何环节失败都静默跳过（JavaFX 那套图标仍在），绝不影响启动。
        javafx.application.Platform.runLater(() -> applyNativeWindowIcons(stage));
        // 1.4.7：加载层已在 createScene 末尾显示，窗口第一帧就看得见；show 之后投一个 hide，
        // 覆盖 show 前后用户真正看得见的初始化窗口。300ms 最短显示由组件内部兜底，不阻塞 FX 线程。
        javafx.application.Platform.runLater(shell::hideLoading);
        // 0.9.8：万一上次更新其实没覆盖成功，别再让界面默默停在旧版本号。
        checkLastUpdateStamp(stage);
        // C5：窗口显示成功后再置位，避免「先置位后初始化」在懒建失败时把窗口卡死。
        uiInitialized = true;
        // 0.9.6：自动更新总开关关掉就不查；开了才启动后异步查一次更新
        // （发现新版本弹 HMCL 风格对话框；失败 / 无更新静默）。
        if (SettingsStore.get().isAutoUpdate()) {
            UpdateController.startAsyncCheck(shell);
        }
        // 1.3.9：启动后空闲时按需预补已装游戏的 Java（锦上添花，让点启动时通常已就绪）。
        // 真正保证仍在 GameLauncher.prepare 的"启动过程中补"闭环；这里只是提前下好省等待。
        JavaPreparer.prewarmOnce();
        return shell;
    }

    /** 1.8.3：可用的窗口图标档位（升序；256 是母版，放最后）。全部来自 logo_256.png 的高质量下采样。 */
    private static final int[] ICON_SIZES = {16, 20, 24, 32, 40, 48, 64, 96, 128, 256};

    /**
     * 1.8.3：给主窗口挂全套高清窗口图标（标题栏 / 任务栏按钮 / 悬停缩略图）。
     *
     * <p>按 16→256 升序把 classpath 里同尺寸的 logo_N.png 原件位图加进 {@code stage.getIcons()}
     * （256 母版放最后）。实测（200% DPI + JavaFX 25）JavaFX 建窗口 HICON 时只会取列表里最贴近
     * 32px 的那一档：32 这一档在位时它直接用原图，比让 JavaFX 把 256 缩下去更利落
     * （32px HICON 的边缘梯度能量 18.45 vs 17.37）。
     *
     * <p>但 JavaFX 无论给多少档都只建 32x32 的 HICON，而 200% DPI 的任务栏按钮要 ~46px——
     * 32→46 的放大就是"图标糊"的真凶，所以真正补齐靠 {@link #applyNativeWindowIcons(Stage)}
     * 在 show() 之后再挂一个大尺寸 HICON。
     *
     * <p>单张缺失 / 解码失败静默跳过，必须在 {@code stage.show()} 之前调用；已挂过图标时幂等跳过。
     * 包外可见是给 QA 探针复现真实启动路径用的，产品代码只在 {@code createStage()} 里调一次。
     */
    public static void applyWindowIcons(Stage stage) {
        if (stage == null) {
            return;
        }
        try {
            if (!stage.getIcons().isEmpty()) {
                return;
            }
            for (int s : ICON_SIZES) {
                javafx.scene.image.Image img = loadWindowIcon(s);
                if (img != null) {
                    stage.getIcons().add(img);
                }
            }
        } catch (Throwable ignored) {
            // 窗口图标只是锦上添花，任何异常都不该影响启动
        }
    }

    /** 读 classpath 里指定档位的图标；缺失 / 解码失败 / 尺寸对不上 → null（不抛）。 */
    private static javafx.scene.image.Image loadWindowIcon(int size) {
        try (java.io.InputStream in = LauncherApp.class.getResourceAsStream(
                "/com/mclauncher/logo_" + size + ".png")) {
            if (in == null) {
                return null;
            }
            javafx.scene.image.Image img = new javafx.scene.image.Image(in);
            if (img.isError() || (int) img.getWidth() != size || (int) img.getHeight() != size) {
                return null;
            }
            return img;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 读 classpath 里指定档位图标的原始 PNG 字节（给 CreateIconFromResourceEx 用）；读不到 → null。 */
    private static byte[] loadWindowIconBytes(int size) {
        try (java.io.InputStream in = LauncherApp.class.getResourceAsStream(
                "/com/mclauncher/logo_" + size + ".png")) {
            if (in == null) {
                return null;
            }
            byte[] data = in.readAllBytes();
            return data.length == 0 ? null : data;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 当前的系统是不是 Windows（其它平台不碰 user32）。 */
    private static boolean isWindowsHost() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    /**
     * 1.8.3：把窗口图标换成真正的大 HICON——任务栏按钮与悬停缩略图标题栏在 200% DPI 下不再被放大糊掉。
     *
     * <p>为什么非要这么做：JavaFX 25 在 Windows 上建 HICON 固定 32x32（实测 getIcons() 给 1 档还是
     * 10 档、100% 还是 200% DPI，WM_GETICON 拿到的都是 32x32），而 200% DPI 下任务栏按钮图标实测占
     * 46px 物理像素，32→46 只能由系统拉伸 → 必糊。这里用 java.lang.foreign（JDK 25 自带 API，纯 Java、
     * 不引第三方库、不用 JNI）调 user32：{@code CreateIconFromResourceEx} 直接把 classpath 里的 PNG
     * 帧变成大 HICON（PNG 压缩图标帧是 Vista+ 支持的原生格式），再 {@code WM_SETICON} 挂到本进程的
     * 主窗口上。ICON_BIG 与 ICON_SMALL 都给大图：SM_CXSMICON 在 200% DPI 只有 32，而缩略图标题栏
     * 要 ~39~46px，给 32 还是会糊。
     *
     * <p>只在 show() 之后调（JavaFX 是建原生窗口时才写图标，早调会被覆盖）。任何一步失败——非 Windows、
     * 找不到窗口、FFM 不可用、API 返回 0——都静默跳过：JavaFX 那套 32px 图标仍在，不影响启动。
     * 真正的 Win32 调用在 {@link WindowIconNative}（反射调 java.lang.foreign，不依赖构建参数）。
     * 包外可见是给 QA 探针按真实启动路径复现用的。
     */
    public static void applyNativeWindowIcons(Stage stage) {
        try {
            if (stage == null || !isWindowsHost()) {
                return;
            }
            if (tryApplyNativeWindowIcons(stage)) {
                return;
            }
            // 万一 show() 刚返回时窗口还没进 FindWindow 的表：350ms 后重试一次就收手
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(350L);
                } catch (InterruptedException ignored) {
                    return;
                }
                javafx.application.Platform.runLater(() -> {
                    try {
                        tryApplyNativeWindowIcons(stage);
                    } catch (Throwable ignored) {
                        // 重试失败就保持 JavaFX 图标
                    }
                });
            }, "gbl-window-icon");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ignored) {
            // 图标清晰化只是锦上添花
        }
    }

    /**
     * 期望的原生 HICON 边长：按窗口输出缩放取 32*scale（100% → 32，200% → 64），且不小于 48——
     * 任务栏 / 缩略图标题栏要 ~39~46px，小尺寸 HICON 一定会被放大。取「不小于期望的最小可用档位」，
     * 系统只会做缩小（HALFTONE），比放大清晰得多。
     */
    private static int desiredNativeIconSize(Stage stage) {
        double scale = 1.0;
        try {
            scale = stage.getOutputScaleX();
        } catch (Throwable ignored) {
            scale = 1.0;
        }
        int want = (int) Math.round(32.0 * Math.max(1.0, scale));
        want = Math.max(48, want);
        for (int s : ICON_SIZES) {
            if (s >= want) {
                return s;
            }
        }
        return ICON_SIZES[ICON_SIZES.length - 1];
    }

    /**
     * 一次 WM_SETICON 尝试：交给 {@link WindowIconNative}（内部用反射调 java.lang.foreign，
     * 这样 {@code javac --release 21} 也能编过——FFM 在 21 里还是预览 API）。成功返回 true。
     */
    private static boolean tryApplyNativeWindowIcons(Stage stage) {
        try {
            String title = stage.getTitle();
            if (title == null || title.isEmpty()) {
                return false;
            }
            int size = desiredNativeIconSize(stage);
            byte[] png = loadWindowIconBytes(size);
            if (png == null) {
                return false;
            }
            return WindowIconNative.setLargeIcon(title, png, size);
        } catch (Throwable ex) {
            System.err.println("[app] 窗口大图标挂载失败（保持 JavaFX 图标）: " + ex);
            return false;
        }
    }

    /**
     * 0.9.8：读上次自动更新写下的版本标记。
     *
     * <p>老版本最坑的一点不是「更新失败」，而是「下载完、进度走满、也重启了，界面还是旧版本号」，
     * 全程没有一句解释。现在覆盖成功后会把目标版本记下来；若下次启动发现「记下来的版本比
     * 正在跑的还新」，就说明那次覆盖没真正生效，明确告诉用户出了什么事、下一步该做什么。
     */
    private static void checkLastUpdateStamp(Stage owner) {
        Path p;
        try {
            p = com.mclauncher.Platform.appDir().resolve("app").resolve("gbl-last-update.txt");
            if (!Files.isRegularFile(p)) {
                return;
            }
            String raw = Files.readString(p, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                return;
            }
            // 0.9.9 r5：标记升级为「version build」二元组（空格分隔，前 version 后 build），
            // 写侧由更新链路同步改；无空格的是 r4 及之前的老标记，照旧兼容读取。
            int sp = raw.indexOf(' ');
            String stampVersion = sp >= 0 ? raw.substring(0, sp).trim() : raw;
            String stampBuild = sp >= 0 ? raw.substring(sp + 1).trim() : null;  // 可能为空串
            // 目标批次取 build 号与补丁号折成的 build 号两者较大者：任何一个说没装上就告警。
            int byBuild = (stampBuild != null && !stampBuild.isEmpty())
                    ? buildNumber(stampBuild) : 0;
            int patch = patchAfter(stampVersion, VERSION);
            int byPatch = patch >= 0 ? patch + 1 : 0;   // 补丁号 N 对应 build N+1
            int target = Math.max(byBuild, byPatch);
            boolean effective = target > 0
                    ? target <= buildNumber(BUILD)
                    : compareVersion(stampVersion, VERSION) <= 0;  // 两者都解析不出 → 保守清空
            if (effective) {
                // 更新确实生效了。零删除：把标记覆盖写空，不删文件。
                Files.writeString(p, "", StandardCharsets.UTF_8);
                return;
            }
            final String wanted = stampVersion;
            // 1.2.7：同样去掉原生模态 Alert，改右下角非阻断短提示，不阻塞启动。
            System.err.println("[update] 上次更新标记未生效: " + wanted);
            ShellView.toastGlobal("上次自动更新未完成，已跳过；可在设置中检查更新");
        } catch (Exception ex) {
            System.err.println("[update] 读上次更新标记失败（不影响使用）: " + ex);
        }
    }

    /** 按点分段的数字比较版本号；非数字段按 0 处理，绝不因格式怪异抛异常打断启动。 */
    private static int compareVersion(String a, String b) {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int xv = i < x.length ? digits(x[i]) : 0;
            int yv = i < y.length ? digits(y[i]) : 0;
            if (xv != yv) {
                return Integer.compare(xv, yv);
            }
        }
        return 0;
    }

    private static int digits(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            }
        }
        try {
            return sb.length() == 0 ? 0 : Integer.parseInt(sb.toString());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /** "r5" → 5；格式非法或溢出返回 0，绝不因标记格式怪异打断启动。 */
    private static int buildNumber(String b) {
        if (b == null || b.length() < 2 || b.charAt(0) != 'r') {
            return 0;
        }
        String nums = b.substring(1);
        for (int i = 0; i < nums.length(); i++) {
            char c = nums.charAt(i);
            if (c < '0' || c > '9') {
                return 0;
            }
        }
        try {
            return Integer.parseInt(nums);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /**
     * v 必须恰好是 head + "." + 纯数字（如 "0.9.9.3" 相对 "0.9.9"）才返回该补丁号，否则 -1。
     * 用来把老标记里的补丁号折成 build 序号，避免把同版本重发误报成「上次更新没生效」。
     */
    private static int patchAfter(String v, String head) {
        if (v == null || head == null || !v.startsWith(head + ".")) {
            return -1;
        }
        String tail = v.substring(head.length() + 1);
        if (tail.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        try {
            return Integer.parseInt(tail);
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    /**
     * 用户点托盘时唤回主窗口：初始化成功后重复点只把窗口提到前面。
     * 由 javafx.application.Platform.runLater 切回 FX 线程调用。
     */
    public static void showMainWindow() {
        if (uiInitialized) {
            // 四连唤回保持不变：先清掉「收进托盘时顺带标上的最小化」再 show，否则 Windows 上唤不回来。
            primaryStage.setIconified(false);
            primaryStage.show();
            primaryStage.toFront();
            primaryStage.requestFocus();
            // 0.9.8 r3：托盘图标常驻，窗口回到前台也不摘除 —— 图标永不插拔最不容易错乱
            // （微信 / QQ / Discord / Steam 都是这个做法）；removeIcon 现在只收起托盘菜单。
            TraySupport.removeIcon();
            return;
        }
        // C5：懒建失败可重试 —— initAndShowStage 成功后才会把 uiInitialized 置 true，
        // 失败就保持 false，下次点托盘再试，不再「先置位后初始化」把窗口卡死。
        try {
            // 托盘唤回才懒建窗口：与静默路径同款，不播开场（用户是在等窗口出来，不是在看品牌）。
            initAndShowStage(primaryStage, false);
            TraySupport.removeIcon();
        } catch (Throwable ex) {
            uiInitialized = false;
            System.err.println("[app] 懒建主窗口失败，保留可重试: " + ex);
        }
    }

    public static void main(String[] args) {
        // 0.9.8 r6：进程层单实例。第二个 GBL.exe 把「叫出主窗口」转交首实例后直接退出，
        // 绝不建窗口、绝不进 JavaFX、绝不挂托盘图标，通知区就不会越积越多。
        // 自动更新拉起的新进程带 --gbl-restart：旧进程此刻仍持锁，必须跳过「转发后退出」，
        // 改为最多 1 秒重试拿锁，等旧进程退出后由新进程接替成为首实例。
        boolean restart = false;
        for (String arg : args) {
            if (SingleInstance.RESTART_ARG.equals(arg)) {
                restart = true;
                break;
            }
        }
        if (restart) {
            SingleInstance.acquireForRestart();
            launch(args);
            return;
        }
        if (!SingleInstance.acquireOrForward()) {
            return;
        }
        launch(args);
    }
}
