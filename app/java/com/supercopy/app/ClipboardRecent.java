package com.supercopy.app;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PersistableBundle;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 最近外部复制队列（0.0.85）。
 *
 * 系统剪贴板本身只保留最后一条，连续复制 5 条时前 4 条会被覆盖。
 * 这里在系统允许读取时（App 在前台、悬浮窗服务存活且系统/厂商权限允许、
 * 或旧系统）把每次变化收集到本地队列：去重、最新在前、最多 20 条、
 * 保留 24 小时。历史页点「从剪贴板粘贴并保存」时，JS 每次从队列里
 * 挑第一条还没保存进历史的保存，多点几次就依次把最近复制的都存进去。
 *
 * 注意 Android 10+ 后台剪贴板限制：只有获焦的 App 能读，后台服务和
 * 不获焦的悬浮窗都读不到。连续复制收集靠可选无障碍服务发现「复制」
 * 后拉透明页短暂获焦逐条收集（0.0.86）；没打开无障碍时，回来只能
 * 读到最后一条，这是系统隐私规则，不是队列失效。自己 App 复制的内容（标签「快捷短语」）
 * 和系统标记为敏感的内容不进队列。队列只存手机本地，不进备份。
 */
final class ClipboardRecent {
    private static final String PREFS = "clipboard_recent";
    private static final String KEY = "queue_v1";
    private static final int MAX_ITEMS = 20;
    private static final int MAX_TEXT_LEN = 20000;
    private static final long TTL_MS = 24L * 60L * 60L * 1000L;

    private ClipboardRecent() {}

    /** 读取当前系统剪贴板并收集进队列（自己复制的/敏感的/空的/超长的跳过）。 */
    static synchronized void captureCurrent(Context context) {
        if (context == null) return;
        try {
            ClipboardManager cm = (ClipboardManager)
                    context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return;
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            ClipDescription desc = clip.getDescription();
            if (desc != null) {
                CharSequence label = desc.getLabel();
                if (label != null && "快捷短语".equals(label.toString())) return;
                if (Build.VERSION.SDK_INT >= 33) {
                    PersistableBundle extras = desc.getExtras();
                    if (extras != null && extras.getBoolean(
                            ClipDescription.EXTRA_IS_SENSITIVE, false)) return;
                }
            }
            // 一个 ClipData 里有多条文字时逐条收集；倒序入队让第一条排在最前。
            for (int i = clip.getItemCount() - 1; i >= 0; i--) {
                CharSequence t = clip.getItemAt(i).getText();
                if (t == null) {
                    try { t = clip.getItemAt(i).coerceToText(context); }
                    catch (Exception ignored) {}
                }
                if (t != null) enqueue(context, t.toString());
            }
        } catch (Exception ignored) {
            // 后台被系统拦截时静默跳过，回前台/点按钮时还会再读最后一条。
        }
    }

    /** 入队一条：去重后移到最前，超量/过期丢弃。 */
    static synchronized void enqueue(Context context, String text) {
        if (context == null || text == null) return;
        if (text.trim().isEmpty() || text.length() > MAX_TEXT_LEN) return;
        try {
            JSONArray old = load(context);
            JSONArray next = new JSONArray();
            long now = System.currentTimeMillis();
            next.put(new JSONObject().put("text", text).put("ts", now));
            for (int i = 0; i < old.length() && next.length() < MAX_ITEMS; i++) {
                JSONObject o = old.optJSONObject(i);
                if (o == null) continue;
                String t = o.optString("text", "");
                long ts = o.optLong("ts", 0);
                if (t.isEmpty() || t.equals(text)) continue;
                if (ts <= 0 || now - ts > TTL_MS) continue;
                next.put(o);
            }
            save(context, next);
        } catch (Exception ignored) {}
    }

    /** 先收集当前剪贴板，再返回队列文字数组（最新在前）的 JSON。 */
    static synchronized String queueJson(Context context) {
        captureCurrent(context);
        JSONArray out = new JSONArray();
        try {
            JSONArray q = load(context);
            long now = System.currentTimeMillis();
            JSONArray kept = new JSONArray();
            for (int i = 0; i < q.length() && out.length() < MAX_ITEMS; i++) {
                JSONObject o = q.optJSONObject(i);
                if (o == null) continue;
                String t = o.optString("text", "");
                long ts = o.optLong("ts", 0);
                if (t.trim().isEmpty() || t.length() > MAX_TEXT_LEN) continue;
                if (ts <= 0 || now - ts > TTL_MS) continue;
                boolean dup = false;
                for (int j = 0; j < out.length(); j++) {
                    if (t.equals(out.optString(j))) { dup = true; break; }
                }
                if (dup) continue;
                out.put(t);
                kept.put(o);
            }
            save(context, kept);
        } catch (Exception ignored) {}
        return out.toString();
    }

    static synchronized void clear(Context context) {
        if (context == null) return;
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().remove(KEY).apply();
        } catch (Exception ignored) {}
    }

    private static JSONArray load(Context context) {
        try {
            SharedPreferences prefs =
                    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = prefs.getString(KEY, "[]");
            return new JSONArray(raw == null ? "[]" : raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void save(Context context, JSONArray queue) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, queue.toString()).apply();
    }
}
