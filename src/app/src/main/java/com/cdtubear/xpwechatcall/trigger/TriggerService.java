package com.cdtubear.xpwechatcall.trigger;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.graphics.drawable.Icon;

import com.zgcwkj.comm.ConfigHelp;
import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.comm.TriggerContract;
import com.cdtubear.xpwechatcall.R;
import com.cdtubear.xpwechatcall.TriggerSettingsActivity;
import com.cdtubear.xpwechatcall.remote.RemoteRuntime;
import com.cdtubear.xpwechatcall.voip.VoipAnnouncer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 遥控前台服务
 *
 * TCP 8791 为主链路，BLE 常驻兜底；不再提供旧的 HTTP 8790 外部触发接口。
 */
public class TriggerService extends Service {

    public static final String ACTION_START = "com.cdtubear.xpwechatcall.action.TRIGGER_START";
    public static final String ACTION_STOP = "com.cdtubear.xpwechatcall.action.TRIGGER_STOP";

    private static final String TAG = "XpWeChatCall";
    private static final String CHANNEL = "trigger_service";
    private static final int NOTIFICATION_ID = 0x5850;
    private static final int RESTART_REQUEST_CODE = 0x5851;
    private static final long RESTART_DELAY_MS = 3000L;
    private static final String HEARTBEAT_FILE = "service_heartbeat";
    private static final long HEARTBEAT_INTERVAL_MS = 30_000L;

    private static volatile boolean sRunning;
    private static volatile BluetoothTriggerManager sBluetooth;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            writeHeartbeat();
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
        }
    };
    private final Runnable keepAliveRunnable = new Runnable() {
        @Override
        public void run() {
            RootShell.protectWeChat(TriggerService.this);
            handler.postDelayed(this, 60_000L);
        }
    };

    private long lastHeartbeat;

    public static boolean isRunning() {
        return sRunning;
    }

    public static boolean isBluetoothRunning() {
        var bluetooth = sBluetooth;
        return bluetooth != null && bluetooth.isRunning();
    }

    public static boolean isBluetoothAdvertising() {
        var bluetooth = sBluetooth;
        return bluetooth != null && bluetooth.isAdvertising();
    }

    public static int bluetoothConnectedCount() {
        var bluetooth = sBluetooth;
        return bluetooth == null ? 0 : bluetooth.connectedCount();
    }

    public static JSONArray bluetoothDevices() {
        var bluetooth = sBluetooth;
        return bluetooth == null ? new JSONArray() : bluetooth.deviceDetails();
    }

    public static String bluetoothLastCommand() {
        var bluetooth = sBluetooth;
        return bluetooth == null ? "" : bluetooth.lastCommand();
    }

    public static String bluetoothLastResult() {
        var bluetooth = sBluetooth;
        return bluetooth == null ? "" : bluetooth.lastResult();
    }

    public static JSONObject remoteStatus() {
        var status = RemoteRuntime.status();
        var bluetooth = sBluetooth;
        if (bluetooth != null) {
            try {
                status.put("ble", bluetooth.remoteStatus());
            } catch (Throwable ignored) {
                // 诊断字段失败不影响主流程
            }
        }
        return status;
    }

    /** App 手动把一台在线设备设为主控 */
    public static JSONObject switchRemotePrimary(String uid) {
        return RemoteRuntime.switchPrimary(uid);
    }

    public static void start(Context context) {
        var intent = new Intent(context, TriggerService.class).setAction(ACTION_START);
        context.startForegroundService(intent);
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, TriggerService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        LogHelp.init(new File(getFilesDir(), "logs"), ConfigHelp.isLogEnabled(this));
        createChannel();
        // 服务常驻时先预热 TTS，第一通“发起前播报”不需要等引擎初始化。
        VoipAnnouncer.prewarm(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            // 通知栏「停止」是用户的明确意图：关闭总开关，避免看门狗又把服务拉起。
            TriggerContract.setEnabled(this, false);
            cancelRestart(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        cancelRestart(this);
        if (!TriggerContract.isEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (sRunning) {
            // 看门狗/系统重复投递 START 时不能重建 RemoteRuntime 和 BLE，
            // 否则每次广播都会让 TCP/BLE 短暂断开，期间 C/D 无法下发。
            writeHeartbeat();
            refreshNotification();
            return START_STICKY;
        }
        if (sBluetooth == null) {
            sBluetooth = new BluetoothTriggerManager(this);
            sBluetooth.setStatusListener(() -> handler.post(this::refreshNotification));
        }
        // 遥控主链路：TCP 8791 常驻，BLE 在连接后挂到同一会话。
        RemoteRuntime.start(this);
        startForegroundCompat();
        RootShell.checkRootAsync(this);
        sRunning = true;
        writeHeartbeat();
        handler.removeCallbacks(heartbeatRunnable);
        handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS);
        startBluetooth();
        refreshNotification();
        // 延迟 5 秒等 root 检测结果，再周期性维持微信的待机白名单。
        handler.removeCallbacks(keepAliveRunnable);
        handler.postDelayed(keepAliveRunnable, 5000L);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        handler.removeCallbacks(heartbeatRunnable);
        handler.removeCallbacks(keepAliveRunnable);
        var bluetooth = sBluetooth;
        if (bluetooth != null) {
            bluetooth.destroy();
        }
        sBluetooth = null;
        RemoteRuntime.stop();
        LogHelp.i(TAG, "trigger service stopped");
        super.onDestroy();
    }

    /**
     * 用户从最近任务划掉 App 时，用闹钟做一次兜底重启。
     *
     * 系统内存回收由 START_STICKY 处理；强行停止和 OEM 清理由 root 看门狗处理。
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        scheduleRestart(this);
        super.onTaskRemoved(rootIntent);
    }

    private static void scheduleRestart(Context context) {
        if (!TriggerContract.isEnabled(context)) {
            return;
        }
        try {
            var manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (manager == null) {
                return;
            }
            var intent = new Intent(context, TriggerService.class).setAction(ACTION_START);
            var pending = PendingIntent.getForegroundService(context, RESTART_REQUEST_CODE,
                intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            var at = System.currentTimeMillis() + RESTART_DELAY_MS;
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || manager.canScheduleExactAlarms()) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            }
            LogHelp.i(TAG, "trigger service restart scheduled");
        } catch (Throwable e) {
            LogHelp.w(TAG, "schedule trigger restart failed: " + e.getMessage());
        }
    }

    private static void cancelRestart(Context context) {
        try {
            var manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (manager == null) {
                return;
            }
            var intent = new Intent(context, TriggerService.class).setAction(ACTION_START);
            var pending = PendingIntent.getForegroundService(context, RESTART_REQUEST_CODE,
                intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            manager.cancel(pending);
            pending.cancel();
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /**
     * Android 14+ 需要显式声明前台服务类型；BLE 常驻，因此固定带 connectedDevice。
     */
    private void startForegroundCompat() {
        var notification = buildNotification(buildStatusText());
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification);
            return;
        }
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            | ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        try {
            startForeground(NOTIFICATION_ID, notification, type);
        } catch (Throwable e) {
            LogHelp.w(TAG, "startForeground with connectedDevice failed: " + e.getMessage());
            startForeground(NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        }
    }

    private void startBluetooth() {
        var bluetooth = sBluetooth;
        if (bluetooth == null) {
            bluetooth = new BluetoothTriggerManager(this);
            bluetooth.setStatusListener(() -> handler.post(this::refreshNotification));
            sBluetooth = bluetooth;
        }
        if (!bluetooth.isRunning()) {
            var ok = bluetooth.start();
            LogHelp.i(TAG, "bluetooth trigger start " + (ok ? "ok" : "failed"));
        }
        refreshNotification();
    }

    /**
     * 写入心跳文件，供 root 看门狗判断服务是否还活着。
     */
    private void writeHeartbeat() {
        lastHeartbeat = System.currentTimeMillis();
        try (var out = new FileOutputStream(new File(getFilesDir(), HEARTBEAT_FILE))) {
            out.write(String.valueOf(lastHeartbeat).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable e) {
            LogHelp.w(TAG, "write heartbeat failed: " + e.getMessage());
        }
    }

    private String buildStatusText() {
        var tcp = RemoteRuntime.tcpConnected();
        var ble = sBluetooth;
        var text = new StringBuilder();
        text.append(tcp ? "遥控 TCP 已连接" : "遥控 TCP 等待");
        if (ble != null && ble.isRunning()) {
            text.append(" · BLE ");
            if (ble.isAdvertising()) {
                text.append("广播中");
            } else {
                text.append("已启动");
            }
            var connected = ble.connectedCount();
            if (connected > 0) {
                text.append(" ").append(connected);
            }
        } else {
            text.append(" · BLE 启动中");
        }
        return text.toString();
    }

    private void refreshNotification() {
        updateNotification(buildStatusText());
    }

    private void createChannel() {
        var manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        var channel = new NotificationChannel(CHANNEL, "遥控服务",
            NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("保持 TCP 遥控与蓝牙兜底链路运行");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        var open = new Intent(this, TriggerSettingsActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        var contentIntent = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        var stopIntent = PendingIntent.getService(this, 1,
            new Intent(this, TriggerService.class).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("微信快捷通话 · 遥控服务")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_launcher), "停止", stopIntent).build())
            .build();
    }

    private void updateNotification(String text) {
        var manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        manager.notify(NOTIFICATION_ID, buildNotification(text));
    }
}
