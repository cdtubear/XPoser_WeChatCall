package com.cdtubear.xpwechatcall.remote;

import org.json.JSONObject;

/** 一条可以把帧送出去的链路（TCP 或 BLE） */
public interface RemoteTransport {

    /** "tcp" / "ble" */
    String name();

    /** 是否已完成 hello/ready 并且可以收事件 */
    boolean isReady();

    /** 发送一帧，失败返回 false */
    boolean send(JSONObject frame);

    /** 对端地址，用于设备列表展示：TCP 是 IP:端口，BLE 是 MAC */
    default String peer() {
        return "";
    }

    /** 主动关闭这条链路；多设备下用于替换同 uid 同链路的旧连接 */
    default void close() {
    }

    /** 记录一次 pong，用于计算链路健康 */
    default void onPong() {
    }

    default long rttMs() {
        return -1;
    }
}
