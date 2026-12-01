package com.cdtubear.xpwechatcall;

import com.zgcwkj.comm.LogHelp;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 同一联系人发起通话防连点。
 *
 * 规则：
 * 1. 第一次 begin 后进入 pending，播报/拉起微信期间再次 begin 直接拒绝；
 * 2. 真正拨出后 committed，从拨出时刻起 3 秒内拒绝同一 wxid；
 * 3. 发起失败 release，不占用窗口。
 *
 * 按 wxid 分别记录，不同联系人互不阻塞；视频/语音都算同一联系人。
 * 只在模块 App 进程内使用，同一进程的快捷方式与遥控入口共享状态。
 */
public final class OutgoingGuard {

    private static final String TAG = "XpWeChatCall";
    private static final long WINDOW_MS = 3_000L;
    /** 清理长期不用的记录，避免好友很多时 map 持续增长 */
    private static final long RETENTION_MS = 30_000L;

    private static final Set<String> sPending = new HashSet<>();
    private static final Map<String, Long> sLastAt = new HashMap<>();

    private OutgoingGuard() {
    }

    /**
     * 尝试占用一次发起资格。返回 false 表示同一联系人正在发起或刚拨出不足 3 秒。
     */
    public static synchronized boolean begin(String wxid) {
        var key = wxid == null ? "" : wxid.trim();
        if (key.isEmpty()) {
            return true;
        }
        var now = System.currentTimeMillis();
        prune(now);
        if (sPending.contains(key)) {
            LogHelp.i(TAG, "outgoing duplicate ignored wxid=" + key + " pending=true");
            return false;
        }
        var last = sLastAt.get(key);
        if (last != null && now - last < WINDOW_MS) {
            LogHelp.i(TAG, "outgoing duplicate ignored wxid=" + key
                + " pending=false since=" + (now - last));
            return false;
        }
        sPending.add(key);
        sLastAt.put(key, now);
        return true;
    }

    /** 通话已真正发起，解除 pending 并从当前时刻重新计算 3 秒窗口 */
    public static synchronized void committed(String wxid) {
        var key = wxid == null ? "" : wxid.trim();
        if (key.isEmpty()) {
            return;
        }
        sPending.remove(key);
        sLastAt.put(key, System.currentTimeMillis());
    }

    /** 发起失败/取消，释放资格，允许立即重试 */
    public static synchronized void release(String wxid) {
        var key = wxid == null ? "" : wxid.trim();
        if (key.isEmpty()) {
            return;
        }
        sPending.remove(key);
        sLastAt.remove(key);
    }

    private static void prune(long now) {
        sLastAt.entrySet().removeIf(e ->
            !sPending.contains(e.getKey()) && now - e.getValue() > RETENTION_MS);
    }
}
