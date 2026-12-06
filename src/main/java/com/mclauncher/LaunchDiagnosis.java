package com.mclauncher;

import java.util.List;
import java.util.Locale;

/**
 * 游戏启动失败时的「人话诊断」。
 *
 * <p>为什么要有这个类：0.9.6 之前用户看到的是一句「游戏异常退出」或者干脆什么也没有，
 * 只能自己去翻控制台几百行英文日志。普通玩家不需要看懂 {@code NoSuchMethodError}，
 * 他需要知道三件事：<b>哪里出错了 / 为什么 / 我下一步该做什么</b>。
 *
 * <p>本类只做「分类 + 写中文说明」这一件事，不碰任何 UI，也不猜没有证据的原因：
 * 全部结论都来自真实退出码与游戏自己打印的日志特征串，认不出来就老实说认不出，
 * 并引导用户去「导出诊断」把日志交出来，绝不编一个像模像样的假原因。
 */
public final class LaunchDiagnosis {

    /** 0.9.7 指纹：启动失败可读诊断。构建门禁扫常量池，勿改这串字。 */
    public static final String FP_097_DIAG = "0.9.7 启动失败可读诊断";

    static {
        System.err.println("[diag] " + FP_097_DIAG);
    }

    /** 诊断结果：一句话标题 + 两三句可操作建议。 */
    public record Report(String title, String advice) {
    }

    private LaunchDiagnosis() {
    }

    /**
     * 归类一次「游戏已经跑起来过、但退出得不对劲」的情况。
     *
     * @param exitCode 进程退出码；拿不到传 {@link Integer#MIN_VALUE}
     * @param tail     控制台最后若干行（顺序为原始输出顺序，尾部是最后打印的）
     * @param gameId   启动的是哪个版本，只用于文案
     */
    public static Report explain(int exitCode, List<String> tail, String gameId) {
        String name = (gameId == null || gameId.isBlank()) ? "这个版本" : "「" + gameId + "」";
        String log = (tail == null) ? "" : String.join("\n", tail).toLowerCase(Locale.ROOT);

        // ① 内存不够：MC 崩溃里最常见的一类，报错原文固定
        if (log.contains("outofmemoryerror") || log.contains("java heap space")
                || log.contains("insufficient memory")) {
            return new Report(name + "因为内存不够被系统结束了",
                    "去「设置 → 游戏内存」把这个值调小一些（比如 2048），"
                            + "或者在游戏里把渲染距离、光影降一档再试。"
                            + "内存不是越大越好：给得比电脑实际可用内存还多，游戏反而更容易被系统杀掉。");
        }

        // ② Java 版本太老：老启动器最常见的新手坑
        if (log.contains("unsupportedclassversionerror")
                || log.contains("has been compiled by a more recent version")) {
            return new Report(name + "需要的 Java 版本比现在用的更新",
                    "这个版本要求更高版本的 Java。去「设置 → 游戏 Java」指定一个新一点的 Java，"
                            + "或者改用下载页里更新的游戏版本。");
        }

        // ③ 模组 / 加载器版本不匹配
        if (log.contains("mod file") && (log.contains("requires") || log.contains("missing"))
                || log.contains("missing or unsupported mandatory dependencies")
                || log.contains("incompatible mod set")
                || log.contains("mod resolution encountered an incompatible mod set")) {
            return new Report(name + "的模组版本对不上",
                    "多半是某个模组分给了别的游戏版本，或者少了它依赖的前置模组。"
                            + "去「模组」页把刚装的模组先关掉几个再启动，能启动就说明是它们其中之一。");
        }

        if (log.contains("nosuchmethoderror") || log.contains("noclassdeffounderror")
                || log.contains("abstractmethoderror")) {
            return new Report(name + "里有个模组和当前版本不兼容",
                    "这类报错几乎都是「模组是给另一个游戏版本编的」。"
                            + "把最近新加的模组停用，或者换回和游戏版本对应的那一版模组。");
        }

        // ④ 显卡 / OpenGL：驱动太旧或核显顶不住
        if (log.contains("pixel format not accelerated")
                || log.contains("failed to create window")
                || log.contains("glfw error")
                || log.contains("opengl")
                || log.contains("unsupported on this platform")) {
            return new Report(name + "打不开游戏窗口（显卡驱动相关）",
                    "先把显卡驱动更新到最新；如果是笔记本双显卡，试着让游戏用独立显卡跑。"
                            + "还不行就在游戏里关掉光影，把图像品质调低。");
        }

        // ⑤ 运行库 / native 文件缺失
        if (log.contains("failed to locate library")
                || log.contains("unsatisfiedlinkerror")
                || log.contains("no lwjgl")
                || log.contains("could not find or load main class")) {
            return new Report(name + "的运行文件不完整",
                    "通常是上次下载中断留下的半套文件。重新下载安装一次这个版本一般就能修好；"
                            + "如果反复出现，点「导出诊断」把日志发出来。");
        }

        // ⑥ 认证 / 网络
        if (log.contains("authentication servers down")
                || log.contains("failed to verify username")
                || log.contains("invalid session")) {
            return new Report(name + "登录验证没通过",
                    "先确认网络能正常打开网页，再检查一下账号是不是掉了。"
                            + "离线账号玩单机不受影响，用离线账号启动即可。");
        }

        // ⑦ 退出码兜底：被系统或安全软件杀掉
        //    -1073741510 是 STATUS_CONTROL_C_EXIT(0xC000013A) 的有符号写法，130 是类 Unix 的 Ctrl+C
        if (exitCode == 130 || exitCode == -1073741510) {
            return new Report(name + "被强制中断了",
                    "一般是关窗口时按了 Ctrl+C，或者任务管理器里结束了它。重新启动一次即可，不用改任何设置。");
        }
        if (exitCode == 1 || exitCode == 255) {
            return new Report(name + "启动过程中报错退出了",
                    "点下面的「导出诊断」会把这次的完整日志打包出来，"
                            + "把它发到反馈里我们就能定位。也可以先试试把刚装的模组 / 光影关掉再启动。");
        }
        if (exitCode == Integer.MIN_VALUE) {
            return new Report(name + "已经退出，但拿不到退出原因",
                    "点「导出诊断」把日志打包出来更方便排查。如果之前玩得好好的，"
                            + "多半是刚装的东西引起的，先把新装的模组或光影停用试试。");
        }
        return new Report(name + "异常退出（退出码 " + exitCode + "）",
                "点「导出诊断」可以把这次的完整日志打包出来。"
                        + "常见原因是模组冲突、内存不足或驱动问题，先停用最近新装的模组再启动一次试试。");
    }

    /**
     * 把一段控制台输出按行切好并只留尾部 {@code keep} 行，避免诊断时把几万行都读进内存。
     * 传入的整段文本允许为 null。
     */
    public static List<String> tailLines(String consoleText, int keep) {
        if (consoleText == null || consoleText.isEmpty() || keep <= 0) {
            return List.of();
        }
        String[] all = consoleText.split("\r?\n", -1);
        int from = Math.max(0, all.length - keep);
        return List.of(all).subList(from, all.length);
    }

    // ================================================================ 1.4.5 准备阶段人话诊断（只追加）
    // 硬边界：上面的 explain() / tailLines() 一行不动，退出后诊断路径零回归。
    // 原始异常串只进 classifyPrepare() 做分类，永不直接进 Report —— 从结构上杜绝英文异常类名泄漏到红色原因区。

    /** 准备阶段故障分类。UI 不消费；公开仅为 ForTests145 只读钩子可用。 */
    public enum PrepareCause {
        MEMORY, JAVA, CLIENT_FILES, NATIVE, NETWORK, AUTH, PROCESS, STALL, UNKNOWN
    }

    /** 最近一次分类命中（volatile，仅 ForTests145 钩子读，证明「认不出」没被误归类）。 */
    private static volatile PrepareCause lastPrepareCauseForTests145 = null;

    private static final String ADVICE_NETWORK145 =
            "下载依赖时没连上服务器。可以在「下载」页换个下载源后重试，或者检查一下网络；"
                    + "还不行就点「导出诊断」把日志保存下来，可用于反馈。";
    private static final String ADVICE_AUTH145 =
            "账号没通过验证，或者还没登录。到右下角账号页重新登录一次；离线账号玩单机不受影响。";
    private static final String ADVICE_PROCESS145 =
            "游戏进程没能启动。多半是 Java 路径失效，或者没有执行权限："
                    + "去「设置 → 游戏 Java」检查 Java 路径；也可以点「导出诊断」把日志保存下来。";
    private static final String TITLE_UNKNOWN145 = "这次没能启动，暂时认不出具体原因";
    private static final String ADVICE_UNKNOWN145 =
            "暂时认不出具体原因，点「导出诊断」把这次的日志保存下来，附到反馈里就能定位。"
                    + "可以先换个下载源重试，或检查账号是否还在登录状态。";

    /** 统一入口①：带 Throwable（16569 Exception / 16679 IOException）。 */
    public static Report explainPrepare(Throwable raw, String phase, String gameId) {
        String text = raw == null ? null : raw.getMessage();
        if (text == null || text.isBlank()) {
            text = "";
        }
        PrepareCause cause = classifyPrepare(text);
        // 第 7 条：进程拉不起来阶段，关键词都没命中也归 PROCESS，不再甩英文异常。
        if (cause == PrepareCause.UNKNOWN && "PROCESS_START".equals(phase)) {
            cause = PrepareCause.PROCESS;
            lastPrepareCauseForTests145 = cause;
        }
        return explainPrepareText(cause, gameId);
    }

    /** 统一入口②：带原始文本（16562 Blocked.getMessage()）。 */
    public static Report explainPrepare(String raw, String phase, String gameId) {
        PrepareCause cause = classifyPrepare(raw);
        if (cause == PrepareCause.UNKNOWN) {
            // 消息本身是中文但夹了技术词时，把可读的中文片段留下来当标题；
            // 洗不出 4 个以上汉字就老实走兜底，绝不编造原因。
            String human = humanizeReason(raw);
            if (human != null) {
                return new Report(human, ADVICE_UNKNOWN145);
            }
        }
        return explainPrepareText(cause, gameId);
    }

    /** 统一入口③：停滞专用，标题保留「已 N 秒没有进度」的客观现象（16639）。 */
    public static Report explainPrepareStall(long seconds, String gameId) {
        long s = Math.max(0L, seconds);
        String name = (gameId == null || gameId.isBlank()) ? "这个版本" : "「" + gameId + "」";
        return new Report(name + "已 " + s + " 秒没有进度，启动准备停滞了",
                "多半是补依赖、校验资源卡住了，也可能账号登录状态失效。"
                        + "可以在「下载」页换个下载源后重试；若刚换过账号，到「账号」页重新登录一次；"
                        + "还不行就点控制台的「导出诊断」保存日志，可用于反馈。");
    }

    /**
     * 文本清洗：只留可读中文，认不出返回 null。
     * 规则见架构设计 §2.3：丢堆栈帧 / 技术行，剔英文异常标记，白名单只收汉字数字与中文标点，
     * 剩余汉字不足 4 个即返回 null。原始串永不直接进 Report。
     */
    public static String humanizeReason(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        StringBuilder kept = new StringBuilder();
        for (String line : raw.split("\\r?\\n", -1)) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            // 堆栈帧：at com.foo.Bar.method(Unknown Source)
            if (t.matches("(?i)^at\\s+\\S+\\(.*\\)$")) {
                continue;
            }
            // 整行技术输出：java.* / com.mclauncher.* / javax.* / jdk.* / sun.*
            if (t.matches("(?i)^(java\\.|com\\.mclauncher\\.|javax\\.|jdk\\.|sun\\.).*")) {
                continue;
            }
            t = t.replaceAll("(?i)(java\\.lang\\.|java\\.io\\.|com\\.[a-z0-9_.]+)", "");
            t = t.replaceAll("(?i)\\b[a-z0-9_.]*(Exception|Error)\\b", "");
            t = t.replaceAll("(?i)^at\\s+", "");
            kept.append(t).append('\n');
        }
        String text = kept.toString();
        // 命中分类特征串的交由分类内核处理，不在这里拼中文。
        if (doClassify(text) != PrepareCause.UNKNOWN) {
            return null;
        }
        // 白名单：汉字 + 数字 + 中文标点。
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("[\\u4e00-\\u9fff0-9\\uff0c\\u3002\\u3001\\uff1b\\uff1a\\uff1f\\uff01]")
                .matcher(text);
        while (m.find()) {
            out.append(m.group());
        }
        String result = out.toString();
        int han = 0;
        for (int i = 0; i < result.length(); i++) {
            char ch = result.charAt(i);
            if (ch >= '\u4e00' && ch <= '\u9fff') {
                han++;
            }
        }
        return han >= 4 ? result : null;
    }

    /** 分类内核：按序匹配，首个命中即停；结果记入 ForTests145 观测字段。 */
    static PrepareCause classifyPrepare(String raw) {
        PrepareCause result = doClassify(raw);
        lastPrepareCauseForTests145 = result;
        return result;
    }

    private static PrepareCause doClassify(String raw) {
        if (raw == null || raw.isBlank()) {
            return PrepareCause.UNKNOWN;
        }
        String s = raw.toLowerCase(Locale.ROOT);
        // ① 内存分多了 / 机器给不出
        if (s.contains("could not reserve space for object heap")
                || s.contains("insufficient memory")
                || s.contains("java heap space")
                || s.contains("outofmemory")) {
            return PrepareCause.MEMORY;
        }
        // ② Java 没找到 / 路径不对 / 版本不对
        if (s.contains("unsupported class version")
                || s.contains("unsupported class file major version")
                || s.contains("no java")
                || s.contains("java not found")
                || s.contains("java_home")
                || s.contains("java可执行文件不存在")) {
            return PrepareCause.JAVA;
        }
        // ③ 客户端文件不完整 / 缺前置
        if (s.contains("could not find or load main class")
                || s.contains("classnotfound")
                || s.contains("缺 jar")
                || s.contains("缺前置")
                || s.contains("客户端文件不完整")) {
            return PrepareCause.CLIENT_FILES;
        }
        // ④ 运行库 / native 缺失
        if (s.contains("failed to locate library")
                || s.contains("unsatisfiedlinkerror")
                || s.contains("no lwjgl")
                || s.contains("failed to extract natives")) {
            return PrepareCause.NATIVE;
        }
        // ⑤ 网络 / 下载失败
        if (s.contains("timeout") || s.contains("timed out")
                || s.contains("connect") || s.contains("connection refused")
                || s.contains("unknownhost")
                || (s.contains("下载") && s.contains("失败"))
                || s.contains("网络")) {
            return PrepareCause.NETWORK;
        }
        // ⑥ 账号 / 认证
        if (s.contains("authentication") || s.contains("invalid session")
                || s.contains("token") || s.contains("凭据")
                || s.contains("未登录") || s.contains("账号")) {
            return PrepareCause.AUTH;
        }
        // ⑦ 进程拉不起来
        if (s.contains("permission denied") || s.contains("cannot run program")
                || s.contains("createprocess") || s.contains("error=13")) {
            return PrepareCause.PROCESS;
        }
        return PrepareCause.UNKNOWN;
    }

    /** 话术复用内核：可复用的 4 类转调冻结的 explain() 取 advice，只按准备阶段语境重写 title。 */
    private static Report explainPrepareText(PrepareCause cause, String gameId) {
        String name = (gameId == null || gameId.isBlank()) ? "这个版本" : "「" + gameId + "」";
        if (cause == null) {
            cause = PrepareCause.UNKNOWN;
        }
        switch (cause) {
            case MEMORY: {
                // 伪 tail 是固定常量，不是原始异常串：输出稳定可断言，且完全不碰 explain() 源码。
                Report base = explain(Integer.MIN_VALUE, List.of("java heap space"), gameId);
                return new Report(name + "的内存分多了，机器一时给不出来", base.advice());
            }
            case JAVA: {
                Report base = explain(Integer.MIN_VALUE, List.of("unsupportedclassversionerror"), gameId);
                return new Report(name + "找不到合适的 Java，或者 Java 版本不对", base.advice());
            }
            case CLIENT_FILES: {
                Report base = explain(Integer.MIN_VALUE, List.of("could not find or load main class"), gameId);
                return new Report(name + "缺文件或缺前置", base.advice());
            }
            case NATIVE: {
                Report base = explain(Integer.MIN_VALUE, List.of("failed to locate library"), gameId);
                return new Report(name + "的运行文件不完整", base.advice());
            }
            case NETWORK:
                return new Report(name + "下载依赖时没连上", ADVICE_NETWORK145);
            case AUTH:
                return new Report(name + "的账号没通过验证，或者还没登录", ADVICE_AUTH145);
            case PROCESS:
                return new Report("游戏进程没能启动", ADVICE_PROCESS145);
            case STALL:
                return explainPrepareStall(0L, gameId);
            case UNKNOWN:
            default:
                return new Report(TITLE_UNKNOWN145, ADVICE_UNKNOWN145);
        }
    }

    // ---- 1.4.5 ForTests145 只读 / 纯函数钩子（不改产品行为） ----
    public static Report explainPrepareForTests145(Throwable raw, String phase, String gameId) {
        return explainPrepare(raw, phase, gameId);
    }

    public static Report explainPrepareTextForTests145(String raw, String phase, String gameId) {
        return explainPrepare(raw, phase, gameId);
    }

    public static PrepareCause classifyPrepareForTests145(String raw) {
        return classifyPrepare(raw);
    }

    public static String humanizeReasonForTests145(String raw) {
        return humanizeReason(raw);
    }

    public static PrepareCause lastPrepareCauseForTests145() {
        return lastPrepareCauseForTests145;
    }

    public static Report stallReasonForTests145(long seconds) {
        return explainPrepareStall(seconds, null);
    }

    /** 1.4.5 ForTests145：分类是否落入兜底（A6 断言「认不出」没被误归类）。 */
    public static boolean isUnknownForTests145(String raw) {
        return classifyPrepare(raw) == PrepareCause.UNKNOWN;
    }
}
