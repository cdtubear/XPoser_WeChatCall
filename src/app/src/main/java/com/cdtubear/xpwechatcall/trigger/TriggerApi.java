package com.cdtubear.xpwechatcall.trigger;

import android.content.Context;

import com.cdtubear.xpwechatcall.BuildConfig;
import com.cdtubear.xpwechatcall.OutgoingGuard;
import com.cdtubear.xpwechatcall.remote.RemoteRuntime;
import com.cdtubear.xpwechatcall.remote.RemoteState;
import com.cdtubear.xpwechatcall.voip.VoipAnnouncer;
import com.cdtubear.xpwechatcall.voip.VoipStore;
import com.zgcwkj.comm.FriendIndex;
import com.zgcwkj.comm.FriendSync;
import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.comm.TriggerContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;

/**
 * 遥控触发核心逻辑
 *
 * 手机是唯一状态源：设备意图经 RemoteSession 落到这里，不再有 HTTP 入口。
 */
public final class TriggerApi {

    private static final String TAG = "XpWeChatCall";
    /** 旧版点击后播报去重（当前发起链路不再使用） */
    private static volatile String sLastOutgoingKey = "";
    private static volatile long sLastOutgoingAt;

    private TriggerApi() {
    }

    /**
     * 昵称 -> wxid
     */
    public static JSONObject resolve(Context context, JSONObject request) {
        var name = request == null ? "" : request.optString("name", "").trim();
        if (name.isEmpty()) {
            return error(TriggerContract.E_BAD_REQUEST, "name is required");
        }
        var fuzzy = request.optBoolean("fuzzy", true);
        var limit = request.optInt("limit", 20);
        var data = FriendIndex.resolve(context, name, fuzzy, limit);
        if (data == null) {
            return error(TriggerContract.E_NOT_SYNCED,
                "friends not synced, import friends in the app first");
        }
        return with(ok(), "data", data);
    }

    /**
     * 获取好友列表
     *
     * 参数：offset（默认 0）、limit（<= 0 表示全部）、keyword（可选）
     */
    public static JSONObject listFriends(Context context, JSONObject request) {
        var offset = request == null ? 0 : request.optInt("offset", 0);
        var limit = request == null ? 0 : request.optInt("limit", 0);
        var keyword = request == null ? "" : request.optString("keyword", "");
        return listFriends(context, offset, limit, keyword);
    }

    /**
     * 获取好友列表
     */
    public static JSONObject listFriends(Context context, int offset, int limit, String keyword) {
        var data = FriendIndex.list(context, offset, limit, keyword);
        if (data == null) {
            return error(TriggerContract.E_NOT_SYNCED,
                "friends not synced, import friends in the app first");
        }
        return with(ok(), "data", data);
    }

    /**
     * 遥控链路发起通话
     *
     * 只接受 wxid / name 与 type；不再接受 HTTP 回调、超时、pick_first 等旧参数。
     * 这里同步完成点击，失败会直接把错误回给设备；成功则先返回 ACCEPTED。
     */
    public static JSONObject startCallRemote(Context context, JSONObject request) {
        if (request == null) {
            return error(TriggerContract.E_BAD_REQUEST, "json body is required");
        }
        if (!RootShell.isWeChatInstalled(context)) {
            return error(TriggerContract.E_WECHAT_NOT_INSTALLED, "WeChat is not installed");
        }

        var type = normalizeType(request.optString("type", TriggerContract.CALL_VIDEO));
        if (type == null) {
            return error(TriggerContract.E_BAD_REQUEST, "type must be video or voice");
        }
        if (hasActiveCall(context)) {
            return error(TriggerContract.E_BUSY, "another call is in progress");
        }

        var id = request.optString("request_id", "").trim();
        if (id.isEmpty()) {
            id = newRequestId();
        } else if (!TriggerContract.isValidRequestId(id)) {
            return error(TriggerContract.E_BAD_REQUEST,
                "request_id allows A-Z a-z 0-9 _ . : - and max 64 chars");
        }
        var existing = TriggerStore.get(context, id);
        if (existing != null) {
            var response = ok();
            with(response, "request_id", id);
            with(response, "state", existing.optString("state", ""));
            with(response, "duplicate", true);
            with(response, "wxid", existing.optString("wxid", ""));
            with(response, "type", existing.optString("type", type));
            return response;
        }

        var wxid = request.optString("wxid", "").trim();
        var name = request.optString("name", "").trim();
        JSONArray candidates = null;
        if (wxid.isEmpty()) {
            if (name.isEmpty()) {
                return error(TriggerContract.E_BAD_REQUEST, "wxid or name is required");
            }
            var data = FriendIndex.resolve(context, name, true, 20);
            if (data == null) {
                return error(TriggerContract.E_NOT_SYNCED,
                    "friends not synced, import friends in the app first");
            }
            var list = data.optJSONArray("candidates");
            var count = data.optInt("count", 0);
            if (count <= 0 || list == null || list.length() == 0) {
                return error(TriggerContract.E_FRIEND_NOT_FOUND, "friend not found: " + name);
            }
            // 只有最高匹配分存在多个好友时才算重名；唯一精确匹配可以自动选中
            var topScore = list.optJSONObject(0).optInt("score", 0);
            var topCount = 0;
            for (var i = 0; i < list.length(); i++) {
                if (list.optJSONObject(i).optInt("score", 0) == topScore) {
                    topCount++;
                }
            }
            if (topCount > 1) {
                var body = new JSONObject();
                with(body, "candidates", list);
                return with(error(TriggerContract.E_FRIEND_AMBIGUOUS,
                    "multiple friends matched, specify wxid"), "data", body);
            }
            wxid = list.optJSONObject(0).optString("wxid", "");
            candidates = list;
        }
        if (!TriggerContract.isValidWxid(wxid)) {
            return error(TriggerContract.E_BAD_REQUEST, "invalid wxid");
        }

        // 同一联系人正在播报/拉起或刚拨出不足 3 秒，直接拒绝第二次发起。
        if (!OutgoingGuard.begin(wxid)) {
            return error(TriggerContract.E_BUSY, "same contact is already starting");
        }

        TriggerStore.create(context, id, wxid, type);
        LogHelp.i(TAG, "remote call id=" + id + " wxid=" + mask(wxid) + " type=" + type);
        // 快捷方式/遥控会紧接着做发起前播报，先预热 TTS，避免首个字等引擎初始化。
        VoipAnnouncer.prewarm(context);
        if (VoipAnnouncer.outgoingGateEnabled(context)) {
            var announceName = name;
            if (announceName.isEmpty()) {
                announceName = FriendIndex.displayName(context, wxid);
            }
            // 先完整播报，播完才拉起微信；开关关闭时这里不等待。
            VoipAnnouncer.announceOutgoingAndWait(context, announceName,
                TriggerContract.CALL_VIDEO.equals(type));
        }

        var launched = launch(context, id, wxid, type);
        if (launched != null) {
            OutgoingGuard.release(wxid);
            return launched;
        }
        OutgoingGuard.committed(wxid);
        TriggerStore.update(context, id, TriggerContract.S_LAUNCHED, "", "");

        var response = ok();
        with(response, "request_id", id);
        with(response, "state", TriggerContract.S_ACCEPTED);
        with(response, "wxid", wxid);
        with(response, "type", type);
        if (candidates != null) {
            with(response, "matched", candidates);
        }
        return response;
    }

    /**
     * 旧版：微信进程点击“视频/语音通话”成功后请求模块播报。
     * 1.3.18 起发起链路已改为“播报后再拨出”，本方法仅保留 Provider 兼容。
     */
    public static JSONObject announceOutgoing(Context context, JSONObject request) {
        if (context == null || request == null) {
            return error(TriggerContract.E_BAD_REQUEST, "invalid outgoing announce");
        }
        var wxid = request.optString("wxid", "").trim();
        var type = normalizeType(request.optString("type", TriggerContract.CALL_VIDEO));
        if (type == null) {
            type = TriggerContract.CALL_VIDEO;
        }
        var video = TriggerContract.CALL_VIDEO.equals(type);
        if (!TriggerContract.voipAnnounce(context) || !TriggerContract.voipSound(context)) {
            return ok();
        }
        var name = sanitizeName(request.optString("name", ""));
        if (name.isEmpty() && !wxid.isEmpty()) {
            name = FriendIndex.displayName(context, wxid);
        }
        var key = wxid + ":" + type;
        var now = System.currentTimeMillis();
        if (key.equals(sLastOutgoingKey) && now - sLastOutgoingAt < 2_000L) {
            LogHelp.i(TAG, "outgoing announce skipped duplicate " + key);
            return ok();
        }
        sLastOutgoingKey = key;
        sLastOutgoingAt = now;
        VoipAnnouncer.announceOutgoing(context, name, video);
        return ok();
    }

    /**
     * 微信通知消失（对方取消/本方挂断/接听切换）时立刻停播，
     * 不等 2.8 秒的“通话是否仍在”宽限期结束。
     */
    public static JSONObject stopVoipAnnouncement(Context context) {
        if (context == null) {
            return error(TriggerContract.E_BAD_REQUEST, "no context");
        }
        LogHelp.i(TAG, "stop voip announcement requested by wechat");
        VoipAnnouncer.stop(context);
        return ok();
    }

    /** 是否已有通话或正在发起的去电，避免设备连按两下开出第二通。 */
    private static boolean hasActiveCall(Context context) {
        if (RemoteState.hasActiveOutgoing(context)) {
            return true;
        }
        var voip = VoipStore.current(context);
        if (voip == null) {
            return false;
        }
        var state = voip.optString("state", "");
        return TriggerContract.VS_RINGING.equals(state)
            || TriggerContract.VS_ANSWERED.equals(state);
    }

    /**
     * 健康检查
     */
    public static JSONObject health(Context context) {
        var response = ok();
        try {
            response.put("module_version", BuildConfig.VERSION_NAME);
            response.put("enabled", TriggerContract.isEnabled(context));
            response.put("service_running", TriggerService.isRunning());
            response.put("remote_port", TriggerContract.REMOTE_PORT);
            response.put("tcp_connected", RemoteRuntime.tcpConnected());
            response.put("remote", TriggerService.remoteStatus());
            response.put("token_set", !TriggerContract.token(context).isEmpty());
            response.put("root", RootShell.cachedRootGranted());
            response.put("root_status", RootShell.cachedRootStatus());
            response.put("wechat_installed", RootShell.isWeChatInstalled(context));
            response.put("friends_count", FriendIndex.count(context));
            response.put("friends_synced_at", FriendSync.lastSyncTime(context));
            response.put("last_hook_report", TriggerContract.lastHookReport(context));
            response.put("auto_unlock", TriggerContract.autoUnlock(context));
            response.put("voip_announce", TriggerContract.voipAnnounce(context));
            response.put("voip_sound", TriggerContract.voipSound(context));
            response.put("voip_speaker", TriggerContract.voipSpeaker(context));
            var voip = VoipStore.current(context);
            response.put("voip_ringing", voip != null
                && TriggerContract.VS_RINGING.equals(voip.optString("state", "")));
            response.put("voip", voip == null ? JSONObject.NULL : voip);
            response.put("busy", hasActiveCall(context));
        } catch (Exception e) {
            return error(TriggerContract.E_INTERNAL, e.toString());
        }
        return response;
    }

    /**
     * 微信进程回传状态
     */
    public static JSONObject report(Context context, JSONObject request) {
        if (request == null) {
            return error(TriggerContract.E_BAD_REQUEST, "json body is required");
        }
        var id = request.optString("request_id", "").trim();
        var state = request.optString("state", "").trim();
        if (!TriggerContract.isValidRequestId(id)) {
            return error(TriggerContract.E_BAD_REQUEST, "invalid request_id");
        }
        // 正常步骤与 FAILED 都允许回传，方便微信进程报告点击失败
        if (!TriggerContract.isValidStep(state) && !TriggerContract.S_FAILED.equals(state)) {
            return error(TriggerContract.E_BAD_REQUEST, "invalid state");
        }
        var error = request.optString("error", "").trim();
        var detail = request.optString("detail", "").trim();
        var updated = TriggerStore.update(context, id, state, error, detail);
        if (updated == null) {
            return error(TriggerContract.E_NOT_FOUND, "request not found");
        }
        TriggerContract.setLastHookReport(context, System.currentTimeMillis());
        return with(ok(), "data", updated);
    }

    /**
     * 微信进程上报一通来电
     */
    public static JSONObject reportVoipIncoming(Context context, JSONObject request) {
        if (request == null) {
            return error(TriggerContract.E_BAD_REQUEST, "json body is required");
        }
        var id = request.optString("call_id", "").trim();
        if (!TriggerContract.isValidRequestId(id)) {
            return error(TriggerContract.E_BAD_REQUEST, "invalid call_id");
        }
        var name = sanitizeName(request.optString("name", ""));
        var type = normalizeType(request.optString("type", TriggerContract.CALL_VIDEO));
        if (type == null) {
            type = TriggerContract.CALL_VIDEO;
        }
        var started = request.optLong("started_at", System.currentTimeMillis());
        var now = System.currentTimeMillis();
        if (started <= 0 || started > now + 5000) {
            started = now;
        }
        var fresh = VoipStore.onIncoming(context, id, name, type, started);
        TriggerContract.setLastHookReport(context, now);
        if (fresh && TriggerContract.voipAnnounce(context)) {
            VoipAnnouncer.announce(context, name, type);
        } else if (!fresh
            && TriggerContract.VS_RINGING.equals(VoipStore.current(context).optString("state"))) {
            // 微信在响铃期间会重复发提醒通知，续命循环但不再重复播报
            VoipAnnouncer.refresh(context);
        }
        return with(ok(), "data", VoipStore.current(context));
    }

    /**
     * 微信进程上报接听 / 错过 / 结束
     */
    public static JSONObject reportVoipState(Context context, JSONObject request) {
        if (request == null) {
            return error(TriggerContract.E_BAD_REQUEST, "json body is required");
        }
        var id = request.optString("call_id", "").trim();
        var state = request.optString("state", "").trim();
        if (!TriggerContract.isValidRequestId(id)) {
            return error(TriggerContract.E_BAD_REQUEST, "invalid call_id");
        }
        if (!TriggerContract.isValidVoipState(state)) {
            return error(TriggerContract.E_BAD_REQUEST, "invalid state");
        }
        var detail = request.optString("detail", "").trim();
        if (detail.length() > 200) {
            detail = detail.substring(0, 200);
        }
        VoipStore.onState(context, id, state, detail);
        TriggerContract.setLastHookReport(context, System.currentTimeMillis());
        if (!TriggerContract.VS_RINGING.equals(state)) {
            VoipAnnouncer.stop(context);
        }
        return with(ok(), "data", VoipStore.current(context));
    }

    /**
     * 微信进程上报当前界面形态，供遥控诊断。
     */
    public static JSONObject reportVoipSurface(Context context, JSONObject request) {
        var id = request == null ? "" : request.optString("call_id", "").trim();
        var surface = request == null ? "" : request.optString("surface", "").trim();
        if (!TriggerContract.isValidRequestId(id) || surface.isEmpty()) {
            return error(TriggerContract.E_BAD_REQUEST, "invalid call_id or surface");
        }
        VoipStore.onSurface(context, id, surface);
        return with(ok(), "surface", surface);
    }

    /**
     * 微信进程轮询“取消未接通的去电”命令。
     *
     * @param since 上次看到取消请求的时间，只有更新的请求才返回 cancel=true
     */
    public static JSONObject pollOutgoingCancel(Context context, long since) {
        var at = RemoteState.cancelAt(context);
        var response = ok();
        with(response, "cancel", at > since && RemoteState.hasActiveOutgoing(context));
        with(response, "at", at);
        return response;
    }

    /**
     * 微信进程上报去电状态：ANSWERED / ENDED / CANCELLED。
     */
    public static JSONObject reportOutgoingState(Context context, JSONObject request) {
        var state = request == null ? "" : request.optString("state", "").trim();
        if (RemoteState.OUT_DIALING.equals(state)) {
            // 模块发起时已写入 DIALING，这里只确认
            return with(ok(), "state", state);
        }
        if (RemoteState.OUT_ANSWERED.equals(state)) {
            RemoteState.markOutgoing(context, state);
        } else if (RemoteState.OUT_ENDED.equals(state)
            || RemoteState.OUT_CANCELLED.equals(state)
            || RemoteState.OUT_ANSWERED.equals(state)) {
            // 去电接通、被取消或对方未接，立即停掉“正在打…”的播报，避免
            // 挂断/接通后还在念同一句。
            VoipAnnouncer.stop(context);
            if (RemoteState.OUT_ANSWERED.equals(state)) {
                RemoteState.markOutgoing(context, state);
            } else {
                RemoteState.markOutgoing(context, state);
                RemoteState.clearOutgoing(context);
            }
        } else {
            return error(TriggerContract.E_BAD_REQUEST, "invalid outgoing state");
        }
        return with(ok(), "state", state);
    }

    /**
     * 微信进程领取接听/挂断命令。返回 command 和 command_id，执行完必须 ack。
     */
    public static JSONObject claimVoipCommand(Context context, String callId) {
        var id = callId == null ? "" : callId.trim();
        if (!TriggerContract.isValidRequestId(id)) {
            return with(with(error(TriggerContract.E_BAD_REQUEST, "invalid call_id"),
                "command", ""), "command_id", "");
        }
        var claim = VoipStore.claimCommand(context, id);
        var response = ok();
        with(response, "command", claim == null ? "" : claim.command);
        with(response, "command_id", claim == null ? "" : claim.commandId);
        return response;
    }

    /**
     * 微信进程确认命令已经执行完，释放租约；旧 command_id 不允许 ACK 新命令。
     */
    public static JSONObject ackVoipCommand(Context context, JSONObject request) {
        var id = request == null ? "" : request.optString("call_id", "").trim();
        var commandId = request == null ? "" : request.optString("command_id", "").trim();
        if (!TriggerContract.isValidRequestId(id) || commandId.isEmpty()) {
            return error(TriggerContract.E_BAD_REQUEST, "invalid call_id or command_id");
        }
        return with(ok(), "acked", VoipStore.ackCommand(context, id, commandId));
    }

    /**
     * 接听当前来电
     *
     * 通过状态里写入 pending 命令，由微信进程轮询后点击界面「接听」，
     * 因此手机需要保持微信来电界面在前台（锁屏也可以）。
     */
    public static JSONObject answerIncomingRemote(Context context) {
        var id = VoipStore.requestAnswer(context, "");
        if (id == null) {
            var current = VoipStore.current(context);
            var response = error(TriggerContract.E_NOT_RINGING,
                "no incoming WeChat call is ringing");
            with(response, "state", current == null ? "" : current.optString("state", ""));
            return response;
        }
        LogHelp.i(TAG, "voip answer accepted id=" + id);
        return commandAccepted(context, id, "answer");
    }

    /**
     * 结束当前通话：响铃中自动拒接，已接通自动挂断。
     */
    public static JSONObject endCurrentRemote(Context context) {
        var current = VoipStore.current(context);
        var state = current == null ? "" : current.optString("state", "");
        String id;
        String action;
        if (TriggerContract.VS_RINGING.equals(state)) {
            id = VoipStore.requestReject(context, "");
            action = "reject";
        } else if (TriggerContract.VS_ANSWERED.equals(state)) {
            id = VoipStore.requestHangup(context, "");
            action = "hangup";
        } else {
            var response = error(TriggerContract.E_BUSY,
                "no ringing or connected WeChat call to end");
            with(response, "state", state);
            return response;
        }
        if (id == null) {
            var response = error(TriggerContract.E_BUSY,
                "no ringing or connected WeChat call to end");
            with(response, "state", state);
            return response;
        }
        LogHelp.i(TAG, "voip " + action + " accepted id=" + id);
        return commandAccepted(context, id, action);
    }

    private static JSONObject commandAccepted(Context context, String id, String action) {
        var response = ok();
        with(response, "call_id", id);
        with(response, "command_id", VoipStore.lastCommandId(context));
        with(response, "command_epoch", VoipStore.commandEpoch(context));
        with(response, "state", TriggerContract.S_ACCEPTED);
        with(response, "action", action);
        return response;
    }

    /**
     * 联系人名字做长度与控制字符过滤，避免异常文本进入通知与 TTS
     */
    private static String sanitizeName(String raw) {
        if (raw == null) {
            return "";
        }
        var value = raw.replaceAll("[\\p{Cntrl}\\r\\n]", "").trim();
        return value.length() <= 40 ? value : value.substring(0, 40);
    }

    /**
     * 同步点击微信发起通话；失败返回错误 JSON，成功返回 null。
     */
    private static JSONObject launch(Context context, String requestId, String wxid, String type) {
        try {
            if (!RootShell.hasRoot(context)) {
                return fail(context, requestId, TriggerContract.E_ROOT_DENIED,
                    "root is not granted");
            }
            if (TriggerContract.autoUnlock(context)) {
                if (!RootShell.wakeAndUnlock(context)) {
                    return fail(context, requestId, TriggerContract.E_DEVICE_LOCKED,
                        "device is still locked after wake/unlock attempt");
                }
            } else if (RootShell.isDeviceLocked(context)) {
                return fail(context, requestId, TriggerContract.E_DEVICE_LOCKED,
                    "device is locked and auto unlock is disabled");
            }
            var result = RootShell.launchWeChat(wxid, type, requestId);
            if (!result.ok) {
                return fail(context, requestId, TriggerContract.E_LAUNCH_BLOCKED,
                    shorten(result.output));
            }
            LogHelp.i(TAG, "wechat launched id=" + requestId);
            return null;
        } catch (Throwable e) {
            LogHelp.e(TAG, "launch failed: " + e.getMessage(), e);
            return fail(context, requestId, TriggerContract.E_INTERNAL, e.toString());
        }
    }

    private static JSONObject fail(Context context, String requestId, String error, String detail) {
        TriggerStore.update(context, requestId, TriggerContract.S_FAILED, error, detail);
        LogHelp.w(TAG, "trigger failed id=" + requestId + " error=" + error + " detail=" + detail);
        return error(error, detail == null ? "" : detail);
    }


    private static String normalizeType(String type) {
        var value = TriggerContract.lower(type);
        switch (value) {
            case "":
            case "video":
            case "视频":
            case "视频通话":
                return TriggerContract.CALL_VIDEO;
            case "voice":
            case "语音":
            case "语音通话":
                return TriggerContract.CALL_VOICE;
            default:
                return null;
        }
    }

    private static String newRequestId() {
        var random = new SecureRandom();
        return "xp_" + System.currentTimeMillis() + "_"
            + Integer.toHexString(random.nextInt() & 0xFFFFFF);
    }

    private static String shorten(String text) {
        if (text == null) {
            return "";
        }
        var value = text.replace('\n', ' ').replace('\r', ' ').trim();
        return value.length() <= 300 ? value : value.substring(0, 300);
    }

    private static String mask(String wxid) {
        if (wxid == null || wxid.length() <= 6) {
            return "***";
        }
        return wxid.substring(0, 3) + "***" + wxid.substring(wxid.length() - 3);
    }

    private static JSONObject ok() {
        var json = new JSONObject();
        try {
            json.put("ok", true);
        } catch (Exception ignored) {
            // 忽略
        }
        return json;
    }

    /**
     * 安全写入字段，避免链式 put 的受检异常
     */
    private static JSONObject with(JSONObject json, String key, Object value) {
        try {
            json.put(key, value);
        } catch (Exception ignored) {
            // 忽略
        }
        return json;
    }

    private static JSONObject error(String code, String message) {
        var json = new JSONObject();
        try {
            json.put("ok", false);
            json.put("error", code);
            json.put("message", message == null ? "" : message);
        } catch (Exception ignored) {
            // 忽略
        }
        return json;
    }
}
