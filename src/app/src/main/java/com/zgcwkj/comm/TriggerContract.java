package com.zgcwkj.comm;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * 遥控链路共享契约
 *
 * 模块 App 进程与微信进程（Hook）都需要用到方法名、状态和配置键，
 * 因此放在 comm 包中，避免两边各写一份常量。
 */
public final class TriggerContract {

    /** ContentProvider 授权标识，与 AndroidManifest 保持一致 */
    public static final String AUTHORITY = "com.cdtubear.xpwechatcall.trigger";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY);
    /** 命令变更通知 URI：微信进程用 ContentObserver 立即领取新命令 */
    public static final Uri VOIP_URI = CONTENT_URI.buildUpon().appendPath("voip").build();

    /** 遥控链路日志标签与端口 */
    public static final String TAG_REMOTE = "XpRemote";
    public static final int REMOTE_PORT = 8791;

    /** 微信进程内部回传结果的方法名 */
    public static final String METHOD_REPORT = "report_result";
    /** 微信进程回传来电事件、接听结果，以及轮询接听命令 */
    public static final String METHOD_VOIP_INCOMING = "report_voip_incoming";
    public static final String METHOD_VOIP_STATE = "report_voip_state";
    public static final String METHOD_VOIP_POLL = "poll_voip_command";
    /** 微信进程执行完接听/拒接/挂断后确认命令，允许模块进程清理租约 */
    public static final String METHOD_VOIP_ACK = "ack_voip_command";
    /** 微信进程上报当前界面形态：full / banner / mini */
    public static final String METHOD_VOIP_SURFACE = "report_voip_surface";
    /** 微信进程轮询“取消未接通的去电”命令 */
    public static final String METHOD_VOIP_OUTGOING_POLL = "poll_outgoing_cancel";
    /** 微信进程上报去电状态：DIALING / ANSWERED / ENDED / CANCELLED */
    public static final String METHOD_VOIP_OUTGOING_STATE = "report_outgoing_state";
    /** 微信进程读取模块开关：voice announce / sound / speaker */
    public static final String METHOD_VOIP_CONFIG = "get_voip_config";
    /** 旧版点击后播报接口；1.3.18 起发起链路不再调用，仅保留兼容 */
    public static final String METHOD_VOIP_ANNOUNCE_OUTGOING = "announce_voip_outgoing";
    /** 微信进程通知模块：来电已消失，立即停止播报（不等终态上报） */
    public static final String METHOD_VOIP_STOP_ANNOUNCE = "stop_voip_announce";
    /** 模块 App 向微信主进程广播：取消尚未接通的去电 */
    public static final String ACTION_OUTGOING_CANCEL =
        "com.cdtubear.xpwechatcall.action.OUTGOING_CANCEL";
    /** 模块包名，用于区分微信进程与模块 App 进程 */
    public static final String MODULE_PACKAGE = "com.cdtubear.xpwechatcall";

    /** 微信进程回传结果时使用的请求标识 */
    public static final String EXTRA_REQUEST_ID = "xp_request_id";

    /** 通话类型 */
    public static final String CALL_VIDEO = "video";
    public static final String CALL_VOICE = "voice";

    /** 请求状态 */
    public static final String S_ACCEPTED = "ACCEPTED";
    public static final String S_LAUNCHED = "LAUNCHED";
    public static final String S_CHAT_OPENED = "CHAT_OPENED";
    public static final String S_PANEL_OPENED = "PANEL_OPENED";
    public static final String S_CALL_MENU_OPENED = "CALL_MENU_OPENED";
    public static final String S_SUCCESS = "SUCCESS";
    public static final String S_FAILED = "FAILED";

    /** 来电状态 */
    public static final String VS_RINGING = "RINGING";
    public static final String VS_ANSWERED = "ANSWERED";
    public static final String VS_MISSED = "MISSED";
    public static final String VS_ENDED = "ENDED";
    public static final String VS_ANSWER_FAILED = "ANSWER_FAILED";
    public static final String VS_REJECTED = "REJECTED";

    /** 接听 / 拒绝 / 挂断命令，供微信进程轮询 */
    public static final String COMMAND_ANSWER = "answer";
    public static final String COMMAND_REJECT = "reject";
    public static final String COMMAND_HANGUP = "hangup";

    /** 错误码 */
    public static final String E_UNAUTHORIZED = "UNAUTHORIZED";
    public static final String E_DISABLED = "DISABLED";
    public static final String E_RATE_LIMITED = "RATE_LIMITED";
    public static final String E_BAD_REQUEST = "BAD_REQUEST";
    public static final String E_BUSY = "BUSY";
    public static final String E_NOT_FOUND = "NOT_FOUND";
    public static final String E_EXPIRED = "RESULT_EXPIRED";
    public static final String E_FRIEND_NOT_FOUND = "FRIEND_NOT_FOUND";
    public static final String E_FRIEND_AMBIGUOUS = "FRIEND_AMBIGUOUS";
    public static final String E_NOT_SYNCED = "NOT_SYNCED";
    public static final String E_WECHAT_NOT_INSTALLED = "WECHAT_NOT_INSTALLED";
    public static final String E_MODULE_INACTIVE = "MODULE_INACTIVE";
    public static final String E_ROOT_DENIED = "ROOT_DENIED";
    public static final String E_LAUNCH_BLOCKED = "LAUNCH_BLOCKED";
    public static final String E_DEVICE_LOCKED = "DEVICE_LOCKED";
    public static final String E_CHAT_OPEN_FAILED = "CHAT_OPEN_FAILED";
    public static final String E_CALL_BUTTON_NOT_FOUND = "CALL_BUTTON_NOT_FOUND";
    public static final String E_TIMEOUT = "TIMEOUT";
    public static final String E_INTERNAL = "INTERNAL";
    public static final String E_BT_UNAVAILABLE = "BT_UNAVAILABLE";
    public static final String E_NOT_RINGING = "NOT_RINGING";
    public static final String E_ANSWER_FAILED = "ANSWER_FAILED";

    /** 配置存储 */
    private static final String PREFS = "trigger_config";
    public static final String K_ENABLED = "enabled";
    public static final String K_TOKEN = "token";
    public static final String K_AUTO_UNLOCK = "auto_unlock";
    public static final String K_LAST_HOOK_REPORT = "last_hook_report";
    /** 多设备主控：持久化主控设备 uid，重启后仍由同一台设备控制 */
    public static final String K_REMOTE_PRIMARY_UID = "remote_primary_uid";
    /** 主控显示名缓存，主控离线时列表仍可读 */
    public static final String K_REMOTE_PRIMARY_NAME = "remote_primary_name";

    /** 微信来电播报 */
    public static final String K_VOIP_ANNOUNCE = "voip_announce";
    /** 微信来电播报声音：关闭后仍发通知，但不播报、不响提示音 */
    public static final String K_VOIP_SOUND = "voip_sound";
    /** 接通后自动切扬声器：仅在声音总开关打开时生效 */
    public static final String K_VOIP_SPEAKER = "voip_speaker";
    /** 发起通话前完整播报：开启后播完才真正拨出，关闭后直接拨出 */
    public static final String K_OUTGOING_ANNOUNCE_BEFORE = "outgoing_announce_before";

    /** 兼容升级前的蓝牙开关；新设计里 BLE 与遥控服务同开关，只用于迁移 */
    private static final String K_BT_ENABLED_LEGACY = "bt_enabled";

    /** 默认值：默认关闭，开启后启动 TCP 遥控与 BLE 常驻 */
    public static final boolean DEF_ENABLED = false;
    public static final boolean DEF_AUTO_UNLOCK = true;
    public static final boolean DEF_VOIP_ANNOUNCE = true;
    public static final boolean DEF_VOIP_SOUND = true;
    public static final boolean DEF_VOIP_SPEAKER = true;
    public static final boolean DEF_OUTGOING_ANNOUNCE_BEFORE = true;

    private TriggerContract() {
    }

    public static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * 微信进程读不到模块的 trigger_config，必须走 Provider 取开关。
     * 模块 App 进程仍直接读自己的 SharedPreferences。
     */
    private static Bundle voipConfig(Context context) {
        if (context == null || MODULE_PACKAGE.equals(context.getPackageName())) {
            return null;
        }
        try {
            return context.getContentResolver().call(CONTENT_URI,
                METHOD_VOIP_CONFIG, null, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean configBoolean(Bundle config, String key, boolean fallback) {
        if (config != null && config.containsKey(key)) {
            return config.getBoolean(key, fallback);
        }
        return fallback;
    }

    public static boolean isEnabled(Context context) {
        var prefs = prefs(context);
        // 旧版本只有 BLE 开关的用户，升级后自动迁移到统一的遥控开关。
        if (!prefs.contains(K_ENABLED) && prefs.getBoolean(K_BT_ENABLED_LEGACY, false)) {
            prefs.edit().putBoolean(K_ENABLED, true).apply();
        }
        return prefs.getBoolean(K_ENABLED, DEF_ENABLED);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(K_ENABLED, enabled).commit();
    }

    public static boolean voipAnnounce(Context context) {
        var config = voipConfig(context);
        if (config != null) {
            return configBoolean(config, "announce", DEF_VOIP_ANNOUNCE);
        }
        return prefs(context).getBoolean(K_VOIP_ANNOUNCE, DEF_VOIP_ANNOUNCE);
    }

    public static void setVoipAnnounce(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(K_VOIP_ANNOUNCE, enabled).commit();
    }

    public static boolean voipSound(Context context) {
        var config = voipConfig(context);
        if (config != null) {
            return configBoolean(config, "sound", DEF_VOIP_SOUND);
        }
        return prefs(context).getBoolean(K_VOIP_SOUND, DEF_VOIP_SOUND);
    }

    public static void setVoipSound(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(K_VOIP_SOUND, enabled).commit();
    }

    public static boolean voipSpeaker(Context context) {
        var config = voipConfig(context);
        if (config != null) {
            return configBoolean(config, "speaker", DEF_VOIP_SPEAKER);
        }
        return prefs(context).getBoolean(K_VOIP_SPEAKER, DEF_VOIP_SPEAKER);
    }

    public static void setVoipSpeaker(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(K_VOIP_SPEAKER, enabled).commit();
    }

    public static boolean outgoingAnnounceBeforeCall(Context context) {
        return prefs(context).getBoolean(K_OUTGOING_ANNOUNCE_BEFORE,
            DEF_OUTGOING_ANNOUNCE_BEFORE);
    }

    public static void setOutgoingAnnounceBeforeCall(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(K_OUTGOING_ANNOUNCE_BEFORE, enabled).commit();
    }

    public static boolean autoUnlock(Context context) {
        return prefs(context).getBoolean(K_AUTO_UNLOCK, DEF_AUTO_UNLOCK);
    }

    public static void setAutoUnlock(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(K_AUTO_UNLOCK, enabled).commit();
    }

    public static long lastHookReport(Context context) {
        return prefs(context).getLong(K_LAST_HOOK_REPORT, 0L);
    }

    public static void setLastHookReport(Context context, long time) {
        prefs(context).edit().putLong(K_LAST_HOOK_REPORT, time).apply();
    }

    /** 当前主控设备 uid；空表示还没有设备完成首次 hello */
    public static String remotePrimaryUid(Context context) {
        var value = prefs(context).getString(K_REMOTE_PRIMARY_UID, "");
        return value == null ? "" : value;
    }

    public static String remotePrimaryName(Context context) {
        var value = prefs(context).getString(K_REMOTE_PRIMARY_NAME, "");
        return value == null ? "" : value;
    }

    public static void setRemotePrimary(Context context, String uid, String name) {
        prefs(context).edit()
            .putString(K_REMOTE_PRIMARY_UID, uid == null ? "" : uid)
            .putString(K_REMOTE_PRIMARY_NAME, name == null ? "" : name)
            .commit();
    }

    /**
     * 读取 Token，首次访问时自动生成并持久化
     */
    public static synchronized String token(Context context) {
        var prefs = prefs(context);
        var token = prefs.getString(K_TOKEN, "");
        if (token != null && !token.isEmpty()) {
            return token;
        }
        token = newToken();
        prefs.edit().putString(K_TOKEN, token).commit();
        return token;
    }

    public static String newToken() {
        var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.encodeToString(bytes,
            Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    /**
     * 状态优先级，用于防止旧状态覆盖新状态
     */
    public static int stateRank(String state) {
        if (state == null) {
            return 0;
        }
        switch (state) {
            case S_ACCEPTED:
                return 1;
            case S_LAUNCHED:
                return 2;
            case S_CHAT_OPENED:
                return 3;
            case S_PANEL_OPENED:
                return 4;
            case S_CALL_MENU_OPENED:
                return 5;
            case S_SUCCESS:
                return 6;
            case S_FAILED:
                return 99;
            default:
                return 0;
        }
    }

    public static boolean isTerminal(String state) {
        return S_SUCCESS.equals(state) || S_FAILED.equals(state);
    }

    /**
     * 判断状态字符串是否合法，避免 Hook 回传任意内容
     */
    public static boolean isValidStep(String state) {
        var rank = stateRank(state);
        return rank > 0 && rank < 99;
    }

    /**
     * 规范化请求标识，非法字符直接拒绝
     */
    public static boolean isValidRequestId(String id) {
        return id != null && id.matches("[A-Za-z0-9_.:-]{1,64}");
    }

    /**
     * 是否是合法的来电状态，避免 Hook 回传任意内容
     */
    public static boolean isValidVoipState(String state) {
        if (state == null) {
            return false;
        }
        switch (state) {
            case VS_RINGING:
            case VS_ANSWERED:
            case VS_MISSED:
            case VS_ENDED:
            case VS_ANSWER_FAILED:
            case VS_REJECTED:
                return true;
            default:
                return false;
        }
    }

    /**
     * 规范化 wxid，限制可用字符，防止拼接到 root 命令时被注入
     */
    public static boolean isValidWxid(String wxid) {
        return wxid != null && wxid.matches("[A-Za-z0-9_.@-]{1,128}");
    }

    /**
     * 提取 JSON 中的字符串并转小写
     */
    public static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
