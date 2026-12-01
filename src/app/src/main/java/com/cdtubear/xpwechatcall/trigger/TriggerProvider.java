package com.cdtubear.xpwechatcall.trigger;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.comm.TriggerContract;

import org.json.JSONObject;

/**
 * 微信进程与模块进程之间的内部通道
 *
 * 只允许微信进程调用（按调用 UID 校验），不再暴露旧的 HTTP 外部触发方法。
 * App 进程自身直接调用 TriggerApi，不经过 ContentProvider。
 */
public class TriggerProvider extends ContentProvider {

    private static final String TAG = "XpWeChatCall";
    private static final String WECHAT_PACKAGE = "com.tencent.mm";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        var context = getContext();
        if (context == null) {
            return bundle(error(TriggerContract.E_INTERNAL, "no context"));
        }
        try {
            // 只保留微信进程需要的内部方法
            if (TriggerContract.METHOD_REPORT.equals(method)) {
                if (!isFromWeChat()) {
                    LogHelp.w(TAG, "reject report from uid=" + Binder.getCallingUid());
                    return bundle(error(TriggerContract.E_UNAUTHORIZED, "only WeChat can report"));
                }
                var request = parse(arg);
                if (request == null) {
                    return bundle(error(TriggerContract.E_BAD_REQUEST, "invalid json"));
                }
                return bundle(TriggerApi.report(context, request));
            }

            // 微信进程读取模块开关，避免它读到自己的 SharedPreferences
            if (TriggerContract.METHOD_VOIP_CONFIG.equals(method)) {
                if (!isFromWeChat()) {
                    LogHelp.w(TAG, "reject config from uid=" + Binder.getCallingUid());
                    return bundle(error(TriggerContract.E_UNAUTHORIZED, "only WeChat can read config"));
                }
                var config = new Bundle();
                config.putBoolean("announce", TriggerContract.voipAnnounce(context));
                config.putBoolean("sound", TriggerContract.voipSound(context));
                config.putBoolean("speaker", TriggerContract.voipSpeaker(context));
                return config;
            }

            // 微信进程通知模块：按键已成功点击视频/语音通话
            if (TriggerContract.METHOD_VOIP_ANNOUNCE_OUTGOING.equals(method)) {
                if (!isFromWeChat()) {
                    LogHelp.w(TAG, "reject outgoing announce from uid=" + Binder.getCallingUid());
                    return bundle(error(TriggerContract.E_UNAUTHORIZED, "only WeChat can announce"));
                }
                var payload = parse(arg);
                if (payload == null) {
                    return bundle(error(TriggerContract.E_BAD_REQUEST, "invalid json"));
                }
                return bundle(TriggerApi.announceOutgoing(context, payload));
            }

            // 微信进程通知模块：来电通知已消失，立即停止播报
            if (TriggerContract.METHOD_VOIP_STOP_ANNOUNCE.equals(method)) {
                if (!isFromWeChat()) {
                    LogHelp.w(TAG, "reject stop announce from uid=" + Binder.getCallingUid());
                    return bundle(error(TriggerContract.E_UNAUTHORIZED, "only WeChat can stop"));
                }
                return bundle(TriggerApi.stopVoipAnnouncement(context));
            }

            // 微信进程专用的来电通道，不要求遥控总开关与 Token
            if (TriggerContract.METHOD_VOIP_INCOMING.equals(method)
                || TriggerContract.METHOD_VOIP_STATE.equals(method)
                || TriggerContract.METHOD_VOIP_POLL.equals(method)
                || TriggerContract.METHOD_VOIP_ACK.equals(method)
                || TriggerContract.METHOD_VOIP_SURFACE.equals(method)
                || TriggerContract.METHOD_VOIP_OUTGOING_POLL.equals(method)
                || TriggerContract.METHOD_VOIP_OUTGOING_STATE.equals(method)) {
                if (!isFromWeChat()) {
                    LogHelp.w(TAG, "reject voip call from uid=" + Binder.getCallingUid());
                    return bundle(error(TriggerContract.E_UNAUTHORIZED, "only WeChat can call"));
                }
                if (TriggerContract.METHOD_VOIP_POLL.equals(method)) {
                    var result = TriggerApi.claimVoipCommand(context, arg);
                    var command = new Bundle();
                    command.putString("command", result.optString("command", ""));
                    command.putString("command_id", result.optString("command_id", ""));
                    return command;
                }
                if (TriggerContract.METHOD_VOIP_ACK.equals(method)) {
                    var ack = parse(arg);
                    return bundle(ack == null
                        ? error(TriggerContract.E_BAD_REQUEST, "invalid json")
                        : TriggerApi.ackVoipCommand(context, ack));
                }
                if (TriggerContract.METHOD_VOIP_SURFACE.equals(method)) {
                    var surface = parse(arg);
                    return bundle(surface == null
                        ? error(TriggerContract.E_BAD_REQUEST, "invalid json")
                        : TriggerApi.reportVoipSurface(context, surface));
                }
                if (TriggerContract.METHOD_VOIP_OUTGOING_POLL.equals(method)) {
                    long since = 0L;
                    try {
                        since = arg == null ? 0L : Long.parseLong(arg.trim());
                    } catch (NumberFormatException ignored) {
                        since = 0L;
                    }
                    var cancel = new Bundle();
                    var result = TriggerApi.pollOutgoingCancel(context, since);
                    cancel.putBoolean("cancel", result.optBoolean("cancel", false));
                    cancel.putLong("at", result.optLong("at", 0L));
                    return cancel;
                }
                if (TriggerContract.METHOD_VOIP_OUTGOING_STATE.equals(method)) {
                    var outgoing = parse(arg);
                    return bundle(outgoing == null
                        ? error(TriggerContract.E_BAD_REQUEST, "invalid json")
                        : TriggerApi.reportOutgoingState(context, outgoing));
                }
                var payload = parse(arg);
                if (payload == null) {
                    return bundle(error(TriggerContract.E_BAD_REQUEST, "invalid json"));
                }
                if (TriggerContract.METHOD_VOIP_INCOMING.equals(method)) {
                    return bundle(TriggerApi.reportVoipIncoming(context, payload));
                }
                return bundle(TriggerApi.reportVoipState(context, payload));
            }

            return bundle(error(TriggerContract.E_NOT_FOUND, "unknown method"));
        } catch (Throwable e) {
            LogHelp.e(TAG, "provider call failed: " + e.getMessage(), e);
            return bundle(error(TriggerContract.E_INTERNAL, e.toString()));
        }
    }

    private boolean isFromWeChat() {
        try {
            var packages = getContext().getPackageManager()
                .getPackagesForUid(Binder.getCallingUid());
            if (packages != null) {
                for (var pkg : packages) {
                    if (WECHAT_PACKAGE.equals(pkg)) {
                        return true;
                    }
                }
            }
        } catch (Throwable e) {
            LogHelp.e(TAG, "check wechat uid failed: " + e.getMessage(), e);
        }
        return false;
    }

    private static JSONObject parse(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            return new JSONObject(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static Bundle bundle(JSONObject json) {
        var bundle = new Bundle();
        bundle.putString("result", json == null ? "{}" : json.toString());
        return bundle;
    }

    private static JSONObject error(String code, String message) {
        var json = new JSONObject();
        try {
            json.put("ok", false);
            json.put("error", code);
            json.put("message", message);
        } catch (Exception ignored) {
            // 忽略
        }
        return json;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
