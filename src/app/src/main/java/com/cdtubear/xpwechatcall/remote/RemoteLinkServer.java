package com.cdtubear.xpwechatcall.remote;

import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.comm.TriggerContract;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 遥控器主链路：最多 4 条 TCP 长连接、换行分隔 JSON。
 *
 * 端口固定 8791。设备连上后先发 hello（带 Token），手机回 ready + 状态快照。
 * 多设备身份由 hello 里的 uid 决定；TCP 与 BLE 两条链路在 RemoteSession 合并。
 */
public final class RemoteLinkServer {

    public static final int PORT = 8791;
    /** 手机端最多接受的 TCP 连接数；与最多 4 台设备保持一致 */
    private static final int MAX_TCP = 4;
    private static final int MAX_FRAME = 4096;
    private static final long PING_MS = 10_000L;
    private static final long DEAD_MS = 30_000L;

    private final RemoteSession session;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService pinger =
        Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "xp-remote-ping");
            t.setDaemon(true);
            return t;
        });

    private volatile ServerSocket server;
    private volatile Thread acceptThread;
    private volatile boolean running;

    public RemoteLinkServer(RemoteSession session) {
        this.session = session;
    }

    public synchronized boolean start() {
        if (running) {
            return true;
        }
        try {
            var socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(PORT));
            server = socket;
            running = true;
            acceptThread = new Thread(this::acceptLoop, "xp-remote-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            pinger.scheduleWithFixedDelay(this::pingTick, PING_MS, PING_MS,
                TimeUnit.MILLISECONDS);
            LogHelp.i(TriggerContract.TAG_REMOTE, "remote tcp listening on " + PORT);
            return true;
        } catch (Throwable e) {
            LogHelp.e(TriggerContract.TAG_REMOTE, "remote tcp start failed: " + e.getMessage(), e);
            return false;
        }
    }

    public synchronized void stop() {
        running = false;
        for (var client : clients) {
            client.close();
        }
        clients.clear();
        var socket = server;
        server = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (Throwable ignored) {
                // 忽略
            }
        }
        var thread = acceptThread;
        acceptThread = null;
        if (thread != null) {
            thread.interrupt();
        }
        pinger.shutdownNow();
    }

    public boolean isRunning() {
        return running;
    }

    /** 任意一条 TCP 已完成 hello/ready */
    public boolean isConnected() {
        for (var client : clients) {
            if (client.isReady()) {
                return true;
            }
        }
        return false;
    }

    /** 第一条已就绪的 TCP 对端，兼容旧诊断字段 */
    public String peer() {
        for (var client : clients) {
            if (client.isReady()) {
                return client.peer();
            }
        }
        for (var client : clients) {
            return client.peer();
        }
        return "";
    }

    public int tcpCount() {
        return clients.size();
    }

    public int tcpReadyCount() {
        var count = 0;
        for (var client : clients) {
            if (client.isReady()) {
                count++;
            }
        }
        return count;
    }

    public String peers() {
        var out = new StringBuilder();
        for (var client : clients) {
            if (out.length() > 0) {
                out.append(" | ");
            }
            out.append(client.peer());
        }
        return out.toString();
    }

    private void acceptLoop() {
        while (running) {
            try {
                var socket = server.accept();
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(0);
                if (clients.size() >= MAX_TCP) {
                    // 超限明确拒绝，不静默踢掉已有设备
                    reject(socket, "limit", "最多允许 4 台设备连接");
                    LogHelp.w(TriggerContract.TAG_REMOTE,
                        "remote tcp rejected: limit reached (" + clients.size() + ")");
                    continue;
                }
                var client = new Client(socket);
                clients.add(client);
                client.start();
            } catch (Throwable e) {
                if (!running) {
                    return;
                }
                LogHelp.w(TriggerContract.TAG_REMOTE, "remote accept failed: " + e.getMessage());
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        }
    }

    private void reject(Socket socket, String code, String message) {
        try (socket) {
            var writer = new BufferedWriter(new OutputStreamWriter(
                socket.getOutputStream(), StandardCharsets.UTF_8));
            var err = new JSONObject();
            err.put("t", "error");
            err.put("r", code);
            err.put("message", message);
            writer.write(err.toString());
            writer.write("\n");
            writer.flush();
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    private void pingTick() {
        for (var client : clients) {
            if (!client.isReady()) {
                continue;
            }
            if (System.currentTimeMillis() - client.lastPongAt() > DEAD_MS) {
                LogHelp.w(TriggerContract.TAG_REMOTE,
                    "remote tcp dead, closing " + client.peer());
                client.close();
                continue;
            }
            client.ping();
        }
    }

    private final class Client implements RemoteTransport {

        private final Socket socket;
        private final BufferedReader reader;
        private final BufferedWriter writer;
        private final Thread thread;
        private final long connectedAt = System.currentTimeMillis();
        private volatile boolean open = true;
        private volatile boolean ready;
        private volatile long lastPongAt = connectedAt;
        private volatile long lastPingAt;
        private volatile long rtt = -1;

        Client(Socket socket) throws Exception {
            this.socket = socket;
            this.reader = new BufferedReader(new InputStreamReader(
                socket.getInputStream(), StandardCharsets.UTF_8));
            this.writer = new BufferedWriter(new OutputStreamWriter(
                socket.getOutputStream(), StandardCharsets.UTF_8));
            this.thread = new Thread(this::readLoop, "xp-remote-client");
            this.thread.setDaemon(true);
        }

        void start() {
            session.attach(this);
            thread.start();
        }

        @Override
        public String name() {
            return "tcp";
        }

        @Override
        public boolean isReady() {
            return ready && open;
        }

        @Override
        public String peer() {
            var address = socket.getInetAddress();
            if (address == null) {
                return "";
            }
            return address.getHostAddress() + ":" + socket.getPort();
        }

        @Override
        public boolean send(JSONObject frame) {
            if (frame == null || !open) {
                return false;
            }
            var type = frame.optString("t", "");
            synchronized (writer) {
                try {
                    writer.write(frame.toString());
                    writer.write("\n");
                    writer.flush();
                } catch (Throwable e) {
                    LogHelp.w(TriggerContract.TAG_REMOTE, "remote tcp send failed: "
                        + e.getMessage());
                    close();
                    return false;
                }
            }
            if ("ready".equals(type)) {
                ready = true;
            }
            return true;
        }

        @Override
        public void onPong() {
            var now = System.currentTimeMillis();
            if (lastPingAt > 0) {
                rtt = now - lastPingAt;
            }
            lastPongAt = now;
        }

        @Override
        public long rttMs() {
            return rtt;
        }

        void ping() {
            var ping = new JSONObject();
            try {
                ping.put("t", "ping");
                ping.put("ts", System.currentTimeMillis());
            } catch (Exception ignored) {
                // 忽略
            }
            lastPingAt = System.currentTimeMillis();
            send(ping);
        }

        long lastPongAt() {
            return lastPongAt;
        }

        private void readLoop() {
            try {
                while (open) {
                    var line = reader.readLine();
                    if (line == null) {
                        break;
                    }
                    var text = line.trim();
                    if (text.isEmpty()) {
                        continue;
                    }
                    if (text.length() > MAX_FRAME) {
                        LogHelp.w(TriggerContract.TAG_REMOTE, "remote frame too large: "
                            + text.length());
                        continue;
                    }
                    JSONObject frame;
                    try {
                        frame = new JSONObject(text);
                    } catch (Throwable e) {
                        LogHelp.w(TriggerContract.TAG_REMOTE, "remote bad json: " + text);
                        continue;
                    }
                    if (!ready && !"hello".equals(frame.optString("t", ""))) {
                        // 未鉴权前只接受 hello
                        continue;
                    }
                    session.onFrame(this, frame);
                }
            } catch (Throwable e) {
                if (open) {
                    LogHelp.w(TriggerContract.TAG_REMOTE, "remote tcp read ended: "
                        + e.getMessage());
                }
            } finally {
                close();
            }
        }

        @Override
        public void close() {
            if (!open) {
                return;
            }
            open = false;
            session.detach(this);
            try {
                socket.close();
            } catch (Throwable ignored) {
                // 忽略
            }
            clients.remove(this);
            LogHelp.i(TriggerContract.TAG_REMOTE, "remote tcp closed, alive="
                + (System.currentTimeMillis() - connectedAt) + "ms");
        }
    }
}
