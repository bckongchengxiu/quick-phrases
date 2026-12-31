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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 最近外部复制队列（0.0.85）。
 *
 * 默认关闭：用户在「我的→历史页→最近复制队列」打开后，才在系统允许
 * 读取时把外部复制收集到本地队列：去重、最新在前、最多 20 条、明文
 * 保留 24 小时。无障碍连续复制是用户在系统设置手动打开的，同样进队列。
 * 关闭时历史页点「粘贴保存」只读当前剪贴板最后一条，不留队列。
 * 历史页点「粘贴保存」时 JS 每次从队列里挑第一条还没保存进历史的保存。
 *
 * 暂停记录历史时队列停止收集（手动粘贴保存仍可读当前剪贴板）；
 * 删除历史时对应文字从队列移除并记哈希墓碑（不存原文，24 小时），
 * 系统剪贴板里还留着同一条也不会被重新收集、粘贴保存复活；
 * 用户之后真的重新复制同一条（剪贴板变化/无障碍发现复制）则清除墓碑照常收集。
 * 自己 App 复制的内容和系统标记敏感的内容不进队列。队列只存手机本地，不进备份。
 */
final class ClipboardRecent {
    private static final String PREFS = "clipboard_recent";
    private static final String KEY = "queue_v1";
    private static final String KEY_PAUSED = "paused_v1";
    private static final String KEY_REMOVED = "removed_v1";
    private static final String KEY_ENABLED = "enabled_v1";
    private static final int MAX_ITEMS = 20;
    private static final int MAX_REMOVED = 100;
    private static final int MAX_TEXT_LEN = 20000;
    private static final long TTL_MS = 24L * 60L * 60L * 1000L;

    private ClipboardRecent() {}

    static synchronized void setPaused(Context context, boolean paused) {
        if (context == null) return;
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_PAUSED, paused).apply();
        } catch (Exception ignored) {}
    }

    /** 队列开关：默认关；旧版本已收集的队列在首次检查时清掉，不继续明文留存。 */
    static synchronized void setEnabled(Context context, boolean enabled) {
        if (context == null) return;
        try {
            SharedPreferences.Editor e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
            e.putBoolean(KEY_ENABLED, enabled);
            if (!enabled) e.remove(KEY);
            e.apply();
        } catch (Exception ignored) {}
    }

    private static boolean isEnabled(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!prefs.contains(KEY_ENABLED)) {
                prefs.edit().putBoolean(KEY_ENABLED, false).remove(KEY).apply();
                return false;
            }
            return prefs.getBoolean(KEY_ENABLED, false);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isPaused(Context context) {
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(KEY_PAUSED, false);
        } catch (Exception e) {
            return false;
        }
    }

    /** 读取当前系统剪贴板并收集进队列（暂停/已删墓碑/自己复制的/敏感的跳过）。 */
    static synchronized void captureCurrent(Context context) {
        capture(context, false, false, false);
    }

    /** 剪贴板真的变化/发现复制动作时收集：同一条重新复制清除墓碑。 */
    static synchronized void captureChanged(Context context) {
        capture(context, true, false, false);
    }

    /** 无障碍发现复制（用户在系统设置手动打开）：不受队列开关限制，仍受暂停限制。 */
    static synchronized void captureChangedFromAccessibility(Context context) {
        capture(context, true, false, true);
    }

    private static synchronized void capture(Context context, boolean genuineCopy,
                                             boolean ignorePause, boolean fromAccessibility) {
        if (context == null) return;
        if (!ignorePause && isPaused(context)) return; // 暂停记录历史：队列也停收集
        if (!ignorePause && !fromAccessibility && !isEnabled(context)) return; // 默认不收集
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
            for (int i = clip.getItemCount() - 1; i >= 0; i--) {
                CharSequence t = clip.getItemAt(i).getText();
                if (t == null) {
                    try { t = clip.getItemAt(i).coerceToText(context); }
                    catch (Exception ignored) {}
                }
                if (t == null) continue;
                String text = t.toString();
                if (genuineCopy) clearRemoved(context, text);
                if (isRemoved(context, text)) continue; // 已删历史不复活
                enqueueInternal(context, text);
            }
        } catch (Exception ignored) {
            // 后台被系统拦截时静默跳过，回前台/点按钮时还会再读最后一条。
        }
    }

    /** 入队一条：去重后移到最前，超量/过期丢弃。 */
    static synchronized void enqueue(Context context, String text) {
        if (context == null || text == null || isPaused(context) || !isEnabled(context)) return;
        if (isRemoved(context, text)) return;
        enqueueInternal(context, text);
    }

    private static synchronized void enqueueInternal(Context context, String text) {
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
                if (isRemoved(context, t)) continue;
                next.put(o);
            }
            save(context, next);
        } catch (Exception ignored) {}
    }

    /** 先收集当前剪贴板，再返回队列文字数组（最新在前）的 JSON。
     *  队列关闭时只返回当前剪贴板最后一条（用户点粘贴保存的明确操作），不留存。 */
    static synchronized String queueJson(Context context) {
        if (!isEnabled(context)) return currentClipJson(context);
        captureCurrent(context);
        return queueJsonOnly(context);
    }

    /** 手动粘贴保存：暂停时也读当前剪贴板（用户明确操作），已删墓碑仍拦截。 */
    static synchronized String queueJsonManual(Context context) {
        if (!isEnabled(context)) return currentClipJson(context);
        capture(context, false, true, false);
        return queueJsonOnly(context);
    }

    /** 只读当前剪贴板最后一条，不入队留存（敏感/自己复制/已删墓碑跳过）。 */
    private static synchronized String currentClipJson(Context context) {
        JSONArray out = new JSONArray();
        try {
            ClipboardManager cm = (ClipboardManager)
                    context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return out.toString();
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return out.toString();
            ClipDescription desc = clip.getDescription();
            if (desc != null) {
                CharSequence label = desc.getLabel();
                if (label != null && "快捷短语".equals(label.toString())) return out.toString();
                if (Build.VERSION.SDK_INT >= 33) {
                    PersistableBundle extras = desc.getExtras();
                    if (extras != null && extras.getBoolean(
                            ClipDescription.EXTRA_IS_SENSITIVE, false)) return out.toString();
                }
            }
            CharSequence t = clip.getItemAt(clip.getItemCount() - 1).getText();
            if (t == null) {
                try { t = clip.getItemAt(clip.getItemCount() - 1).coerceToText(context); }
                catch (Exception ignored) {}
            }
            if (t != null && !t.toString().trim().isEmpty()
                    && t.length() <= MAX_TEXT_LEN && !isRemoved(context, t.toString())) {
                out.put(t.toString());
            }
        } catch (Exception ignored) {}
        return out.toString();
    }

    private static synchronized String queueJsonOnly(Context context) {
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
                if (isRemoved(context, t)) continue;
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

    /** 删除历史时调用：队列里移除这些文字，并记哈希墓碑防重新收集复活。 */
    static synchronized void removeTextsJson(Context context, String json) {
        if (context == null || json == null) return;
        try {
            JSONArray arr = new JSONArray(json);
            java.util.HashSet<String> hashes = new java.util.HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                String t = arr.optString(i, "");
                if (!t.isEmpty()) hashes.add(hash(t));
            }
            if (hashes.isEmpty()) return;
            JSONArray q = load(context);
            JSONArray kept = new JSONArray();
            for (int i = 0; i < q.length(); i++) {
                JSONObject o = q.optJSONObject(i);
                if (o == null) continue;
                if (hashes.contains(hash(o.optString("text", "")))) continue;
                kept.put(o);
            }
            save(context, kept);
            JSONArray removed = loadRemoved(context);
            long now = System.currentTimeMillis();
            JSONArray next = new JSONArray();
            for (String h : hashes) next.put(new JSONObject().put("h", h).put("ts", now));
            for (int i = 0; i < removed.length() && next.length() < MAX_REMOVED; i++) {
                JSONObject o = removed.optJSONObject(i);
                if (o == null) continue;
                String h = o.optString("h", "");
                long ts = o.optLong("ts", 0);
                if (h.isEmpty() || hashes.contains(h)) continue;
                if (ts <= 0 || now - ts > TTL_MS) continue;
                next.put(o);
            }
            saveRemoved(context, next);
        } catch (Exception ignored) {}
    }

    static synchronized void clear(Context context) {
        if (context == null) return;
        try {
            JSONArray q = load(context);
            JSONArray texts = new JSONArray();
            for (int i = 0; i < q.length(); i++) {
                JSONObject o = q.optJSONObject(i);
                if (o != null) texts.put(o.optString("text", ""));
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().remove(KEY).apply();
            if (texts.length() > 0) removeTextsJson(context, texts.toString());
        } catch (Exception ignored) {}
    }

    private static String hash(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private static boolean isRemoved(Context context, String text) {
        if (text == null || text.isEmpty()) return false;
        String h = hash(text);
        JSONArray removed = loadRemoved(context);
        long now = System.currentTimeMillis();
        for (int i = 0; i < removed.length(); i++) {
            JSONObject o = removed.optJSONObject(i);
            if (o == null) continue;
            long ts = o.optLong("ts", 0);
            if (ts <= 0 || now - ts > TTL_MS) continue;
            if (h.equals(o.optString("h", ""))) return true;
        }
        return false;
    }

    private static void clearRemoved(Context context, String text) {
        if (text == null || text.isEmpty()) return;
        String h = hash(text);
        JSONArray removed = loadRemoved(context);
        JSONArray kept = new JSONArray();
        boolean changed = false;
        for (int i = 0; i < removed.length(); i++) {
            JSONObject o = removed.optJSONObject(i);
            if (o == null) continue;
            if (h.equals(o.optString("h", ""))) { changed = true; continue; }
            kept.put(o);
        }
        if (changed) saveRemoved(context, kept);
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

    private static JSONArray loadRemoved(Context context) {
        try {
            SharedPreferences prefs =
                    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = prefs.getString(KEY_REMOVED, "[]");
            return new JSONArray(raw == null ? "[]" : raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void saveRemoved(Context context, JSONArray removed) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_REMOVED, removed.toString()).apply();
    }
}
