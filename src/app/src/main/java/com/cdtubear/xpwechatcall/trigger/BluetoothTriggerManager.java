package com.cdtubear.xpwechatcall.trigger;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import com.cdtubear.xpwechatcall.remote.RemoteRuntime;
import com.cdtubear.xpwechatcall.remote.RemoteSession;
import com.cdtubear.xpwechatcall.remote.RemoteTransport;
import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.comm.TriggerContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 蓝牙触发管理器
 *
 * 手机作为 BLE 外设（GATT Server）广播 Nordic UART Service。外部设备
 * 连接后向 RX 特征写入 UTF-8 JSON 帧，手机通过 TX 特征 Notify 返回
 * ready/state/ack/res。BLE 与 TCP 8791 共用同一个 RemoteSession，
 * 去重键为 (sess, boot, seq)。
 */
@SuppressLint("MissingPermission")
public final class BluetoothTriggerManager {

    private static final String TAG = "XpWeChatCall";

    /** 状态变化回调，供前台服务刷新通知 */
    public interface StatusListener {
        void onStatusChanged();
    }

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** 每个连接的指令缓冲，按设备地址隔离 */
    private final Map<String, StringBuilder> buffers = new ConcurrentHashMap<>();
    /** 当前连接的设备 */
    private final Map<String, BluetoothDevice> connected = new ConcurrentHashMap<>();
    /** 已订阅 TX Notify 的设备地址 */
    private final Set<String> subscribed = ConcurrentHashMap.newKeySet();
    /** 每个连接的遥控传输适配器 */
    private final Map<String, BleTransport> remoteTransports = new ConcurrentHashMap<>();
    /** 每个连接的 MTU，默认 23 */
    private final Map<String, Integer> mtuMap = new ConcurrentHashMap<>();
    /** 连接建立时间，用于展示连接时长 */
    private final Map<String, Long> connectedAt = new ConcurrentHashMap<>();
    /** 最近一次通过 Token 校验的指令时间 */
    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();
    /** 每个连接成功执行的指令数量 */
    private final Map<String, Integer> commandCount = new ConcurrentHashMap<>();
    /** 每个连接最近执行的指令动作 */
    private final Map<String, String> lastCommandByDevice = new ConcurrentHashMap<>();

    private BluetoothManager bluetoothManager;
    private BluetoothAdapter adapter;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattServer server;
    private BluetoothGattCharacteristic txCharacteristic;

    private volatile boolean running;
    private volatile boolean advertising;
    private volatile boolean receiverRegistered;
    private volatile StatusListener statusListener;
    private volatile String lastCommand = "";
    private volatile String lastResult = "";

    public BluetoothTriggerManager(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setStatusListener(StatusListener listener) {
        this.statusListener = listener;
    }

    public boolean isRunning() {
        return running;
    }

    public boolean isAdvertising() {
        return advertising;
    }

    public int connectedCount() {
        return connected.size();
    }

    public String lastCommand() {
        return lastCommand;
    }

    public String lastResult() {
        return lastResult;
    }

    /**
     * 已连接设备的详细信息，供设置页列表展示
     *
     * 返回字段：name / address / bonded / connected_seconds / mtu /
     * subscribed / command_count / last_command / last_seen_seconds
     */
    public JSONArray deviceDetails() {
        var array = new JSONArray();
        var now = System.currentTimeMillis();
        for (var entry : connected.entrySet()) {
            var address = entry.getKey();
            var device = entry.getValue();
            try {
                var item = new JSONObject();
                item.put("name", BtProtocol.deviceLabel(device));
                item.put("address", address);
                item.put("bonded", isBonded(device));
                var since = connectedAt.getOrDefault(address, now);
                item.put("connected_seconds", Math.max(0, (now - since) / 1000));
                item.put("mtu", mtuMap.getOrDefault(address, 23));
                item.put("subscribed", subscribed.contains(address));
                item.put("command_count", commandCount.getOrDefault(address, 0));
                item.put("last_command", lastCommandByDevice.getOrDefault(address, ""));
                var seen = lastSeen.getOrDefault(address, 0L);
                item.put("last_seen_seconds", seen <= 0 ? -1 : Math.max(0, (now - seen) / 1000));
                array.put(item);
            } catch (Exception ignored) {
                // 忽略单个设备的序列化失败
            }
        }
        return array;
    }

    /**
     * 启动 GATT Server 和广播
     *
     * @return 是否成功启动（蓝牙关闭、无权限或不支持 BLE 时返回 false）
     */
    public synchronized boolean start() {
        if (running) {
            return true;
        }
        registerAdapterReceiver();
        bluetoothManager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bluetoothManager == null) {
            LogHelp.w(TAG, "bluetooth manager unavailable");
            return false;
        }
        adapter = bluetoothManager.getAdapter();
        if (adapter == null) {
            LogHelp.w(TAG, "bluetooth adapter unavailable");
            return false;
        }
        if (!context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            LogHelp.w(TAG, "BLE not supported");
            return false;
        }
        if (!hasPermissions()) {
            LogHelp.w(TAG, "bluetooth permissions not granted");
            return false;
        }
        if (!adapter.isEnabled()) {
            LogHelp.w(TAG, "bluetooth is disabled");
            return false;
        }

        try {
            server = bluetoothManager.openGattServer(context, gattCallback);
            if (server == null) {
                LogHelp.w(TAG, "openGattServer returned null");
                return false;
            }
            if (!server.addService(buildService())) {
                LogHelp.w(TAG, "addService failed");
                closeServer();
                return false;
            }
            running = true;
            startAdvertising();
            notifyStatus();
            LogHelp.i(TAG, "bluetooth trigger started");
            return true;
        } catch (Throwable e) {
            LogHelp.e(TAG, "bluetooth start failed: " + e.getMessage(), e);
            closeServer();
            running = false;
            notifyStatus();
            return false;
        }
    }

    /**
     * 停止 GATT Server 和广播
     */
    public synchronized void stop() {
        stopInternal(true);
    }

    /**
     * 服务销毁时调用：停止并释放工作线程
     */
    public synchronized void destroy() {
        stopInternal(true);
        worker.shutdownNow();
    }

    private synchronized void stopInternal(boolean unregister) {
        running = false;
        advertising = false;
        stopAdvertising();
        closeServer();
        buffers.clear();
        connected.clear();
        subscribed.clear();
        var session = RemoteRuntime.session();
        if (session != null) {
            for (var transport : remoteTransports.values()) {
                session.detach(transport);
            }
        }
        remoteTransports.clear();
        mtuMap.clear();
        connectedAt.clear();
        lastSeen.clear();
        commandCount.clear();
        lastCommandByDevice.clear();
        txCharacteristic = null;
        if (unregister) {
            unregisterAdapterReceiver();
        }
        notifyStatus();
        LogHelp.i(TAG, "bluetooth trigger stopped");
    }

    private boolean hasPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true;
        }
        return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED
            && context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private BluetoothGattService buildService() {
        var service = new BluetoothGattService(BtProtocol.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY);
        var rx = new BluetoothGattCharacteristic(BtProtocol.RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE
                | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE);
        var tx = new BluetoothGattCharacteristic(BtProtocol.TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ);
        tx.addDescriptor(new BluetoothGattDescriptor(BtProtocol.CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
        service.addCharacteristic(rx);
        service.addCharacteristic(tx);
        txCharacteristic = tx;
        return service;
    }

    private void startAdvertising() {
        try {
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) {
                LogHelp.w(TAG, "BLE advertiser unavailable");
                return;
            }
            var settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .setConnectable(true)
                .setTimeout(0)
                .build();
            var data = new AdvertiseData.Builder()
                .addServiceUuid(new ParcelUuid(BtProtocol.SERVICE_UUID))
                .setIncludeDeviceName(false)
                .build();
            var scanResponse = new AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build();
            advertiser.startAdvertising(settings, data, scanResponse, advertiseCallback);
        } catch (Throwable e) {
            LogHelp.e(TAG, "startAdvertising failed: " + e.getMessage(), e);
        }
    }

    private void stopAdvertising() {
        try {
            if (advertiser != null) {
                advertiser.stopAdvertising(advertiseCallback);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        advertiser = null;
    }

    private void closeServer() {
        try {
            if (server != null) {
                server.clearServices();
                server.close();
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        server = null;
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            advertising = true;
            notifyStatus();
            LogHelp.i(TAG, "BLE advertising started");
        }

        @Override
        public void onStartFailure(int errorCode) {
            advertising = false;
            notifyStatus();
            LogHelp.w(TAG, "BLE advertising failed: " + errorCode);
        }
    };

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            var address = BtProtocol.deviceAddress(device);
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected.put(address, device);
                connectedAt.put(address, System.currentTimeMillis());
                commandCount.putIfAbsent(address, 0);
                var transport = new BleTransport(address, device);
                remoteTransports.put(address, transport);
                var session = RemoteRuntime.session();
                if (session != null) {
                    session.attach(transport);
                }
                LogHelp.i(TAG, "BLE connected: " + BtProtocol.deviceLabel(device));
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected.remove(address);
                buffers.remove(address);
                subscribed.remove(address);
                mtuMap.remove(address);
                connectedAt.remove(address);
                lastSeen.remove(address);
                commandCount.remove(address);
                lastCommandByDevice.remove(address);
                var transport = remoteTransports.remove(address);
                var session = RemoteRuntime.session();
                if (transport != null && session != null) {
                    session.detach(transport);
                }
                LogHelp.i(TAG, "BLE disconnected: " + BtProtocol.deviceLabel(device));
            }
            notifyStatus();
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                                                 BluetoothGattCharacteristic characteristic,
                                                 boolean preparedWrite, boolean responseNeeded,
                                                 int offset, byte[] value) {
            var success = false;
            if (BtProtocol.RX_UUID.equals(characteristic.getUuid())) {
                success = handleWrite(device, value);
            }
            if (responseNeeded && server != null) {
                server.sendResponse(device, requestId,
                    success ? BluetoothGatt.GATT_SUCCESS : BluetoothGatt.GATT_FAILURE,
                    offset, value);
            }
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                                             BluetoothGattDescriptor descriptor,
                                             boolean preparedWrite, boolean responseNeeded,
                                             int offset, byte[] value) {
            if (BtProtocol.CCCD_UUID.equals(descriptor.getUuid())) {
                var address = BtProtocol.deviceAddress(device);
                if (value != null && value.length > 0
                    && (value[0] == 0x01 || value[0] == 0x02)) {
                    subscribed.add(address);
                    // 设备此刻才真正能收 Notify：补发 ready 和当前状态
                    var transport = remoteTransports.get(address);
                    var session = RemoteRuntime.session();
                    if (transport != null && session != null) {
                        session.onTransportReady(transport);
                        // CCCD 回调内立即 notify 可能被协议栈拒绝；稍后重发一次 ready。
                        new Handler(Looper.getMainLooper()).postDelayed(() -> {
                            var laterSession = RemoteRuntime.session();
                            var laterTransport = remoteTransports.get(address);
                            if (laterSession != null && laterTransport != null) {
                                laterSession.onTransportReady(laterTransport);
                            }
                        }, 400);
                    }
                } else {
                    subscribed.remove(address);
                }
            }
            if (responseNeeded && server != null) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int mtu) {
            mtuMap.put(BtProtocol.deviceAddress(device), mtu);
        }
    };

    /**
     * 处理一次 RX 写入，支持换行分隔和单次完整 JSON
     */
    private boolean handleWrite(BluetoothDevice device, byte[] value) {
        if (value == null || value.length == 0) {
            return false;
        }
        var address = BtProtocol.deviceAddress(device);
        var buffer = buffers.computeIfAbsent(address, key -> new StringBuilder());
        buffer.append(new String(value, StandardCharsets.UTF_8));
        if (buffer.toString().getBytes(StandardCharsets.UTF_8).length > BtProtocol.MAX_FRAME) {
            buffer.setLength(0);
            sendError(device, TriggerContract.E_BAD_REQUEST, "frame too large");
            return false;
        }

        // 先处理所有完整换行帧
        var newline = buffer.indexOf("\n");
        while (newline >= 0) {
            var line = buffer.substring(0, newline);
            buffer.delete(0, newline + 1);
            if (!line.trim().isEmpty()) {
                worker.execute(() -> process(device, line));
            }
            newline = buffer.indexOf("\n");
        }

        // 没有换行时，尝试把当前缓冲当作完整 JSON（方便 nRF Connect 单次写入）
        if (buffer.length() > 0) {
            var text = buffer.toString().trim();
            if (text.startsWith("{") && text.endsWith("}") && BtProtocol.parse(text) != null) {
                buffer.setLength(0);
                worker.execute(() -> process(device, text));
            }
        }
        return true;
    }

    private void process(BluetoothDevice device, String line) {
        var frame = BtProtocol.parse(line);
        if (frame == null) {
            sendError(device, TriggerContract.E_BAD_REQUEST, "invalid json");
            return;
        }

        var address = BtProtocol.deviceAddress(device);
        var transport = remoteTransports.get(address);
        if (transport == null) {
            // 连接回调可能晚于第一帧写入，补一个适配器
            transport = new BleTransport(address, device);
            remoteTransports.put(address, transport);
            var created = RemoteRuntime.session();
            if (created != null) {
                created.attach(transport);
            }
        }
        var session = RemoteRuntime.session();
        if (session == null) {
            sendError(device, TriggerContract.E_INTERNAL, "remote session not running");
            return;
        }

        var type = frame.optString("t", "");
        lastSeen.put(address, System.currentTimeMillis());
        commandCount.merge(address, 1, Integer::sum);
        lastCommandByDevice.put(address, type + " " + frame.optString("k", ""));
        lastCommand = type + " " + frame.optString("k", "") + " "
            + BtProtocol.deviceLabel(device);
        lastResult = type + " " + frame.optString("k", "");
        session.onFrame(transport, frame);
        notifyStatus();
    }

    /**
     * 遥控链路诊断：TCP 端口、会话号、事件号、两条链路的就绪状态。
     */
    public JSONObject remoteStatus() {
        var out = new JSONObject();
        try {
            var session = RemoteRuntime.session();
            if (session != null) {
                out.put("session", session.status());
            }
            out.put("tcp_port", TriggerContract.REMOTE_PORT);
            out.put("ble_subscribed", subscribed.size());
            out.put("ble_devices", connected.size());
            out.put("last_command", lastCommand);
        } catch (Exception ignored) {
            // 忽略
        }
        return out;
    }

    private boolean isBonded(BluetoothDevice device) {
        try {
            return device.getBondState() == BluetoothDevice.BOND_BONDED;
        } catch (Throwable e) {
            return false;
        }
    }

    private void sendError(BluetoothDevice device, String code, String message) {
        send(device, BtProtocol.error(code, message));
    }

    /**
     * 发送响应；超过当前 MTU 时自动分片，格式为 @序号/总数:内容
     */
    private boolean send(BluetoothDevice device, JSONObject json) {
        if (device == null || json == null) {
            return false;
        }
        var address = BtProtocol.deviceAddress(device);
        if (!subscribed.contains(address)) {
            // 设备尚未写 CCCD：固件应在服务发现后立即订阅；此处继续尝试，
            // 若协议栈拒绝会在下面记录明确日志，便于定位“只能下发不能回读”。
            LogHelp.w(TAG, "BLE notify before TX subscribed: "
                + BtProtocol.deviceLabel(device));
        }
        var tx = txCharacteristic;
        var gattServer = server;
        if (tx == null || gattServer == null) {
            return false;
        }
        var payload = json.toString();
        var mtu = mtuMap.getOrDefault(address, 23);
        var max = Math.max(20, mtu - 3);
        List<String> chunks;
        if (payload.getBytes(StandardCharsets.UTF_8).length <= max) {
            chunks = new ArrayList<>();
            chunks.add(payload);
        } else {
            // 预留 @序号/总数: 前缀空间，避免分片后超过 MTU
            chunks = split(payload, Math.max(1, max - 12));
        }
        for (var i = 0; i < chunks.size(); i++) {
            var prefix = chunks.size() == 1 ? ""
                : "@" + (i + 1) + "/" + chunks.size() + ":";
            var data = (prefix + chunks.get(i)).getBytes(StandardCharsets.UTF_8);
            try {
                var sent = true;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    sent = gattServer.notifyCharacteristicChanged(device, tx, false, data)
                        == android.bluetooth.BluetoothStatusCodes.SUCCESS;
                } else {
                    tx.setValue(data);
                    gattServer.notifyCharacteristicChanged(device, tx, false);
                }
                if (!sent) {
                    LogHelp.w(TAG, "BLE notify refused by stack: " + address);
                    return false;
                }
            } catch (Throwable e) {
                LogHelp.w(TAG, "BLE notify failed: " + e.getMessage());
                return false;
            }
        }
        return true;
    }

    /**
     * 按 UTF-8 字节数分片，避免截断多字节字符
     */
    private static List<String> split(String text, int maxBytes) {
        var result = new ArrayList<String>();
        if (text == null || text.isEmpty()) {
            result.add("");
            return result;
        }
        var current = new StringBuilder();
        var currentBytes = 0;
        for (var i = 0; i < text.length(); ) {
            var codePoint = text.codePointAt(i);
            var piece = new String(Character.toChars(codePoint));
            var size = piece.getBytes(StandardCharsets.UTF_8).length;
            if (currentBytes + size > maxBytes && current.length() > 0) {
                result.add(current.toString());
                current.setLength(0);
                currentBytes = 0;
            }
            current.append(piece);
            currentBytes += size;
            i += Character.charCount(codePoint);
        }
        if (current.length() > 0 || result.isEmpty()) {
            result.add(current.toString());
        }
        return result;
    }

    private void registerAdapterReceiver() {
        if (receiverRegistered) {
            return;
        }
        try {
            var filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(adapterReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(adapterReceiver, filter);
            }
            receiverRegistered = true;
        } catch (Throwable e) {
            LogHelp.w(TAG, "register bluetooth receiver failed: " + e.getMessage());
        }
    }

    private void unregisterAdapterReceiver() {
        if (!receiverRegistered) {
            return;
        }
        try {
            context.unregisterReceiver(adapterReceiver);
        } catch (Throwable ignored) {
            // 忽略
        }
        receiverRegistered = false;
    }

    private final BroadcastReceiver adapterReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                return;
            }
            var state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_ON) {
                handler.post(() -> {
                    if (!running) {
                        start();
                    }
                });
            } else if (state == BluetoothAdapter.STATE_OFF) {
                handler.post(() -> stopInternal(false));
            }
        }
    };

    /**
     * BLE 侧的遥控传输适配器：把 Notify 当成一条“无连接”的可靠下行。
     * 设备写 CCCD 成功后才算 ready，之后与 TCP 一样参与状态推送。
     */
    private final class BleTransport implements RemoteTransport {

        private final String address;
        private final BluetoothDevice device;
        private volatile boolean readySent;

        BleTransport(String address, BluetoothDevice device) {
            this.address = address;
            this.device = device;
        }

        @Override
        public String name() {
            return "ble";
        }

        @Override
        public boolean isReady() {
            // 不能把本进程的 subscribed 集合当成唯一依据：GATT 服务重启后，
            // 设备侧 CCCD 可能仍是开启状态，但本进程还没收到新的写入回调。
            return readySent && connected.containsKey(address) && server != null;
        }

        @Override
        public String peer() {
            return address;
        }

        @Override
        public void close() {
            try {
                var gattServer = server;
                if (gattServer != null) {
                    gattServer.cancelConnection(device);
                }
            } catch (Throwable e) {
                LogHelp.w(TAG, "BLE close failed: " + e.getMessage());
            }
        }

        @Override
        public boolean send(JSONObject frame) {
            if (frame == null) {
                return false;
            }
            // 不在这里用 subscribed 拦截：设备侧 CCCD 可能仍开着，只是本进程
            // 的订阅集合在服务重启后丢了；让协议栈实际尝试一次，成功即 ready。
            var ok = BluetoothTriggerManager.this.send(device, frame);
            if (ok) {
                readySent = true;
            }
            return ok;
        }

        @Override
        public void onPong() {
            // BLE 无 RTT 统计
        }

        @Override
        public long rttMs() {
            return -1;
        }
    }

    private void notifyStatus() {
        var listener = statusListener;
        if (listener == null) {
            return;
        }
        handler.post(listener::onStatusChanged);
    }
}
