package com.cdtubear.xpwechatcall.remote;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.cdtubear.xpwechatcall.trigger.BtProtocol;
import com.cdtubear.xpwechatcall.trigger.RootShell;
import com.cdtubear.xpwechatcall.trigger.TriggerApi;
import com.cdtubear.xpwechatcall.voip.VoipStore;
import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.comm.TriggerContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 双链路会话：TCP 与 BLE 共用同一套鉴权、去重、意图执行与状态推送。
 *
 * 多设备规则：
 * - 一台 ESP32 的 TCP + BLE 两条链路按 hello 的 uid 合并成一台设备；
 * - 最多 4 台设备，超过直接拒绝并回 limit，不静默踢人；
 * - 只有主控设备的 act 会执行，其他设备只读；
 * - 主控离线不自动移交，非主控操作回 primary_offline，必须由 App 手动切换。
 */
public final class RemoteSession {

    private static final String TAG = "XpWeChatCall";
    private static final int DEDUPE_MAX = 200;
    private static final int MAX_DEVICES = 4;
    /** 非主控离线超过 10 分钟从列表移除，释放名额；主控记录保留用于手动切换提示 */
    private static final long DEVICE_RETAIN_MS = 10 * 60 * 1000L;

    private static volatile RemoteSession sInstance;

    public static RemoteSession create(Context context) {
        synchronized (RemoteSession.class) {
            if (sInstance == null) {
                sInstance = new RemoteSession(context);
            }
            return sInstance;
        }
    }

    public static RemoteSession get() {
        return sInstance;
    }

    public static void destroy() {
        synchronized (RemoteSession.class) {
            var session = sInstance;
            sInstance = null;
            if (session != null) {
                session.shutdown();
            }
        }
    }

    private final Context app;
    private final String sess;
    private final ThreadPoolExecutor actions = new ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(8),
        r -> {
            var t = new Thread(r, "xp-remote-actions");
            t.setDaemon(true);
            return t;
        },
        new ThreadPoolExecutor.AbortPolicy());

    private final List<RemoteTransport> transports = new CopyOnWriteArrayList<>();
    private final List<RemoteTransport> authed = new CopyOnWriteArrayList<>();
    private final Map<String, Device> devices = new ConcurrentHashMap<>();
    private final Map<RemoteTransport, String> transportUid = new ConcurrentHashMap<>();
    private final Map<String, Result> results = new LinkedHashMap<>();
    private final Set<String> pending = new HashSet<>();
    private final Object lock = new Object();
    private final Object primaryLock = new Object();

    private int ev;
    private String lastFingerprint = "";
    private long lastPushAt;
    private volatile String deviceLabel = "";
    private String lastAct = "";
    private long lastActAt;
    private volatile String primaryUid = "";
    private volatile String primaryName = "";
    private volatile int controlEpoch;

    private RemoteSession(Context context) {
        this.app = context.getApplicationContext();
        this.sess = "s" + Integer.toHexString(new SecureRandom().nextInt());
        this.primaryUid = TriggerContract.remotePrimaryUid(app);
        this.primaryName = TriggerContract.remotePrimaryName(app);
        this.deviceLabel = primaryName;
    }

    public String sessId() {
        return sess;
    }

    public int eventSeq() {
        synchronized (lock) {
            return ev;
        }
    }

    public String deviceLabel() {
        if (!primaryName.isEmpty()) {
            return primaryName;
        }
        for (var device : devices.values()) {
            return device.display();
        }
        return deviceLabel;
    }

    public String lastAct() {
        return lastAct;
    }

    /** 链路接入（BLE 订阅成功或 TCP 握手前） */
    public void attach(RemoteTransport transport) {
        if (transport == null) {
            return;
        }
        transports.add(transport);
        LogHelp.i(TAG, "remote attach via=" + transport.name());
    }

    public void detach(RemoteTransport transport) {
        transports.remove(transport);
        authed.remove(transport);
        var uid = transportUid.remove(transport);
        if (uid != null) {
            var device = devices.get(uid);
            if (device != null) {
                device.links.remove(transport);
                device.lastSeen = System.currentTimeMillis();
            }
        }
        LogHelp.i(TAG, "remote detach via=" + transport.name());
    }

    /**
     * 链路真正可用（TCP 已握手 / BLE 已订阅）：补发 ready 与当前状态。
     */
    public void onTransportReady(RemoteTransport transport) {
        if (transport == null || !authed.contains(transport)) {
            return;
        }
        transport.send(readyFrame(transport));
        pushState();
    }

    public int readyCount() {
        var count = 0;
        for (var transport : transports) {
            if (transport.isReady()) {
                count++;
            }
        }
        return count;
    }

    /** 收到一帧，按类型路由 */
    public void onFrame(RemoteTransport transport, JSONObject frame) {
        if (frame == null) {
            return;
        }
        var type = frame.optString("t", "");
        switch (type) {
            case "hello":
                handleHello(transport, frame);
                return;
            case "act":
                handleAct(transport, frame);
                return;
            case "friends":
                handleFriends(transport, frame);
                return;
            case "ping":
                var pong = new JSONObject();
                try {
                    pong.put("t", "pong");
                    pong.put("ts", frame.optLong("ts", System.currentTimeMillis()));
                } catch (Exception ignored) {
                    // 忽略
                }
                transport.send(pong);
                return;
            case "pong":
                transport.onPong();
                return;
            default:
                LogHelp.w(TAG, "remote unknown frame via=" + transport.name()
                    + " t=" + type);
        }
    }

    private void handleHello(RemoteTransport transport, JSONObject frame) {
        if (!BtProtocol.authorized(app, frame)) {
            var err = frame("error");
            try {
                err.put("r", "unauthorized");
                err.put("message", "invalid token");
            } catch (Exception ignored) {
                // 忽略
            }
            transport.send(err);
            LogHelp.w(TAG, "remote hello rejected via=" + transport.name());
            return;
        }

        var boot = frame.optLong("boot", 0L);
        var dev = frame.optString("dev", "").trim();
        var alias = frame.optString("alias", "").trim();
        var fw = frame.optString("fw", "").trim();
        var uid = frame.optString("uid", "").trim();
        var legacy = uid.isEmpty();
        if (legacy) {
            // 旧固件没有 uid：用设备名 + boot 生成一个占位身份，
            // 这样同一台旧设备的 TCP/BLE 仍会合并；第二台旧固件直接拒绝。
            uid = "legacy:" + (dev.isEmpty() ? "unknown" : dev) + ":" + boot;
            if (devices.size() >= 1 && !devices.containsKey(uid)) {
                var err = frame("error");
                try {
                    err.put("r", "legacy_single");
                    err.put("message", "旧固件不支持多设备，请升级到 1.4.26");
                } catch (Exception ignored) {
                    // 忽略
                }
                transport.send(err);
                LogHelp.w(TAG, "legacy firmware rejected as second device");
                return;
            }
        }

        Device device;
        RemoteTransport replaced = null;
        synchronized (primaryLock) {
            pruneOfflineDevices();
            device = devices.get(uid);
            if (device == null && devices.size() >= MAX_DEVICES) {
                var err = frame("error");
                try {
                    err.put("r", "limit");
                    err.put("message", "最多允许 4 台设备");
                } catch (Exception ignored) {
                    // 忽略
                }
                transport.send(err);
                transport.close();
                LogHelp.w(TAG, "remote device rejected: limit (" + devices.size() + ")");
                return;
            }
            if (device == null) {
                device = new Device(uid);
                devices.put(uid, device);
            }
            // 同一 uid、同一链路重连：替换自己的旧连接，不清空另一条链路
            for (var other : device.links.keySet()) {
                if (other != transport && other.name().equals(transport.name())) {
                    replaced = other;
                    break;
                }
            }
            if (replaced != null) {
                device.links.remove(replaced);
                transportUid.remove(replaced);
                authed.remove(replaced);
                transports.remove(replaced);
            }
            device.boot = boot;
            device.dev = dev;
            device.alias = alias;
            device.fw = fw;
            device.legacy = legacy;
            device.lastSeen = System.currentTimeMillis();
            device.links.put(transport, System.currentTimeMillis());
            transportUid.put(transport, uid);
            if (!authed.contains(transport)) {
                authed.add(transport);
            }
            if (primaryUid.isEmpty()) {
                primaryUid = uid;
                primaryName = device.display();
                deviceLabel = primaryName;
                TriggerContract.setRemotePrimary(app, primaryUid, primaryName);
                controlEpoch++;
                LogHelp.i(TAG, "first device becomes primary: " + uid);
            }
            if (primaryUid.equals(uid)) {
                primaryName = device.display();
                deviceLabel = primaryName;
                TriggerContract.setRemotePrimary(app, primaryUid, primaryName);
            }
        }
        if (replaced != null) {
            // BLE 同一 MAC 的新连接已替换旧对象，close() 会断开当前 GATT 连接；
            // 只对 TCP 旧 socket 主动关闭，BLE 旧对象直接丢弃即可。
            if ("tcp".equals(replaced.name())) {
                replaced.close();
            }
        }

        transport.send(readyFrame(transport));
        pushState();
        LogHelp.i(TAG, "remote hello ok via=" + transport.name()
            + " uid=" + uid + " dev=" + dev + " fw=" + fw
            + " primary=" + primaryUid.equals(uid));
    }

    private JSONObject readyFrame(RemoteTransport transport) {
        return readyFrame(transportUid.get(transport));
    }

    private JSONObject readyFrame(String uid) {
        var out = new JSONObject();
        var isPrimary = uid != null && !uid.isEmpty() && uid.equals(primaryUid);
        try {
            out.put("t", "ready");
            out.put("sess", sess);
            out.put("bindVer", 2);
            out.put("ev", eventSeq());
            out.put("now", System.currentTimeMillis());
            out.put("state", RemoteState.snapshot(app));
            out.put("role", isPrimary ? "primary" : "secondary");
            out.put("primaryUid", primaryUid);
            out.put("primaryName", primaryName);
            out.put("epoch", controlEpoch);
            out.put("devices", devices.size());
        } catch (Exception ignored) {
            // 忽略
        }
        return out;
    }

    private void handleAct(RemoteTransport transport, JSONObject frame) {
        var uid = transportUid.get(transport);
        if (!authed.contains(transport) || uid == null) {
            transport.send(ackFrame(frame.optLong("seq", 0L), "unauthorized",
                transport.name()));
            return;
        }
        var seq = frame.optLong("seq", 0L);
        if (seq <= 0) {
            transport.send(ackFrame(0, "bad_request", transport.name()));
            return;
        }
        var sess = frame.optString("sess", "");
        var boot = frame.optLong("boot", 0L);
        if (!this.sess.equals(sess) || boot <= 0) {
            transport.send(ackFrame(seq, "unauthorized", transport.name()));
            return;
        }

        // 主控门禁：非主控只读，主控离线也不自动移交
        var deny = primaryDenyCode(uid);
        if (deny != null) {
            var detail = "primary_offline".equals(deny)
                ? "主控离线，请在 App 切换主控后再操作"
                : "当前由 " + primaryDisplay() + " 控制，本机只读";
            transport.send(ackFrame(seq, deny, transport.name()));
            transport.send(resFrame(seq, deny, 0, detail, transport.name()));
            LogHelp.w(TAG, "remote act denied uid=" + uid + " code=" + deny);
            return;
        }

        var cacheKey = uid + ":" + sess + ":" + boot + ":" + seq;

        Result cached;
        boolean inFlight;
        synchronized (lock) {
            cached = results.get(cacheKey);
            inFlight = cached == null && !pending.add(cacheKey);
        }
        if (cached != null) {
            // 双发/补发：不执行，直接把上次结果回过去
            transport.send(cached.ack);
            if (cached.res != null) {
                transport.send(cached.res);
            }
            return;
        }
        if (inFlight) {
            // 同一意图还在执行：只补 ack，避免 TCP/BLE 双链路各执行一次
            transport.send(ackFrame(seq, "ok", transport.name()));
            return;
        }

        var key = frame.optString("k", "");
        var ackCode = isKnownKey(key) ? "ok" : "bad_request";

        var ack = ackFrame(seq, ackCode, transport.name());
        transport.send(ack);
        if (!"ok".equals(ackCode)) {
            var res = resFrame(seq, ackCode, 0, "", transport.name());
            remember(cacheKey, ack, res);
            synchronized (lock) {
                pending.remove(cacheKey);
            }
            transport.send(res);
            return;
        }

        lastAct = key;
        lastActAt = System.currentTimeMillis();
        var actionEpoch = controlEpoch;
        try {
            actions.execute(() -> {
                if (!isStillPrimary(uid, actionEpoch)) {
                    // 排队期间 App 切换了主控：取消这条在途命令，避免二次接听/挂断
                    var res = resFrame(seq, "not_primary", 0,
                        "主控已切换，本机命令已取消", transport.name());
                    synchronized (lock) {
                        pending.remove(cacheKey);
                    }
                    transport.send(res);
                    LogHelp.w(TAG, "remote action cancelled after primary switch");
                    return;
                }
                var started = System.currentTimeMillis();
                var res = dispatch(key, frame);
                var cost = System.currentTimeMillis() - started;
                try {
                    res.put("t", "res");
                    res.put("seq", seq);
                    res.put("ms", cost);
                    res.put("via", transport.name());
                } catch (Exception ignored) {
                    // 忽略
                }
                remember(cacheKey, ack, res);
                synchronized (lock) {
                    pending.remove(cacheKey);
                }
                transport.send(res);
                pushState();
            });
        } catch (RejectedExecutionException e) {
            // 按键连按超过执行队列容量：不排队，直接回 busy，避免操作落到下一通电话
            var res = resFrame(seq, "busy", 0, "操作过快，请稍后再按", transport.name());
            remember(cacheKey, ack, res);
            synchronized (lock) {
                pending.remove(cacheKey);
            }
            transport.send(res);
            LogHelp.w(TAG, "remote action queue full, key=" + key);
        }
    }

    /** null 表示放行；否则返回 not_primary / primary_offline */
    private String primaryDenyCode(String uid) {
        var current = primaryUid;
        if (current.isEmpty()) {
            return "not_primary";
        }
        if (current.equals(uid)) {
            return null;
        }
        var primary = devices.get(current);
        if (primary == null || !primary.online()) {
            return "primary_offline";
        }
        return "not_primary";
    }

    private boolean isStillPrimary(String uid, int epoch) {
        synchronized (primaryLock) {
            return epoch == controlEpoch && uid.equals(primaryUid);
        }
    }

    private String primaryDisplay() {
        var name = primaryName;
        if (!name.isEmpty()) {
            return name;
        }
        var primary = devices.get(primaryUid);
        return primary == null ? (primaryUid.isEmpty() ? "另一台设备" : primaryUid)
            : primary.display();
    }

    /**
     * 网页绑定好友时按需拉取好友列表；只回复请求方，不广播。
     * 非主控也允许 friends，因为只读查询不改变手机状态。
     */
    private void handleFriends(RemoteTransport transport, JSONObject frame) {
        if (!authed.contains(transport)) {
            return;
        }
        var id = frame.optLong("id", 0L);
        var request = new JSONObject();
        try {
            request.put("offset", frame.optInt("offset", 0));
            request.put("limit", Math.min(frame.optInt("limit", 100), 200));
            request.put("keyword", frame.optString("keyword", ""));
        } catch (Exception ignored) {
            // 忽略
        }
        var result = TriggerApi.listFriends(app, request);
        var out = new JSONObject();
        try {
            out.put("t", "friends");
            out.put("id", id);
            out.put("ok", result.optBoolean("ok", false));
            if (result.optBoolean("ok", false)) {
                out.put("data", result.optJSONObject("data"));
            } else {
                out.put("error", result.optString("error", ""));
                out.put("detail", result.optString("detail", ""));
            }
        } catch (Exception ignored) {
            // 忽略
        }
        transport.send(out);
    }

    /** 定期检查状态指纹，变化即推送；无变化也每 10 秒补一帧，防止设备侧状态过期 */
    public void tick() {
        pruneOfflineDevices();
        if (readyCount() == 0) {
            return;
        }
        var now = System.currentTimeMillis();
        var fingerprint = RemoteState.fingerprint(app);
        if (fingerprint.equals(lastFingerprint) && now - lastPushAt < 10_000L) {
            return;
        }
        lastFingerprint = fingerprint;
        pushState();
    }

    /** 主动推一次状态；事件号递增 */
    public void pushState() {
        var frame = new JSONObject();
        int seq;
        synchronized (lock) {
            seq = ++ev;
        }
        lastPushAt = System.currentTimeMillis();
        try {
            frame.put("t", "state");
            frame.put("ev", seq);
            var snap = RemoteState.snapshot(app);
            frame.put("s", snap.optString("s", RemoteState.S_IDLE));
            frame.put("name", snap.optString("name", ""));
            frame.put("type", snap.optString("type", "video"));
            frame.put("surf", snap.optString("surf", ""));
            if (snap.has("last")) {
                frame.put("last", snap.optString("last", ""));
            }
        } catch (Exception ignored) {
            // 忽略
        }
        for (var transport : transports) {
            if (transport.isReady()) {
                transport.send(frame);
            }
        }
    }

    /**
     * App 手动切换主控：只允许当前在线设备；切换会递增 controlEpoch，
     * 已排队但尚未执行的动作会在执行前取消。
     */
    public JSONObject switchPrimary(String uid) {
        var out = new JSONObject();
        try {
            Device device;
            synchronized (primaryLock) {
                device = devices.get(uid);
                if (device == null) {
                    out.put("ok", false);
                    out.put("error", "not_found");
                    out.put("detail", "设备不存在");
                    return out;
                }
                if (!device.online()) {
                    out.put("ok", false);
                    out.put("error", "offline");
                    out.put("detail", "设备已离线，不能设为主控");
                    return out;
                }
                primaryUid = uid;
                primaryName = device.display();
                deviceLabel = primaryName;
                controlEpoch++;
                TriggerContract.setRemotePrimary(app, primaryUid, primaryName);
            }
            broadcastRole();
            pushState();
            out.put("ok", true);
            out.put("primaryUid", primaryUid);
            out.put("primaryName", primaryName);
            out.put("epoch", controlEpoch);
            LogHelp.i(TAG, "primary switched to " + uid + " epoch=" + controlEpoch);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", "internal");
                out.put("detail", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
                // 忽略
            }
        }
        return out;
    }

    private void broadcastRole() {
        var frame = new JSONObject();
        try {
            frame.put("t", "role");
            frame.put("primaryUid", primaryUid);
            frame.put("primaryName", primaryName);
            frame.put("epoch", controlEpoch);
        } catch (Exception ignored) {
            // 忽略
        }
        for (var transport : transports) {
            if (transport.isReady()) {
                transport.send(frame);
            }
        }
    }

    private void scheduleOutgoingFallbackClose(Context context, int attempt) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (RootShell.tapVideoHangup(context)) {
                LogHelp.i("XpWeChatCall", "outgoing fallback hangup tapped attempt=" + attempt);
                return;
            }
            if (attempt < 9) {
                scheduleOutgoingFallbackClose(context, attempt + 1);
            }
        }, attempt == 0 ? 2_000L : 1_000L);
    }

    private JSONObject dispatch(String key, JSONObject frame) {
        try {
            if ("C".equals(key)) {
                return map(TriggerApi.answerIncomingRemote(app), "accepted");
            }
            if ("D".equals(key)) {
                var voip = VoipStore.current(app);
                var state = voip == null ? "" : voip.optString("state", "");
                var incomingActive = TriggerContract.VS_RINGING.equals(state)
                    || TriggerContract.VS_ANSWERED.equals(state);
                var outgoingActive = RemoteState.hasActiveOutgoing(app);
                var voipStarted = voip == null ? 0L : voip.optLong("started_at", 0L);
                var outStarted = RemoteState.outgoingStartedAt(app);
                // 只有“来电比这次去电更晚”才按来电挂断；否则刚拨出去时残留的
                // 旧 RINGING/ANSWERED 会抢走 D，表现就是“有概率挂不断”。
                var incomingWins = incomingActive
                    && (!outgoingActive || voipStarted > outStarted + 1000L);
                if (outgoingActive && !incomingWins) {
                    TriggerApi.stopVoipAnnouncement(app);
                    RemoteState.requestOutgoingCancel(app);
                    // 锁屏时微信页面收不到点击：先用 root 唤醒解锁，再由微信进程点挂断。
                    new Thread(() -> RootShell.wakeAndUnlock(app), "xp-wake-outgoing").start();
                    // 页面 Hook 偶发未装载/页面还没画出来时的兜底：直接点红色挂断。
                    scheduleOutgoingFallbackClose(app, 0);
                    return result("cancelling", "正在结束未接通的呼叫");
                }
                if (incomingActive) {
                    return map(TriggerApi.endCurrentRemote(app), "closing");
                }
                return result("no_ring", "当前没有响铃或通话");
            }
            var wxid = frame.optString("wxid", "").trim();
            var type = frame.optString("type", TriggerContract.CALL_VIDEO);
            var name = frame.optString("name", "");
            var request = new JSONObject();
            request.put("wxid", wxid);
            if (wxid.isEmpty() && !name.isEmpty()) {
                request.put("name", name);
            }
            request.put("type", TriggerContract.CALL_VOICE.equals(type)
                ? TriggerContract.CALL_VOICE : TriggerContract.CALL_VIDEO);
            request.put("request_id", "rl_" + System.currentTimeMillis() + "_"
                + Integer.toHexString(new SecureRandom().nextInt() & 0xFFFF));
            request.put("_display", name);
            var response = TriggerApi.startCallRemote(app, request);
            if (response.optBoolean("ok", false)) {
                RemoteState.beginOutgoing(app, name,
                    request.optString("type", TriggerContract.CALL_VIDEO));
                return result("dialing", "正在发起通话");
            }
            return map(response, "dialing");
        } catch (Throwable e) {
            LogHelp.e(TAG, "remote dispatch failed: " + e.getMessage(), e);
            return result("internal", String.valueOf(e.getMessage()));
        }
    }

    private static JSONObject map(JSONObject response, String okCode) {
        var out = new JSONObject();
        try {
            var ok = response != null && response.optBoolean("ok", false);
            if (ok) {
                out.put("r", okCode);
                out.put("state", response.optString("state", ""));
                out.put("detail", "");
            } else {
                out.put("r", errorCode(response == null ? "internal"
                    : response.optString("error", "internal")));
                out.put("detail", response == null ? "" : response.optString("message", ""));
            }
        } catch (Exception ignored) {
            // 忽略
        }
        return out;
    }

    private static JSONObject result(String code, String detail) {
        var out = new JSONObject();
        try {
            out.put("r", code);
            out.put("detail", detail == null ? "" : detail);
        } catch (Exception ignored) {
            // 忽略
        }
        return out;
    }

    private static String errorCode(String error) {
        if (error == null) {
            return "internal";
        }
        switch (error) {
            case TriggerContract.E_NOT_RINGING:
                return "no_ring";
            case TriggerContract.E_BUSY:
                return "busy";
            case TriggerContract.E_DISABLED:
                return "disabled";
            case TriggerContract.E_FRIEND_NOT_FOUND:
            case TriggerContract.E_NOT_SYNCED:
                return "no_contact";
            case TriggerContract.E_RATE_LIMITED:
                return "rate_limited";
            case TriggerContract.E_UNAUTHORIZED:
                return "unauthorized";
            case TriggerContract.E_DEVICE_LOCKED:
                return "device_locked";
            case TriggerContract.E_TIMEOUT:
                return "timeout";
            default:
                return "internal";
        }
    }

    private static boolean isKnownKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        if ("C".equals(key) || "D".equals(key)) {
            return true;
        }
        if (key.length() == 1) {
            var ch = key.charAt(0);
            return ch >= '0' && ch <= '9';
        }
        return false;
    }

    private JSONObject ackFrame(long seq, String code, String via) {
        var out = new JSONObject();
        try {
            out.put("t", "ack");
            out.put("seq", seq);
            out.put("r", code);
            out.put("via", via);
        } catch (Exception ignored) {
            // 忽略
        }
        return out;
    }

    private static JSONObject resFrame(long seq, String code, long ms,
                                       String detail, String via) {
        var out = new JSONObject();
        try {
            out.put("t", "res");
            out.put("seq", seq);
            out.put("r", code);
            out.put("ms", ms);
            out.put("detail", detail == null ? "" : detail);
            out.put("via", via);
        } catch (Exception ignored) {
            // 忽略
        }
        return out;
    }

    private void remember(String key, JSONObject ack, JSONObject res) {
        synchronized (lock) {
            results.put(key, new Result(ack, res));
            while (results.size() > DEDUPE_MAX) {
                var iterator = results.keySet().iterator();
                if (iterator.hasNext()) {
                    iterator.next();
                    iterator.remove();
                }
            }
        }
    }

    private void shutdown() {
        actions.shutdownNow();
        transports.clear();
        authed.clear();
        transportUid.clear();
        devices.clear();
    }

    /** 设置页诊断用 */
    public JSONObject status() {
        var out = new JSONObject();
        var now = System.currentTimeMillis();
        try {
            out.put("sess", sess);
            out.put("ev", eventSeq());
            out.put("ready", readyCount());
            out.put("device", deviceLabel());
            out.put("device_count", devices.size());
            out.put("max_devices", MAX_DEVICES);
            out.put("primary_uid", primaryUid);
            out.put("primary_name", primaryName);
            out.put("control_epoch", controlEpoch);
            var primary = devices.get(primaryUid);
            var primaryOnline = primary != null && primary.online();
            out.put("primary_online", primaryOnline);
            out.put("primary_offline_ms", primary == null || primaryOnline
                ? -1 : now - primary.lastSeen);
            var tcp = 0;
            var ble = 0;
            var legacy = 0;
            for (var device : devices.values()) {
                if (device.legacy) {
                    legacy++;
                }
                for (var transport : device.links.keySet()) {
                    if (!transport.isReady()) {
                        continue;
                    }
                    if ("tcp".equals(transport.name())) {
                        tcp++;
                    } else {
                        ble++;
                    }
                }
            }
            out.put("tcp_ready", tcp);
            out.put("ble_ready", ble);
            out.put("legacy_count", legacy);
            out.put("devices", devicesJson(now));
            out.put("last_act", lastAct);
            out.put("last_act_ago_ms", lastActAt <= 0 ? -1 : now - lastActAt);
        } catch (Exception ignored) {
            // 忽略
        }
        return out;
    }

    private JSONArray devicesJson(long now) {
        var list = new ArrayList<Device>(devices.values());
        list.sort(Comparator
            .comparing((Device d) -> !d.uid.equals(primaryUid))
            .thenComparing((Device d) -> !d.online())
            .thenComparingLong(d -> -d.lastSeen));
        var array = new JSONArray();
        for (var device : list) {
            array.put(device.toJson(now, primaryUid));
        }
        return array;
    }

    /**
     * 非主控设备离线超过 10 分钟就移除，避免旧设备长期占满 4 个名额。
     * 主控记录保留，用于 App 显示“主控离线”并手动切换。
     */
    private void pruneOfflineDevices() {
        var now = System.currentTimeMillis();
        synchronized (primaryLock) {
            Iterator<Device> it = devices.values().iterator();
            while (it.hasNext()) {
                var device = it.next();
                if (device.uid.equals(primaryUid)) {
                    continue;
                }
                if (!device.online() && now - device.lastSeen > DEVICE_RETAIN_MS) {
                    it.remove();
                    LogHelp.i(TAG, "remove stale remote device: " + device.uid);
                }
            }
        }
    }

    private static String host(String peer) {
        var value = peer == null ? "" : peer;
        var colon = value.lastIndexOf(':');
        return colon > 0 ? value.substring(0, colon) : value;
    }

    private static JSONObject frame(String value) {
        var out = new JSONObject();
        try {
            out.put("t", value);
        } catch (Exception ignored) {
            // 忽略
        }
        return out;
    }

    private final class Device {
        final String uid;
        final long firstSeen = System.currentTimeMillis();
        final Map<RemoteTransport, Long> links = new ConcurrentHashMap<>();
        volatile long lastSeen = firstSeen;
        volatile long boot;
        volatile String dev = "";
        volatile String alias = "";
        volatile String fw = "";
        volatile boolean legacy;

        Device(String uid) {
            this.uid = uid;
        }

        boolean online() {
            for (var transport : links.keySet()) {
                if (transport.isReady()) {
                    return true;
                }
            }
            return false;
        }

        String display() {
            if (!alias.isEmpty()) {
                return alias;
            }
            if (!dev.isEmpty()) {
                return dev;
            }
            return uid;
        }

        JSONObject toJson(long now, String currentPrimary) {
            var out = new JSONObject();
            try {
                out.put("uid", uid);
                out.put("uid_tail", uid.length() <= 6 ? uid
                    : uid.substring(uid.length() - 6));
                out.put("dev", dev);
                out.put("alias", alias);
                out.put("name", display());
                out.put("fw", fw);
                out.put("boot", boot);
                out.put("legacy", legacy);
                out.put("online", online());
                out.put("primary", uid.equals(currentPrimary));
                out.put("connected_ms", now - firstSeen);
                out.put("last_seen_ms", now - lastSeen);
                var linkArray = new JSONArray();
                for (var entry : links.entrySet()) {
                    var link = new JSONObject();
                    var transport = entry.getKey();
                    link.put("via", transport.name());
                    link.put("ready", transport.isReady());
                    link.put("peer", transport.peer());
                    link.put("connected_ms", now - entry.getValue());
                    link.put("rtt_ms", transport.rttMs());
                    linkArray.put(link);
                }
                out.put("links", linkArray);
            } catch (Exception ignored) {
                // 忽略
            }
            return out;
        }
    }

    private static final class Result {
        final JSONObject ack;
        final JSONObject res;

        Result(JSONObject ack, JSONObject res) {
            this.ack = ack;
            this.res = res;
        }
    }
}
