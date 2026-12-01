package com.cdtubear.xpwechatcall.remote;

import android.content.Context;

import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.comm.TriggerContract;

import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 遥控运行时：一个会话、一条 TCP 主链路、一个 250ms 状态巡检。
 *
 * BLE 链路由 BluetoothTriggerManager 在连接/订阅时 attach 到同一会话。
 */
public final class RemoteRuntime {

    private static final String TAG = TriggerContract.TAG_REMOTE;
    private static final long TICK_MS = 250L;

    private static volatile RemoteRuntime instance;

    private final RemoteSession session;
    private final RemoteLinkServer server;
    private final ScheduledExecutorService ticker;

    private RemoteRuntime(RemoteSession session, RemoteLinkServer server,
                          ScheduledExecutorService ticker) {
        this.session = session;
        this.server = server;
        this.ticker = ticker;
    }

    public static synchronized void start(Context context) {
        if (instance != null) {
            return;
        }
        var app = context.getApplicationContext();
        var session = RemoteSession.create(app);
        var server = new RemoteLinkServer(session);
        var ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "xp-remote-tick");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleWithFixedDelay(() -> {
            try {
                session.tick();
            } catch (Throwable e) {
                LogHelp.w(TAG, "remote tick failed: " + e.getMessage());
            }
        }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
        var started = server.start();
        instance = new RemoteRuntime(session, server, ticker);
        if (!started) {
            LogHelp.w(TAG, "remote tcp 8791 start failed; BLE fallback remains active");
        } else {
            LogHelp.i(TAG, "remote runtime started");
        }
    }

    public static synchronized void stop() {
        var runtime = instance;
        instance = null;
        if (runtime == null) {
            return;
        }
        runtime.server.stop();
        runtime.ticker.shutdownNow();
        RemoteSession.destroy();
        LogHelp.i(TAG, "remote runtime stopped");
    }

    public static RemoteSession session() {
        var runtime = instance;
        return runtime == null ? null : runtime.session;
    }

    public static boolean tcpConnected() {
        var runtime = instance;
        return runtime != null && runtime.server.isConnected();
    }

    /** App 手动切换主控；只允许当前在线设备 */
    public static JSONObject switchPrimary(String uid) {
        var runtime = instance;
        if (runtime == null) {
            var out = new JSONObject();
            try {
                out.put("ok", false);
                out.put("error", "not_running");
                out.put("detail", "遥控服务未启动");
            } catch (Exception ignored) {
                // 忽略
            }
            return out;
        }
        return runtime.session.switchPrimary(uid);
    }

    public static JSONObject status() {
        var out = new JSONObject();
        var runtime = instance;
        if (runtime == null) {
            return out;
        }
        try {
            out.put("tcp_port", RemoteLinkServer.PORT);
            out.put("tcp_connected", runtime.server.isConnected());
            out.put("tcp_count", runtime.server.tcpCount());
            out.put("tcp_ready", runtime.server.tcpReadyCount());
            out.put("tcp_peer", runtime.server.peer());
            out.put("tcp_peers", runtime.server.peers());
            out.put("session", runtime.session.status());
        } catch (Exception ignored) {
            // 忽略
        }
        return out;
    }
}
