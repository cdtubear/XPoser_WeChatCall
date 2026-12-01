package com.cdtubear.xpwechatcall.remote;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import com.cdtubear.xpwechatcall.voip.VoipStore;
import com.zgcwkj.comm.TriggerContract;

import org.json.JSONObject;

/**
 * 手机侧唯一的通话状态影子。
 *
 * 由来电（VoipStore）与去电（模块发起的呼叫）合并成一份状态，
 * 只通过 RemoteSession 推送给遥控器；遥控器不持有 call_id。
 */
public final class RemoteState {

    public static final String S_IDLE = "IDLE";
    public static final String S_RINGING = "RINGING";
    public static final String S_ANSWERED = "ANSWERED";
    public static final String S_DIALING = "DIALING";

    public static final String OUT_DIALING = "DIALING";
    public static final String OUT_ANSWERED = "ANSWERED";
    public static final String OUT_ENDED = "ENDED";
    public static final String OUT_CANCELLED = "CANCELLED";

    private static final String PREFS = "remote_state";
    private static final long OUT_DIALING_TTL_MS = 45_000L;
    private static final long OUT_ANSWERED_TTL_MS = 180_000L;
    private static final String K_CANCEL_AT = "cancel_at";
    private static final String K_OUT_NAME = "out_name";
    private static final String K_OUT_TYPE = "out_type";
    private static final String K_OUT_STARTED = "out_started";
    private static final String K_OUT_STATE = "out_state";

    private RemoteState() {
    }

    public static synchronized JSONObject snapshot(Context context) {
        var json = new JSONObject();
        var prefs = prefs(context);
        var cancelAt = prefs.getLong(K_CANCEL_AT, 0L);
        var now = System.currentTimeMillis();
        if (cancelAt > 0 && now - cancelAt > 8000L) {
            // D 键取消超时：微信进程可能没执行，主动清空，避免一直显示去电中
            clearOutgoing(context);
            prefs = prefs(context);
        }
        var voip = VoipStore.current(context);
        var vState = voip == null ? "" : voip.optString("state", "");
        var state = S_IDLE;
        var name = "";
        var type = TriggerContract.CALL_VIDEO;
        var surface = "";
        var last = "";

        // 先取去电：去电是用户刚发起的意图，优先于可能残留的旧来电状态。
        var outState = prefs.getString(K_OUT_STATE, "");
        var outName = prefs.getString(K_OUT_NAME, "");
        var outType = prefs.getString(K_OUT_TYPE, TriggerContract.CALL_VIDEO);
        var started = prefs.getLong(K_OUT_STARTED, 0L);
        var outFresh = started > 0
            && System.currentTimeMillis() - started <= (OUT_ANSWERED.equals(outState)
                ? OUT_ANSWERED_TTL_MS : OUT_DIALING_TTL_MS);
        var voipStarted = voip == null ? 0L : voip.optLong("started_at", 0L);
        var incomingActive = TriggerContract.VS_RINGING.equals(vState)
            || TriggerContract.VS_ANSWERED.equals(vState);
        // 只有“来电晚于这次去电”才让来电优先，避免旧响铃把新去电压住；
        // 反过来，去电结束后漏报终态时，新来电也能把旧 ANSWERED 顶掉。
        var incomingWins = incomingActive && voipStarted > started + 1000L;

        if (outFresh && !incomingWins && OUT_DIALING.equals(outState)) {
            state = S_DIALING;
            name = outName;
            type = outType;
        } else if (outFresh && !incomingWins && OUT_ANSWERED.equals(outState)) {
            state = S_ANSWERED;
            name = outName;
            type = outType;
        } else if (TriggerContract.VS_RINGING.equals(vState)) {
            state = S_RINGING;
            name = voip.optString("name", "");
            type = voip.optString("type", TriggerContract.CALL_VIDEO);
            surface = voip.optString("surface", "");
        } else if (TriggerContract.VS_ANSWERED.equals(vState)) {
            state = S_ANSWERED;
            name = voip.optString("name", "");
            type = voip.optString("type", TriggerContract.CALL_VIDEO);
            surface = voip.optString("surface", "");
        } else if (TriggerContract.VS_MISSED.equals(vState)
            || TriggerContract.VS_ENDED.equals(vState)
            || TriggerContract.VS_REJECTED.equals(vState)) {
            last = vState;
        }
        try {
            json.put("s", state);
            json.put("name", name);
            json.put("type", type);
            json.put("surf", surface);
            if (!last.isEmpty()) {
                json.put("last", last);
            }
        } catch (Exception ignored) {
            // 忽略序列化错误
        }
        return json;
    }

    /** 指纹：只要状态/名字/类型/形态变化就推送一次 */
    public static synchronized String fingerprint(Context context) {
        var snap = snapshot(context);
        return snap.optString("s", "")
            + "|" + snap.optString("name", "")
            + "|" + snap.optString("type", "")
            + "|" + snap.optString("surf", "")
            + "|" + snap.optString("last", "");
    }

    public static synchronized void beginOutgoing(Context context,
                                                  String name, String type) {
        var editor = prefs(context).edit()
            .putString(K_OUT_NAME, name == null ? "" : name)
            .putString(K_OUT_TYPE, type == null ? TriggerContract.CALL_VIDEO : type)
            .putString(K_OUT_STATE, OUT_DIALING)
            .putLong(K_OUT_STARTED, System.currentTimeMillis())
            .remove(K_CANCEL_AT);
        editor.apply();
    }

    public static synchronized void markOutgoing(Context context, String state) {
        var prefs = prefs(context);
        var clean = state == null ? "" : state.trim();
        if (OUT_DIALING.equals(clean) || OUT_ANSWERED.equals(clean)) {
            // 每次状态推进都刷新时间：长通话不会因为 180 秒 TTL 掉回 IDLE
            prefs.edit()
                .putString(K_OUT_STATE, clean)
                .putLong(K_OUT_STARTED, System.currentTimeMillis())
                .remove(K_CANCEL_AT)
                .apply();
            return;
        }
        if (OUT_ENDED.equals(clean) || OUT_CANCELLED.equals(clean)) {
            clearOutgoing(context);
        }
    }

    public static synchronized void clearOutgoing(Context context) {
        var prefs = prefs(context);
        prefs.edit()
            .remove(K_OUT_NAME)
            .remove(K_OUT_STATE)
            .remove(K_OUT_STARTED)
            .remove(K_CANCEL_AT)
            .apply();
    }

    /** D 键在“已发起但未接通”时写入取消时间，供微信进程轮询 */
    public static synchronized void requestOutgoingCancel(Context context) {
        var at = System.currentTimeMillis();
        prefs(context).edit().putLong(K_CANCEL_AT, at).apply();
        try {
            var uri = TriggerContract.CONTENT_URI.buildUpon().appendPath("voip").build();
            context.getContentResolver().notifyChange(uri, null);
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            // 微信有多个进程，只有持有 VideoActivity 的主进程能点挂断。
            // 广播让主进程立即处理，避免子进程把状态清成 IDLE 但界面还在拨。
            var intent = new Intent(TriggerContract.ACTION_OUTGOING_CANCEL);
            intent.setPackage("com.tencent.mm");
            intent.putExtra("cancel_at", at);
            context.sendBroadcast(intent);
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    public static synchronized boolean hasActiveOutgoing(Context context) {
        var prefs = prefs(context);
        var state = prefs.getString(K_OUT_STATE, "");
        var started = prefs.getLong(K_OUT_STARTED, 0L);
        if (started <= 0) {
            return false;
        }
        var ttl = OUT_ANSWERED.equals(state) ? OUT_ANSWERED_TTL_MS : OUT_DIALING_TTL_MS;
        if (System.currentTimeMillis() - started > ttl) {
            return false;
        }
        return OUT_DIALING.equals(state) || OUT_ANSWERED.equals(state);
    }

    /** 去电开始时间，用于和可能残留的旧来电状态比较先后 */
    public static synchronized long outgoingStartedAt(Context context) {
        return prefs(context).getLong(K_OUT_STARTED, 0L);
    }

    public static synchronized long cancelAt(Context context) {
        return prefs(context).getLong(K_CANCEL_AT, 0L);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
