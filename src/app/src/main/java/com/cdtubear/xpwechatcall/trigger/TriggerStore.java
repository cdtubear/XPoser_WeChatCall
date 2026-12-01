package com.cdtubear.xpwechatcall.trigger;

import android.content.Context;
import android.content.SharedPreferences;

import com.zgcwkj.comm.TriggerContract;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 最近一次发起请求的执行阶段记录
 *
 * 仅用于本地诊断（微信进程回传点击到了哪一步），不再承担超时、忙判断和 HTTP 回调。
 */
public final class TriggerStore {

    private static final String PREFS = "trigger_results";
    private static final String KEY_PREFIX = "req_";
    private static final long KEEP_MS = 30L * 60 * 1000;
    private static final int MAX_RECORDS = 200;

    private TriggerStore() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * 创建请求；已存在相同 request_id 时直接返回旧记录
     */
    public static synchronized JSONObject create(Context context, String id, String wxid,
                                                  String type) {
        var existing = read(context, id);
        if (existing != null) {
            return existing;
        }
        prune(context);
        var now = System.currentTimeMillis();
        var record = new JSONObject();
        try {
            record.put("request_id", id);
            record.put("state", TriggerContract.S_ACCEPTED);
            record.put("wxid", wxid);
            record.put("type", type);
            record.put("created", now);
            record.put("updated", now);
            record.put("steps", new JSONArray().put(TriggerContract.S_ACCEPTED));
        } catch (Exception ignored) {
            // 忽略
        }
        prefs(context).edit().putString(KEY_PREFIX + id, record.toString()).commit();
        return record;
    }

    /**
     * 读取记录，不存在时返回 null
     */
    public static synchronized JSONObject get(Context context, String id) {
        return read(context, id);
    }

    /**
     * 更新状态，只允许向前推进
     *
     * @return 更新后的记录，记录不存在时返回 null
     */
    public static synchronized JSONObject update(Context context, String id, String state,
                                                 String error, String detail) {
        var record = read(context, id);
        if (record == null) {
            return null;
        }
        var current = record.optString("state", "");
        if (TriggerContract.isTerminal(current)) {
            return record;
        }
        if (!TriggerContract.S_FAILED.equals(state)
            && TriggerContract.stateRank(state) <= TriggerContract.stateRank(current)) {
            return record;
        }
        try {
            record.put("state", state);
            record.put("updated", System.currentTimeMillis());
            if (error != null && !error.isEmpty()) {
                record.put("error", error);
            }
            if (detail != null && !detail.isEmpty()) {
                record.put("detail", detail);
            }
            var steps = record.optJSONArray("steps");
            if (steps == null) {
                steps = new JSONArray();
                record.put("steps", steps);
            }
            if (steps.length() == 0 || !state.equals(steps.optString(steps.length() - 1))) {
                steps.put(state);
            }
        } catch (Exception ignored) {
            // 忽略
        }
        write(context, id, record);
        return record;
    }

    private static JSONObject read(Context context, String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        var raw = prefs(context).getString(KEY_PREFIX + id, null);
        if (raw == null) {
            return null;
        }
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static void write(Context context, String id, JSONObject record) {
        prefs(context).edit().putString(KEY_PREFIX + id, record.toString()).commit();
    }

    /**
     * 清理过期记录，避免 SharedPreferences 无限增长
     */
    private static void prune(Context context) {
        var now = System.currentTimeMillis();
        var editor = prefs(context).edit();
        var records = new java.util.ArrayList<JSONObject>();
        for (var entry : prefs(context).getAll().entrySet()) {
            if (!entry.getKey().startsWith(KEY_PREFIX) || !(entry.getValue() instanceof String)) {
                continue;
            }
            try {
                var record = new JSONObject((String) entry.getValue());
                var updated = record.optLong("updated", 0L);
                if (now - updated > KEEP_MS) {
                    editor.remove(entry.getKey());
                } else {
                    records.add(record);
                }
            } catch (Exception ignored) {
                editor.remove(entry.getKey());
            }
        }
        // 仍然过多时按更新时间淘汰最旧的记录
        if (records.size() > MAX_RECORDS) {
            records.sort((a, b) -> Long.compare(a.optLong("updated", 0L),
                b.optLong("updated", 0L)));
            var removeCount = records.size() - MAX_RECORDS;
            for (var i = 0; i < removeCount; i++) {
                editor.remove(KEY_PREFIX + records.get(i).optString("request_id", ""));
            }
        }
        editor.apply();
    }
}
