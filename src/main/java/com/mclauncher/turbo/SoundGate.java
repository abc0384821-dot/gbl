package com.mclauncher.turbo;

import com.mclauncher.SettingsStore;

/**
 * 音效闸门（1.6 T7）：<b>游戏进程活着的时候，音效一个字节都不下。</b>
 *
 * <p><b>为什么单独为音效做闸门：</b>26.4 的资源实测 462.9 MB，其中 {@code minecraft/sounds/}
 * 占 366.4 MB / 79.1%。它是唯一「缺了不影响启动」的一类（{@code SoundEngine} 找不到音效就跳过），
 * 所以 1.5.9 起把它排在最后放后台补。但后台补是「启动器拉完进程就开始下」——
 * 那段正是游戏建图集、抢 CPU 和磁盘最狠的几十秒，366 MB 的随机小文件读写会把首帧顶出去，
 * 在机械盘上尤其明显。等游戏真正起来再补，用户感知是「进游戏没声音两分钟，然后有了」；
 * 抢在启动窗口里补，感知是「启动慢」。
 *
 * <p><b>代价与取舍：</b>用户在游戏里待两小时，这两小时音效确实停下了——但那时也不该跟游戏
 * 抢 IO。退出后立刻续（毫秒级放行），所以「下次进游戏前补齐」的窗口仍然够用。
 *
 * <p><b>开关：</b>{@link SettingsStore#deferSoundsWhilePlaying()} 关掉后此闸门恒开
 * （恢复 1.5.9 的「后台就一直补」行为），断言口径是「关掉后 sounds 请求数回到不受限」。
 */
public final class SoundGate {

    /** 游戏进程是否活着。只在启动/退出两个单点上写。 */
    private static volatile boolean playing;

    /** 等待放行时每次醒来的粒度：1s 够细（退出到续传 ≤1s），又不会空转烧 CPU。 */
    private static final long SLICE_MS = 1000L;

    private SoundGate() {
    }

    /** 闸门是否允许下音效（设置关掉 / 游戏没在跑 → 允许）。 */
    public static boolean open() {
        if (!enabled()) {
            return true;
        }
        return !playing;
    }

    /** 现在游戏是不是在跑（诊断 / 断言用）。 */
    public static boolean playing() {
        return playing;
    }

    /**
     * 用户设置：游戏运行时是否暂停音效下载。默认 true；读配置失败按 true（宁可少抢 IO）。
     *
     * <p>现场/测试还有一条优先于设置的开关：{@code -Dgbl.soundgate=off} 或环境变量
     * {@code GBL_SOUND_GATE=off}——和 {@code GBL_TURBO} 一样，是为了「不改配置文件也能一键
     * 回到不受限行为」以及让断言能在进程内直接翻闸。
     */
    public static boolean enabled() {
        String raw = System.getProperty("gbl.soundgate");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("GBL_SOUND_GATE");
        }
        if (raw != null) {
            String v = raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (v.equals("off") || v.equals("false") || v.equals("0") || v.equals("no")) {
                return false;
            }
            if (v.equals("on") || v.equals("true") || v.equals("1") || v.equals("yes")) {
                return true;
            }
        }
        try {
            return SettingsStore.get().deferSoundsWhilePlaying();
        } catch (RuntimeException ex) {
            return true;
        }
    }

    /** 游戏进程拉起（{@code ProcessBuilder.start()} 返回后立刻调）。 */
    public static void gameStarted() {
        playing = true;
        System.out.println("[soundgate] 游戏已启动 → 音效下载暂停");
    }

    /** 游戏进程退出 / 被用户停止（幂等，收尸与手动停止两条路都会走到）。 */
    public static void gameExited() {
        if (!playing) {
            return;
        }
        playing = false;
        synchronized (SoundGate.class) {
            SoundGate.class.notifyAll();   // 立刻唤醒等待的补下载线程
        }
        System.out.println("[soundgate] 游戏已退出 → 音效下载续传");
    }

    /**
     * 等到闸门放行。游戏在跑就一直等（每秒醒一次看状态），不设总时长上限——
     * 「等多久」由用户的游戏时长决定，唯一要保证的是<b>退出后别再多等</b>。
     *
     * @return 放行 true；线程被中断（启动器正在退出）false
     */
    public static boolean awaitOpen() {
        while (!open()) {
            synchronized (SoundGate.class) {
                if (open()) {
                    return true;
                }
                try {
                    SoundGate.class.wait(SLICE_MS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return true;
    }

    /** 诊断一行（日志 / 断言用）。 */
    public static String describe() {
        return "soundGate=" + (enabled() ? "on" : "off") + " playing=" + playing;
    }
}
