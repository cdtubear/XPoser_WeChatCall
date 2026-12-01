package com.cdtubear.xpwechatcall.voip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.widget.Toast;

import com.cdtubear.xpwechatcall.MainActivity;
import com.cdtubear.xpwechatcall.R;
import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.comm.TriggerContract;

import java.util.HashMap;
import java.util.Locale;

/**
 * 微信通话播报
 *
 * 来电时循环播报联系人并发通知；发起通话时先完整播报一次，
 * 播完后再让发起链路真正拨出。运行在模块进程。
 */
public final class VoipAnnouncer {

    private static final String TAG = "XpWeChatCall";
    private static final String CHANNEL = "voip_incoming";
    private static final int NOTIFICATION_ID = 3101;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static TextToSpeech sTts;
    private static boolean sReady;
    private static boolean sUnavailable;
    private static boolean sInitializing;
    /** TTS 初始化期间收到的播报文本，就绪后补播 */
    private static String sPendingText;
    /** 完整播报后再重复一遍的短句 */
    private static String sPendingRepeat;
    /** 当前待播的是否为发起通话的一次性播报 */
    private static boolean sPendingOutgoing;
    /** 发起播报的延迟任务，便于 D 取消时在播放前撤掉 */
    private static Runnable sOutgoingTask;
    /** 发起前播报：播完（或超时）后继续真正拨号 */
    private static Runnable sOutgoingGateAfter;
    private static Runnable sOutgoingGateTimeout;
    private static int sOutgoingGateToken;
    /** 个别 TTS 不支持 playSilence 时，用 onDone 后延迟补播第二遍 */
    private static boolean sGapFallback;
    private static String sGapRepeat;
    /** 初始化失败时是否需要提示用户（仅试听场景） */
    private static boolean sNotifyFailure;
    private static Context sApp;

    /** 播报时临时关闭微信铃声，不播报时保持最大音量 */
    private static AudioManager sAudio;
    private static int sOriginalRingVolume = -1;
    private static ToneGenerator sTone;
    /** 播报前保存用户原始音量/铃声模式，结束后恢复，避免永久改系统设置 */
    private static final java.util.Map<Integer, Integer> sOriginalVolumes =
        new java.util.HashMap<>();
    private static int sOriginalRingerMode = -1;
    private static boolean sSoundSnapshot;

    /** 来电期间循环播报，直到接听/挂断/超时 */
    private static boolean sLooping;
    private static String sLoopText;
    private static String sLoopRepeat;
    private static Runnable sLoopTask;
    private static Runnable sRoundTimeout;
    /** 兜底：超过这个时间没有新的来电通知，就停止循环，避免挂断后一直播 */
    private static Runnable sLoopDeadline;

    /** 候选引擎：第一个为系统默认引擎（null），后面是设备上可用的 TTS 引擎包名 */
    private static final java.util.List<String> CANDIDATES = new java.util.ArrayList<>();
    private static int sCandidateIndex;
    private static boolean sCandidatesBuilt;

    private VoipAnnouncer() {
    }

    /**
     * 播报一通来电
     */
    public static void announce(Context context, String name, String type) {
        if (context == null || !TriggerContract.voipAnnounce(context)) {
            return;
        }
        var app = context.getApplicationContext();
        sApp = app;
        var video = TriggerContract.CALL_VIDEO.equals(type);
        showNotification(app, name, video);
        if (!TriggerContract.voipSound(app)) {
            LogHelp.i(TAG, "voip sound disabled, notification only, mute wechat ring");
            // 静音播报也要先记下用户原来的铃声/音量，通话结束 stop() 才能恢复
            ensureAudio(app);
            captureSoundSnapshot();
            applySoundMode(app, false);
            return;
        }
        // 总开关开启：把系统声音恢复到最大并解除静音，再开始播报
        applySoundMode(app, true);
        var text = buildText(name, video);
        var repeat = buildRepeat(name, video);
        MAIN.post(() -> startLoop(app, text, repeat));
    }

    /**
     * 旧版“点击通话成功后播报”入口。1.3.18 起发起链路改用
     * {@link #announceOutgoingThen}，本方法仅为旧的 Provider 调用保留。
     */
    public static void announceOutgoing(Context context, String name, boolean video) {
        if (context == null || !TriggerContract.voipAnnounce(context)
            || !TriggerContract.voipSound(context)) {
            return;
        }
        var app = context.getApplicationContext();
        var text = buildOutgoingText(name, video);
        LogHelp.i(TAG, "legacy outgoing announce: " + text);
        // 旧路径保留 350ms，等微信刚拉起的通话页把音频路由切到扬声器。
        if (sOutgoingTask != null) {
            MAIN.removeCallbacks(sOutgoingTask);
        }
        sOutgoingTask = () -> {
            sOutgoingTask = null;
            speak(app, text, null, false, true);
        };
        MAIN.postDelayed(sOutgoingTask, 350L);
    }

    /**
     * 发起前播报开关是否生效：总开关、声音、以及“发起前完整播报”都开启。
     */
    public static boolean outgoingGateEnabled(Context context) {
        return context != null
            && TriggerContract.outgoingAnnounceBeforeCall(context)
            && TriggerContract.voipAnnounce(context)
            && TriggerContract.voipSound(context);
    }

    /**
     * 先完整播报“正在给××打视频/语音电话”，播完后再执行真正发起通话。
     * 开关关闭或 TTS 不可用时立即执行，不产生任何等待。
     */
    public static void announceOutgoingThen(Context context, String name, boolean video,
                                            Runnable after) {
        if (after == null) {
            return;
        }
        if (!outgoingGateEnabled(context) || sUnavailable) {
            LogHelp.i(TAG, "outgoing pre-announce skipped, launch immediately");
            after.run();
            return;
        }
        var app = context.getApplicationContext();
        var text = buildOutgoingText(name, video);
        var token = ++sOutgoingGateToken;
        sOutgoingGateAfter = after;
        LogHelp.i(TAG, "outgoing pre-announce: " + text);
        // 拉起微信之前通话音频还没建立，直接播即可，不需要等扬声器路由。
        speak(app, text, null, false, true);
        if (sOutgoingGateTimeout != null) {
            MAIN.removeCallbacks(sOutgoingGateTimeout);
        }
        sOutgoingGateTimeout = () -> {
            LogHelp.w(TAG, "outgoing pre-announce timeout, launch anyway");
            finishOutgoingGate(token);
        };
        MAIN.postDelayed(sOutgoingGateTimeout, 8_000L);
    }

    /**
     * 同步版本：给遥控入口使用，后台线程等播报结束后再返回。
     * 在主线程调用时不能阻塞，否则 onDone 永远回不来。
     */
    public static void announceOutgoingAndWait(Context context, String name, boolean video) {
        if (!outgoingGateEnabled(context)) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            announceOutgoingThen(context, name, video, () -> {
            });
            return;
        }
        var latch = new java.util.concurrent.CountDownLatch(1);
        announceOutgoingThen(context, name, video, latch::countDown);
        try {
            if (!latch.await(9, java.util.concurrent.TimeUnit.SECONDS)) {
                LogHelp.w(TAG, "outgoing pre-announce wait timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void finishOutgoingGate(int token) {
        if (token != sOutgoingGateToken || sOutgoingGateAfter == null) {
            return;
        }
        var after = sOutgoingGateAfter;
        sOutgoingGateAfter = null;
        if (sOutgoingGateTimeout != null) {
            MAIN.removeCallbacks(sOutgoingGateTimeout);
            sOutgoingGateTimeout = null;
        }
        MAIN.post(after);
    }


    /**
     * 常驻服务/快捷方式启动时预热 TTS。1.3.18 起发起链路先播报再拨出，
     * 预热能让第一通不必等引擎初始化。
     */
    public static void prewarm(Context context) {
        if (context == null || sReady || sInitializing || sUnavailable) {
            return;
        }
        sApp = context.getApplicationContext();
        LogHelp.i(TAG, "tts prewarm");
        startNextEngine(sApp);
    }

    /**
     * 循环播报：每轮之间把铃声放到最大，播报时再完全关掉
     */
    private static void startLoop(Context app, String text, String repeat) {
        stopLoop();
        if (!TriggerContract.voipSound(app)) {
            LogHelp.i(TAG, "sound disabled, skip loop");
            return;
        }
        if (!VoipStore.isRinging(app)) {
            LogHelp.i(TAG, "call is no longer ringing, skip loop");
            return;
        }
        sLoopText = text;
        sLoopRepeat = repeat;
        sLooping = true;
        saveAndMaxRing(app);
        scheduleLoopDeadline(app);
        playOneRound(app);
    }

    /** 来电仍在响铃（重复通知/界面轮询）时续命，避免误超时停止 */
    public static void refresh(Context context) {
        if (!sLooping || context == null) {
            return;
        }
        scheduleLoopDeadline(context.getApplicationContext());
    }

    private static void scheduleLoopDeadline(Context app) {
        if (sLoopDeadline != null) {
            MAIN.removeCallbacks(sLoopDeadline);
        }
        sLoopDeadline = () -> {
            if (!sLooping) {
                return;
            }
            LogHelp.i(TAG, "loop deadline reached, stop announcing");
            stopLoop();
            try {
                if (sTts != null) {
                    sTts.stop();
                }
            } catch (Throwable ignored) {
                // 忽略
            }
            restoreOriginalRing();
        };
        MAIN.postDelayed(sLoopDeadline, 40_000L);
    }

    private static void playOneRound(Context app) {
        if (!sLooping) {
            return;
        }
        // 对方取消/接听后即使终态上报漏了，也不能再开下一轮。
        if (!VoipStore.isRinging(app)) {
            LogHelp.i(TAG, "call ended, stop announcing loop");
            stopLoop();
            try {
                if (sTts != null) {
                    sTts.stop();
                }
            } catch (Throwable ignored) {
                // 忽略
            }
            restoreMaxRing();
            return;
        }
        LogHelp.i(TAG, "tts round start text=" + sLoopText);
        duckRing();
        beep();
        MAIN.postDelayed(() -> {
            if (sLooping) {
                speak(app, sLoopText, sLoopRepeat, false);
            }
        }, 500);
        if (sRoundTimeout != null) {
            MAIN.removeCallbacks(sRoundTimeout);
        }
        // 兜底：TTS 引擎不回调 onDone 时，18 秒后强制结束本轮，留出铃声间隙
        sRoundTimeout = () -> {
            if (!sLooping) {
                return;
            }
            LogHelp.w(TAG, "tts round timeout, force gap");
            try {
                if (sTts != null) {
                    sTts.stop();
                }
            } catch (Throwable ignored) {
                // 忽略
            }
            restoreMaxRing();
            scheduleNextRound(app, 7_000L);
        };
        MAIN.postDelayed(sRoundTimeout, 18_000L);
    }

    private static void scheduleNextRound(Context app, long delayMs) {
        if (!sLooping) {
            return;
        }
        if (sLoopTask != null) {
            MAIN.removeCallbacks(sLoopTask);
        }
        sLoopTask = () -> {
            if (!sLooping) {
                return;
            }
            sLoopTask = null;
            playOneRound(app);
        };
        MAIN.postDelayed(sLoopTask, delayMs);
    }

    private static void stopLoop() {
        sLooping = false;
        sGapFallback = false;
        sGapRepeat = null;
        sPendingOutgoing = false;
        if (sOutgoingTask != null) {
            MAIN.removeCallbacks(sOutgoingTask);
            sOutgoingTask = null;
        }
        // 关键：TTS 初始化期间排队的播报也要一起丢掉，否则取消通话后
        // 引擎刚就绪仍会把旧文本补播出来。
        sPendingText = null;
        sPendingRepeat = null;
        sLoopText = null;
        sLoopRepeat = null;
        if (sLoopTask != null) {
            MAIN.removeCallbacks(sLoopTask);
            sLoopTask = null;
        }
        if (sRoundTimeout != null) {
            MAIN.removeCallbacks(sRoundTimeout);
            sRoundTimeout = null;
        }
        if (sLoopDeadline != null) {
            MAIN.removeCallbacks(sLoopDeadline);
            sLoopDeadline = null;
        }
    }

    /**
     * 试听播报，设置页用来确认系统 TTS 是否可用
     */
    public static void preview(Context context) {
        var app = context.getApplicationContext();
        MAIN.post(() -> {
            // 用户可能刚在系统设置里装好语音引擎，试听时允许重新探测一次
            if (!sReady && !sInitializing && sUnavailable) {
                sUnavailable = false;
                sCandidateIndex = 0;
                sCandidatesBuilt = false;
                CANDIDATES.clear();
            }
            speak(app, "这是一条来电播报测试", null, true);
        });
    }

    /**
     * 停止播报和提示音，并按总开关把系统声音切到静音
     */
    public static void silence(Context context) {
        MAIN.post(() -> {
            stopLoop();
            if (sTts != null) {
                try {
                    sTts.stop();
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
            applySoundMode(context, false);
            LogHelp.i(TAG, "voip sound silenced");
        });
    }

    /**
     * 接听 / 挂断 / 结束后停止播报并撤掉通知
     */
    public static void stop(Context context) {
        try {
            var manager = (NotificationManager) context.getApplicationContext()
                .getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.cancel(NOTIFICATION_ID);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        MAIN.post(() -> {
            stopLoop();
            LogHelp.i(TAG, "voip stop: loop cleared and tts flush requested");
            if (sTts != null) {
                try {
                    sTts.stop();
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
            if (sTone != null) {
                try {
                    sTone.release();
                } catch (Throwable ignored) {
                    // 忽略
                }
                sTone = null;
            }
            restoreSoundSnapshot();
        });
    }

    private static void ensureAudio(Context context) {
        if (sAudio != null) {
            return;
        }
        var app = context == null ? sApp : context.getApplicationContext();
        if (app != null) {
            sApp = app;
            sAudio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        }
    }

    private static void captureSoundSnapshot() {
        if (sSoundSnapshot || sAudio == null) {
            return;
        }
        int[] streams = {
            AudioManager.STREAM_RING,
            AudioManager.STREAM_ALARM,
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM
        };
        sOriginalVolumes.clear();
        for (var stream : streams) {
            try {
                sOriginalVolumes.put(stream, sAudio.getStreamVolume(stream));
            } catch (Throwable ignored) {
                // 单个音频流读取失败不影响其它流
            }
        }
        try {
            sOriginalRingerMode = sAudio.getRingerMode();
        } catch (Throwable ignored) {
            sOriginalRingerMode = -1;
        }
        sSoundSnapshot = true;
        LogHelp.i(TAG, "sound snapshot captured mode=" + sOriginalRingerMode
            + " volumes=" + sOriginalVolumes);
    }

    /**
     * 通话结束恢复用户原来的铃声模式和各音频流音量。
     * 这是“全局副作用”最后一道保险，不能把系统永久改成最大/静音。
     */
    private static void restoreSoundSnapshot() {
        if (!sSoundSnapshot || sAudio == null) {
            return;
        }
        try {
            if (sOriginalRingerMode >= 0) {
                try {
                    sAudio.setRingerMode(sOriginalRingerMode);
                    LogHelp.i(TAG, "ringer restored " + sOriginalRingerMode);
                } catch (Throwable e) {
                    LogHelp.w(TAG, "restore ringer mode failed: " + e.getMessage());
                }
            }
            for (var entry : sOriginalVolumes.entrySet()) {
                try {
                    sAudio.setStreamVolume(entry.getKey(), entry.getValue(), 0);
                } catch (Throwable ignored) {
                    // 忽略单条失败
                }
            }
        } catch (Throwable e) {
            LogHelp.w(TAG, "restore sound snapshot failed: " + e.getMessage());
        } finally {
            sOriginalVolumes.clear();
            sOriginalRingerMode = -1;
            sSoundSnapshot = false;
            sOriginalRingVolume = -1;
        }
    }

    /**
     * 声音总开关：
     * 开 = 系统铃声最大、退出静音，模块正常播报
     * 关 = 系统铃声最小、进入静音，模块不播报
     */
    public static void applySoundMode(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        MAIN.post(() -> {
            try {
                if (sAudio == null) {
                    sAudio = (AudioManager) context.getApplicationContext()
                        .getSystemService(Context.AUDIO_SERVICE);
                }
                if (sAudio == null) {
                    return;
                }
                int[] streams = {
                    AudioManager.STREAM_RING,
                    AudioManager.STREAM_ALARM,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.STREAM_NOTIFICATION,
                    AudioManager.STREAM_SYSTEM
                };
                if (enabled) {
                    captureSoundSnapshot();
                    // 小米等系统会因 DND 权限拒绝 setRingerMode，不能让它中断后面的音量设置
                    try {
                        sAudio.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
                    } catch (Throwable e) {
                        LogHelp.w(TAG, "ringer normal failed: " + e.getMessage());
                    }
                    for (var stream : streams) {
                        sAudio.setStreamVolume(stream,
                            sAudio.getStreamMaxVolume(stream), 0);
                    }
                    LogHelp.i(TAG, "sound master on: volumes max, ringer normal");
                } else {
                    try {
                        sAudio.setRingerMode(AudioManager.RINGER_MODE_SILENT);
                    } catch (Throwable e) {
                        LogHelp.w(TAG, "ringer silent failed: " + e.getMessage());
                    }
                    for (var stream : streams) {
                        sAudio.setStreamVolume(stream, 0, 0);
                    }
                    LogHelp.i(TAG, "sound master off: volumes 0, ringer silent");
                }
            } catch (Throwable e) {
                LogHelp.w(TAG, "apply sound mode failed: " + e.getMessage());
            }
        });
    }

    private static String buildText(String name, boolean video) {
        var who = name == null ? "" : name.trim();
        var kind = video ? "视频电话" : "语音电话";
        if (who.isEmpty()) {
            return "有人给您打" + kind + "。";
        }
        return who + "，来" + kind + "了。";
    }

    private static String buildRepeat(String name, boolean video) {
        // 第二遍与第一遍完全一致，中间只留 1 秒静音。
        return buildText(name, video);
    }

    private static String buildOutgoingText(String name, boolean video) {
        var who = name == null ? "" : name.trim();
        var kind = video ? "视频电话" : "语音电话";
        if (who.isEmpty()) {
            return "正在给对方打" + kind + "。";
        }
        return "正在给" + who + "打" + kind + "。";
    }

    /**
     * 播报前先“叮”一声，并临时压低微信铃声，让老人听得清。
     */
    private static void beep() {
        try {
            if (sTone == null) {
                sTone = new ToneGenerator(AudioManager.STREAM_MUSIC, 90);
            }
            sTone.startTone(ToneGenerator.TONE_PROP_BEEP2, 500);
        } catch (Throwable e) {
            LogHelp.w(TAG, "tone failed: " + e.getMessage());
        }
    }

    /**
     * 记录用户原铃声，并把来电铃声调到最大
     */
    private static void saveAndMaxRing(Context app) {
        try {
            if (sAudio == null) {
                sAudio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            }
            if (sAudio == null) {
                return;
            }
            if (sOriginalRingVolume < 0) {
                sOriginalRingVolume = sAudio.getStreamVolume(AudioManager.STREAM_RING);
            }
            var max = sAudio.getStreamMaxVolume(AudioManager.STREAM_RING);
            sAudio.setStreamVolume(AudioManager.STREAM_RING, max, 0);
            LogHelp.i(TAG, "ring max " + sOriginalRingVolume + "->" + max);
            // 兜底：最长一通 75 秒，避免异常退出时永久占用铃声
            MAIN.postDelayed(VoipAnnouncer::restoreOriginalRing, 90_000L);
        } catch (Throwable e) {
            LogHelp.w(TAG, "max ring failed: " + e.getMessage());
        }
    }

    private static void duckRing() {
        if (sAudio == null) {
            return;
        }
        try {
            sAudio.setStreamVolume(AudioManager.STREAM_RING, 0, 0);
        } catch (Throwable e) {
            LogHelp.w(TAG, "duck ring failed: " + e.getMessage());
        }
    }

    private static void restoreMaxRing() {
        if (sAudio == null || sOriginalRingVolume < 0) {
            return;
        }
        try {
            sAudio.setStreamVolume(AudioManager.STREAM_RING,
                sAudio.getStreamMaxVolume(AudioManager.STREAM_RING), 0);
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    private static void restoreOriginalRing() {
        if (sAudio == null) {
            return;
        }
        try {
            // 用户要求不通话时铃声保持最大，不能恢复成保存时的 0（否则下一通会没铃声）
            var max = sAudio.getStreamMaxVolume(AudioManager.STREAM_RING);
            sAudio.setStreamVolume(AudioManager.STREAM_RING, max, 0);
            LogHelp.i(TAG, "ring kept max " + max);
        } catch (Throwable e) {
            LogHelp.w(TAG, "restore ring failed: " + e.getMessage());
        }
        sOriginalRingVolume = -1;
    }

    /**
     * 播报文本。TTS 不可用时不会影响通知，试听场景会给出提示。
     */
    private static void speak(Context app, String text, String repeat,
                              boolean notifyFailure) {
        speak(app, text, repeat, notifyFailure, false);
    }

    private static void speak(Context app, String text, String repeat,
                              boolean notifyFailure, boolean outgoing) {
        if (app == null || !TriggerContract.voipSound(app)) {
            LogHelp.i(TAG, "speak skipped, sound disabled");
            return;
        }
        sPendingText = text;
        sPendingRepeat = repeat;
        sPendingOutgoing = outgoing;
        if (notifyFailure) {
            sNotifyFailure = true;
        }
        try {
            if (sAudio == null) {
                sAudio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            }
            if (sAudio != null) {
                // 微信响铃会静音 MUSIC 流，播报改走闹钟流，保证最小化时也能听见
                sAudio.setStreamVolume(AudioManager.STREAM_ALARM,
                    sAudio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        if (sReady && sTts != null) {
            flushPending();
            return;
        }
        if (sUnavailable) {
            reportFailure(app);
            return;
        }
        if (!sInitializing) {
            startNextEngine(app);
        }
    }

    private static void flushPending() {
        var pending = sPendingText;
        if (pending == null || sTts == null) {
            return;
        }
        sPendingText = null;
        var repeat = sPendingRepeat;
        sPendingRepeat = null;
        var outgoing = sPendingOutgoing;
        sPendingOutgoing = false;
        LogHelp.i(TAG, "tts play id=" + (outgoing ? "out" : "in1")
            + " text=" + pending);
        try {
            var params = new Bundle();
            params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f);
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM,
                AudioManager.STREAM_ALARM);
            // 小米语音的在线合成在通话建立时容易报错 -7，只剩最后一两个字；
            // 明确要求优先本地/嵌入式合成，避免网络引擎中途被掐断。
            params.putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true");
            params.putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false");
            sTts.speak(pending, TextToSpeech.QUEUE_FLUSH, params,
                outgoing ? "xp-voip-out" : "xp-voip-1");
            if (!outgoing && repeat != null) {
                var silenceParams = new HashMap<String, String>();
                silenceParams.put(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "xp-voip-gap");
                var silence = sTts.playSilence(1_000L, TextToSpeech.QUEUE_ADD,
                    silenceParams);
                if (silence == TextToSpeech.SUCCESS) {
                    var params2 = new Bundle();
                    params2.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f);
                    params2.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM,
                        AudioManager.STREAM_ALARM);
                    params2.putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true");
                    params2.putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false");
                    sTts.speak(repeat, TextToSpeech.QUEUE_ADD, params2, "xp-voip-2");
                } else {
                    // 个别引擎不支持静音队列，等第一句 onDone 后再延迟 1 秒补播。
                    sGapFallback = true;
                    sGapRepeat = repeat;
                    LogHelp.w(TAG, "tts playSilence unsupported, fallback to onDone delay");
                }
            }
        } catch (Throwable e) {
            LogHelp.w(TAG, "tts speak failed: " + e.getMessage());
            restoreMaxRing();
        }
    }

    /**
     * 依次尝试系统默认引擎和设备上其它 TTS 引擎，避免默认引擎损坏时完全不可用
     */
    private static void startNextEngine(Context app) {
        sApp = app.getApplicationContext();
        buildCandidates(sApp);
        while (sCandidateIndex < CANDIDATES.size()) {
            var engine = CANDIDATES.get(sCandidateIndex++);
            try {
                sInitializing = true;
                if (engine == null) {
                    sTts = new TextToSpeech(sApp, status -> onEngineInit(sApp, status));
                } else {
                    sTts = new TextToSpeech(sApp, status -> onEngineInit(sApp, status), engine);
                }
                return;
            } catch (Throwable e) {
                sInitializing = false;
                sTts = null;
                LogHelp.w(TAG, "tts create failed, engine=" + engine + ": " + e.getMessage());
            }
        }
        sInitializing = false;
        failTts("no tts engine available");
    }

    private static void onEngineInit(Context app, int status) {
        sInitializing = false;
        if (status != TextToSpeech.SUCCESS || sTts == null) {
            LogHelp.w(TAG, "tts init failed, status=" + status
                + ", try next engine");
            closeTts();
            startNextEngine(app);
            return;
        }
        if (!applyChinese(sTts)) {
            LogHelp.w(TAG, "tts chinese unavailable, try next engine");
            closeTts();
            startNextEngine(app);
            return;
        }
        sTts.setSpeechRate(0.82f);
        sTts.setPitch(1.0f);
        try {
            sTts.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build());
            sTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                    LogHelp.i(TAG, "tts onStart id=" + utteranceId);
                }

                @Override
                public void onStop(String utteranceId, boolean interrupted) {
                    LogHelp.i(TAG, "tts onStop id=" + utteranceId
                        + " interrupted=" + interrupted);
                }

                @Override
                public void onDone(String utteranceId) {
                    LogHelp.i(TAG, "tts onDone id=" + utteranceId);
                    MAIN.post(() -> {
                        if ("xp-voip-out".equals(utteranceId)
                            || "xp-voip-gap".equals(utteranceId)) {
                            // 发起播报只响一次；中间静音结束也不恢复铃声。
                            if ("xp-voip-out".equals(utteranceId)) {
                                finishOutgoingGate(sOutgoingGateToken);
                            }
                            return;
                        }
                        if ("xp-voip-1".equals(utteranceId)) {
                            // 第一句结束，第二句还没开始；保持铃声压低。
                            if (sGapFallback) {
                                sGapFallback = false;
                                var text = sGapRepeat;
                                sGapRepeat = null;
                                if (sLooping && text != null && sTts != null) {
                                    MAIN.postDelayed(() -> {
                                        if (!sLooping || sTts == null) {
                                            return;
                                        }
                                        var params = new Bundle();
                                        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f);
                                        params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM,
                                            AudioManager.STREAM_ALARM);
                                        params.putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true");
                                        params.putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false");
                                        sTts.speak(text, TextToSpeech.QUEUE_ADD,
                                            params, "xp-voip-2");
                                    }, 1_000L);
                                }
                            }
                            return;
                        }
                        if (sRoundTimeout != null) {
                            MAIN.removeCallbacks(sRoundTimeout);
                            sRoundTimeout = null;
                        }
                        // 部分引擎 onDone 早于最后一段音频真正播完，留 1 秒再恢复铃声
                        MAIN.postDelayed(VoipAnnouncer::restoreMaxRing, 1_500L);
                        if (sLooping && "xp-voip-2".equals(utteranceId)) {
                            scheduleNextRound(sApp, 7_000L);
                        }
                    });
                }

                @Override
                public void onError(String utteranceId) {
                    if ("xp-voip-out".equals(utteranceId)
                        || "xp-voip-gap".equals(utteranceId)) {
                        if ("xp-voip-out".equals(utteranceId)) {
                            LogHelp.w(TAG, "outgoing pre-announce error, launch anyway");
                            finishOutgoingGate(sOutgoingGateToken);
                        }
                        return;
                    }
                    MAIN.post(() -> {
                        if (sRoundTimeout != null) {
                            MAIN.removeCallbacks(sRoundTimeout);
                            sRoundTimeout = null;
                        }
                        MAIN.postDelayed(VoipAnnouncer::restoreMaxRing, 1_500L);
                        if (sLooping) {
                            scheduleNextRound(sApp, 7_000L);
                        }
                    });
                }
            });
        } catch (Throwable e) {
            LogHelp.w(TAG, "tts audio attrs failed: " + e.getMessage());
        }
        sReady = true;
        sUnavailable = false;
        sNotifyFailure = false;
        LogHelp.i(TAG, "tts ready");
        flushPending();
    }

    private static boolean applyChinese(TextToSpeech tts) {
        var locales = new Locale[]{Locale.SIMPLIFIED_CHINESE, Locale.CHINA, Locale.CHINESE};
        for (var locale : locales) {
            int result;
            try {
                result = tts.setLanguage(locale);
            } catch (Throwable e) {
                continue;
            }
            if (result != TextToSpeech.LANG_MISSING_DATA
                && result != TextToSpeech.LANG_NOT_SUPPORTED) {
                return true;
            }
        }
        return false;
    }

    private static void buildCandidates(Context app) {
        if (sCandidatesBuilt) {
            return;
        }
        sCandidatesBuilt = true;
        CANDIDATES.add(null);
        try {
            var pm = app.getPackageManager();
            var services = pm.queryIntentServices(
                new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0);
            for (var info : services) {
                if (info.serviceInfo == null) {
                    continue;
                }
                var pkg = info.serviceInfo.packageName;
                if (pkg != null && !CANDIDATES.contains(pkg)) {
                    CANDIDATES.add(pkg);
                }
            }
        } catch (Throwable e) {
            LogHelp.w(TAG, "query tts engines failed: " + e.getMessage());
        }
        LogHelp.i(TAG, "tts candidates=" + CANDIDATES);
    }

    private static void closeTts() {
        if (sTts == null) {
            return;
        }
        try {
            sTts.stop();
            sTts.shutdown();
        } catch (Throwable ignored) {
            // 忽略
        }
        sTts = null;
    }

    /**
     * 所有引擎都不可用时置位，并给试听用户一个明确提示
     */
    private static void failTts(String reason) {
        sUnavailable = true;
        sReady = false;
        sPendingText = null;
        finishOutgoingGate(sOutgoingGateToken);
        closeTts();
        LogHelp.w(TAG, "tts unavailable, " + reason);
        reportFailure(sApp);
    }

    private static void reportFailure(Context app) {
        if (!sNotifyFailure || app == null) {
            return;
        }
        sNotifyFailure = false;
        Toast.makeText(app, "系统语音引擎不可用，请在系统设置中安装或启用中文语音引擎",
            Toast.LENGTH_LONG).show();
    }

    /**
     * 高优先级通知，带「接听」按钮；通知本身不响铃，避免和微信来电铃声重叠
     */
    private static void showNotification(Context app, String name, boolean video) {
        try {
            var manager = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                return;
            }
            var channel = new NotificationChannel(CHANNEL, "微信来电播报",
                NotificationManager.IMPORTANCE_HIGH);
            channel.setDescription("微信来电时播报联系人并发通知");
            channel.setSound(null, null);
            channel.enableVibration(true);
            channel.setVibrationPattern(new long[]{0, 500, 300, 500, 300, 800});
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);

            var intent = new Intent(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_HOME);
            var contentIntent = PendingIntent.getActivity(app, 100, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            var answerIntent = new Intent(app, VoipActionReceiver.class)
                .setAction(VoipActionReceiver.ACTION_ANSWER);
            var answerPending = PendingIntent.getBroadcast(app, 101, answerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            var title = video ? "微信视频来电" : "微信语音来电";
            var who = name == null ? "" : name.trim();
            var body = who.isEmpty() ? "请按屏幕右下角绿色按钮接听"
                : who + " 来电，请按屏幕右下角绿色按钮接听";
            var notification = new Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(who.isEmpty() ? title : title + " · " + who)
                .setContentText(body)
                .setContentIntent(contentIntent)
                .setCategory(Notification.CATEGORY_CALL)
                .setPriority(Notification.PRIORITY_HIGH)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .addAction(new Notification.Action.Builder(
                    Icon.createWithResource(app, R.drawable.ic_launcher), "接听",
                    answerPending).build())
                .build();
            manager.notify(NOTIFICATION_ID, notification);
        } catch (Throwable e) {
            LogHelp.w(TAG, "voip notification failed: " + e.getMessage());
        }
    }
}



