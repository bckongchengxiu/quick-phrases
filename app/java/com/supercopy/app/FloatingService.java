package com.supercopy.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 悬浮窗：把单条/多条标题展开订到桌面（盖在其他 App 上层）。
 * 内容是点「悬浮到桌面」那一刻的快照（标题名+短语标题/内容/说明/分割线/备注标题和内容，
 * 不带照片）；标题后来改了，重新悬浮一次刷新。点短语直接复制内容。
 * 面板可拖标题栏移动，标题栏「+」弹出主程序再选一条标题加入悬浮窗（在透明度「◐」左边）、
 * 「◐」调节透明度、「十」按比例放大悬浮窗（长宽一起变大）、
 * 「—」收起成小圆点「短」、「✕」关闭悬浮窗，
 * 点圆点再展开，✕ 关闭。
 * 需要系统「显示在其他应用上层」权限（SYSTEM_ALERT_WINDOW），
 * 由 MainActivity 引导用户去系统设置开启。
 */
public class FloatingService extends Service {
    public static final String ACTION_SHOW = "com.supercopy.app.FLOATING_SHOW";
    public static final String ACTION_STOP = "com.supercopy.app.FLOATING_STOP";
    /** 主程序编辑/删除/闭眼后同步快照：保留面板位置和展开状态，只换内容。 */
    public static final String ACTION_UPDATE = "com.supercopy.app.FLOATING_UPDATE";
    public static final String EXTRA_JSON = "floating_json";
    /** 0.1.140 快照走内部文件传（带照片时超 Intent 大小限制），只传文件路径。 */
    public static final String EXTRA_JSON_FILE = "floating_json_file";
    /** 点标题栏「+」打开主程序时带上：主程序进入「再选一条加入悬浮窗」点选模式。 */
    public static final String EXTRA_ADD_PICK = "floating_add_pick";
    /** 加入一条/刷新同标题时带上：保留已有标题的收起状态和面板/小圆点状态，只新加入的那条展开。 */
    public static final String EXTRA_PRESERVE_STATE = "floating_preserve_state";

    private static final String PREFS = "floating_window";
    private static final String CHANNEL_ID = "floating_window";
    private static final int NOTIF_ID = 4701;

    private static volatile boolean running = false;

    public static boolean isRunning() {
        return running;
    }

    private WindowManager wm;
    private View rootView;
    private WindowManager.LayoutParams params;
    private JSONArray titles = new JSONArray();
    private int remark1Color = Color.parseColor("#111827"); // 一级备注颜色（0.1.140 默认黑色，主程序快照带入自定义色）
    private int remark2Color = Color.parseColor("#111827"); // 二级备注颜色
    private int shuomingColor = Color.parseColor("#111827"); // 说明颜色（0.1.140 默认黑色）
    private static final int NO_COPY_GRAY = Color.parseColor("#8A97AD"); // 0.1.150 不能复制的说明、备注统一灰色
    private final Set<Integer> expandedIdx = new HashSet<>();
    private boolean panelMode = true;
    /** 重建面板（同步/展开收起/小圆点展开）时保留滚动位置，不跳回顶部。 */
    private ScrollView panelScrollView;
    private int savedPanelScrollY = 0;
    /** 悬浮窗存活期间也收集最近外部复制（系统/厂商权限允许时），供历史页多点依次保存。 */
    private ClipboardManager clipboardManager;
    private ClipboardManager.OnPrimaryClipChangedListener clipboardListener;
    private int alphaPercent = 100; // 悬浮窗背景不透明度 20~100%（0.1.154 只调背景、文字不变），「◐」滑杆调节并保存
    // 0.1.154 背景 drawable/视图登记表：滑杆变化时只改这些背景色的 alpha，文字颜色从不触碰
    private final Map<GradientDrawable, Integer> bgDrawables = new WeakHashMap<>();
    private final Map<View, Integer> bgViews = new WeakHashMap<>();

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 0.1.169 横竖屏旋转后把悬浮窗拉回屏幕内，大小超过新屏幕时缩小到能放下。 */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        clampWindowToScreen();
    }

    /** 面板最小尺寸：正常屏至少 280x320（标题栏按钮不挤没），小屏/横屏按屏幕缩小，绝不超出屏幕。 */
    private int panelMinWidth(DisplayMetrics dm) {
        return Math.max(dp(180), Math.min(dp(280), dm.widthPixels - dp(8)));
    }
    private int panelMinHeight(DisplayMetrics dm) {
        return Math.max(dp(180), Math.min(dp(320), dm.heightPixels - dp(8)));
    }

    private void clampWindowToScreen() {
        if (params == null || rootView == null || wm == null) return;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        if (panelMode) {
            int minW = panelMinWidth(dm), minH = panelMinHeight(dm);
            params.width = Math.max(minW,
                    Math.min(params.width, Math.max(minW, dm.widthPixels - dp(8))));
            params.height = Math.max(minH,
                    Math.min(params.height, Math.max(minH, dm.heightPixels - dp(8))));
        }
        params.x = Math.max(0, Math.min(params.x,
                Math.max(0, dm.widthPixels - params.width)));
        params.y = Math.max(0, Math.min(params.y,
                Math.max(0, dm.heightPixels - params.height)));
        try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) {}
        SharedPreferences.Editor e = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putInt(panelMode ? "panelX" : "bubbleX", params.x)
                .putInt(panelMode ? "panelY" : "bubbleY", params.y);
        if (panelMode) e.putInt("panelW", params.width).putInt("panelH", params.height);
        e.apply();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        try {
            clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            clipboardListener = () -> ClipboardRecent.captureChanged(FloatingService.this);
            if (clipboardManager != null) {
                clipboardManager.addPrimaryClipChangedListener(clipboardListener);
            }
        } catch (Exception ignored) {}
        ClipboardRecent.captureCurrent(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            clearPayload();
            stopSelf();
            return START_NOT_STICKY;
        }
        // 前台服务必须尽快 startForeground，否则系统会杀进程
        try {
            startForegroundCompat();
        } catch (Exception ignored) {}
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String jsonFile = intent == null ? null : intent.getStringExtra(EXTRA_JSON_FILE);
        String json = null;
        if (jsonFile != null && !jsonFile.isEmpty()) {
            prefs.edit().putString("payload_file", jsonFile).remove("payload").apply();
        } else {
            jsonFile = prefs.getString("payload_file", "");
            json = intent == null ? null : intent.getStringExtra(EXTRA_JSON);
            if (json != null && !json.isEmpty()) {
                prefs.edit().putString("payload", json).remove("payload_file").apply();
                jsonFile = "";
            } else if (jsonFile == null || jsonFile.isEmpty()) {
                json = prefs.getString("payload", "");
            }
        }
        if ((json == null || json.isEmpty()) && jsonFile != null && !jsonFile.isEmpty()) {
            try {
                json = new String(Files.readAllBytes(new File(jsonFile).toPath()),
                        StandardCharsets.UTF_8);
            } catch (Exception ignored) { json = ""; }
        }
        if (json == null || json.isEmpty() || !canDraw()) {
            running = false;
            clearPayload();
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean preserveState = intent != null
                && intent.getBooleanExtra(EXTRA_PRESERVE_STATE, false)
                && running && titles != null && titles.length() > 0;
        boolean syncUpdate = ACTION_UPDATE.equals(action)
                && running && titles != null && titles.length() > 0;
        JSONArray oldTitles = titles;
        java.util.Set<String> oldIds = new java.util.HashSet<>();
        java.util.Set<String> oldExpandedIds = new java.util.HashSet<>();
        if (preserveState || syncUpdate) {
            for (int i = 0; i < oldTitles.length(); i++) {
                JSONObject t = oldTitles.optJSONObject(i);
                String id = t == null ? "" : t.optString("id", "");
                if (!id.isEmpty()) {
                    oldIds.add(id);
                    if (expandedIdx.contains(i)) oldExpandedIds.add(id);
                }
            }
        }
        try {
            JSONObject root = new JSONObject(json);
            titles = root.optJSONArray("titles");
            if (titles == null) titles = new JSONArray();
            remark1Color = parseColorOr(root.optString("remark1Color", ""), Color.parseColor("#111827"));
            remark2Color = parseColorOr(root.optString("remark2Color", ""), Color.parseColor("#111827"));
            shuomingColor = parseColorOr(root.optString("shuomingColor", ""), Color.parseColor("#111827"));
        } catch (Exception e) {
            titles = new JSONArray();
        }
        if (titles.length() == 0) {
            running = false;
            clearPayload();
            stopSelf();
            return START_NOT_STICKY;
        }
        pruneStalePayloadFiles(jsonFile);
        if (ACTION_UPDATE.equals(action)) {
            // 同步更新：按标题 id 保留展开状态，删除/重排不串位；
            // 全部收起就是全部收起，同步不擅自全部展开。同步中新出现的 id 默认展开。
            if (syncUpdate) {
                java.util.Set<Integer> keep = new java.util.HashSet<>();
                for (int i = 0; i < titles.length(); i++) {
                    JSONObject t = titles.optJSONObject(i);
                    String id = t == null ? "" : t.optString("id", "");
                    if (!id.isEmpty()) {
                        if (oldExpandedIds.contains(id) || !oldIds.contains(id)) keep.add(i);
                    } else if (expandedIdx.contains(i)) {
                        keep.add(i);
                    }
                }
                expandedIdx.clear();
                expandedIdx.addAll(keep);
            } else {
                // 服务没在跑时收到同步（等同新打开）：默认全部展开，不留空展开集
                expandedIdx.clear();
                for (int i = 0; i < titles.length(); i++) expandedIdx.add(i);
            }
            running = true;
            showWindow();
            return START_STICKY;
        }
        if (preserveState) {
            java.util.Set<Integer> keep = new java.util.HashSet<>();
            for (int i = 0; i < titles.length(); i++) {
                JSONObject t = titles.optJSONObject(i);
                String id = t == null ? "" : t.optString("id", "");
                if (!id.isEmpty()) {
                    if (oldExpandedIds.contains(id) || !oldIds.contains(id)) keep.add(i);
                } else if (i >= oldTitles.length() || expandedIdx.contains(i)) {
                    keep.add(i);
                }
            }
            expandedIdx.clear();
            expandedIdx.addAll(keep);
        } else {
            // 单条/多条标题默认全部展开订在桌面上，点标题头可收起单个；新打开从顶部看
            savedPanelScrollY = 0;
            expandedIdx.clear();
            for (int i = 0; i < titles.length(); i++) expandedIdx.add(i);
            panelMode = true;
        }
        running = true;
        showWindow();
        return START_STICKY;
    }

    /** 当前快照已读入：清掉之前独立文件名的旧快照，只留当前这一份。 */
    private void pruneStalePayloadFiles(String currentFile) {
        try {
            String keep = currentFile == null ? "" : new File(currentFile).getName();
            File[] files = getFilesDir().listFiles((dir, name) ->
                    name.startsWith("floating_payload_") && name.endsWith(".json")
                            && !name.equals(keep));
            if (files != null) for (File f : files) {
                try { f.delete(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    /** 关闭悬浮窗清快照：明文 payload/payload 文件不留存，重启不复活旧内容。 */
    private void clearPayload() {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            String pf = prefs.getString("payload_file", "");
            prefs.edit().remove("payload").remove("payload_file").apply();
            if (pf != null && !pf.isEmpty()) {
                try { new File(pf).delete(); } catch (Exception ignored) {}
            }
            try { new File(getFilesDir(), "floating_payload.json").delete(); }
            catch (Exception ignored) {}
            // 每次写入用独立文件名的快照一并清掉，不留明文残留
            try {
                File[] files = getFilesDir().listFiles((dir, name) ->
                        name.startsWith("floating_payload_") && name.endsWith(".json"));
                if (files != null) for (File f : files) {
                    try { f.delete(); } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        } catch (Exception ignored) {}
        titles = new JSONArray();
    }

    @Override
    public void onDestroy() {
        running = false;
        clearPayload();
        try {
            if (clipboardManager != null && clipboardListener != null) {
                clipboardManager.removePrimaryClipChangedListener(clipboardListener);
            }
        } catch (Exception ignored) {}
        removeWindow();
        super.onDestroy();
    }

    private boolean canDraw() {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this);
    }

    private void startForegroundCompat() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "快捷短语悬浮窗", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("标题展开悬浮在桌面上，点短语复制");
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, FloatingService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification notif = b
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("快捷短语悬浮窗运行中")
                .setContentText("标题已展开订在桌面上，点短语复制；点这里打开 App")
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭悬浮窗", stopPi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** 0.1.154 背景色按透明度缩放 alpha；小圆点（非面板）保持不透明。文字颜色不走这里。 */
    private int bgAlphaColor(int color) {
        if (!panelMode) return color;
        int a = Math.round(Color.alpha(color) * alphaPercent / 100f);
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color));
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(bgAlphaColor(color));
        if (panelMode) bgDrawables.put(d, color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    /** 给视图铺可调透明度的背景色并登记，滑杆变化时只改背景。 */
    private void setBgColor(View v, int color) {
        v.setBackgroundColor(bgAlphaColor(color));
        if (panelMode) bgViews.put(v, color);
    }

    /** 0.1.154 透明度变化：只刷新登记过的背景，窗口 alpha 恒为 1，文字不变淡。 */
    private void applyBackgroundAlpha() {
        for (Map.Entry<GradientDrawable, Integer> e : bgDrawables.entrySet()) {
            e.getKey().setColor(bgAlphaColor(e.getValue()));
        }
        for (Map.Entry<View, Integer> e : bgViews.entrySet()) {
            e.getKey().setBackgroundColor(bgAlphaColor(e.getValue()));
        }
        if (rootView != null) rootView.invalidate();
    }

    // 四个角分别设圆角（左上/右上/右下/左下）：备注左右格相邻角用 0，拼成一个整体不露缝（0.0.100）
    private GradientDrawable roundedCorners(int color, int tl, int tr, int br, int bl) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(bgAlphaColor(color));
        if (panelMode) bgDrawables.put(d, color);
        d.setCornerRadii(new float[]{dp(tl), dp(tl), dp(tr), dp(tr), dp(br), dp(br), dp(bl), dp(bl)});
        return d;
    }

    private void removeWindow() {
        if (panelScrollView != null) {
            savedPanelScrollY = panelScrollView.getScrollY();
            panelScrollView = null;
        }
        if (rootView != null && wm != null) {
            try { wm.removeView(rootView); } catch (Exception ignored) {}
        }
        rootView = null;
        params = null;
    }

    private void showWindow() {
        removeWindow();
        if (!canDraw()) {
            running = false;
            stopSelf();
            return;
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        int width;
        int height;
        if (panelMode) {
            // 自由调节大小：用上次拖右下角保存的宽高，没有就默认；
            // 钳制在最小可用尺寸和屏幕范围内（转屏/换屏也不出界）
            width = prefs.getInt("panelW", Math.min(dm.widthPixels - dp(24), dp(360)));
            height = prefs.getInt("panelH", Math.min((int) (dm.heightPixels * 0.72), dp(640)));
            int minW = panelMinWidth(dm), minH = panelMinHeight(dm);
            width = Math.max(minW, Math.min(width, Math.max(minW, dm.widthPixels - dp(8))));
            height = Math.max(minH, Math.min(height, Math.max(minH, dm.heightPixels - dp(8))));
        } else {
            width = dp(56);
            height = dp(56);
        }
        int defX = Math.max(0, dm.widthPixels - width - dp(12));
        int defY = dp(110);
        int x = prefs.getInt(panelMode ? "panelX" : "bubbleX", defX);
        int y = prefs.getInt(panelMode ? "panelY" : "bubbleY", defY);
        x = Math.max(0, Math.min(x, Math.max(0, dm.widthPixels - width)));
        y = Math.max(0, Math.min(y, Math.max(0, dm.heightPixels - height)));

        alphaPercent = Math.max(20, Math.min(100, prefs.getInt("panelAlpha", 100)));
        rootView = panelMode ? buildPanel() : buildBubble();
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        params = new WindowManager.LayoutParams(
                width, height, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        // 0.1.154 窗口 alpha 恒为 1：透明度只调背景色，文字不变；小圆点背景也保持不透明
        params.alpha = 1f;
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = x;
        params.y = y;
        try {
            wm.addView(rootView, params);
        } catch (Exception e) {
            // 权限被收回等情况下加窗失败：停掉服务，不崩 App
            stopSelf();
        }
    }

    /** 拖动：按住拖动把手/小圆点移动，松手保存位置；没拖动则当点击。
     * 只认起始 pointerId，第二指按下/抬起不干扰；系统取消恢复原位、不保存。 */
    private View.OnTouchListener dragListener(final Runnable onTap) {
        return new View.OnTouchListener() {
            private float downX, downY;
            private int startX, startY;
            private boolean moved;
            private int activePointerId = MotionEvent.INVALID_POINTER_ID;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        activePointerId = e.getPointerId(0);
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = params == null ? 0 : params.x;
                        startY = params == null ? 0 : params.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        return true; // 第二指不接管拖动
                    case MotionEvent.ACTION_MOVE: {
                        if (params == null || rootView == null
                                || activePointerId == MotionEvent.INVALID_POINTER_ID) return true;
                        int idx = e.findPointerIndex(activePointerId);
                        if (idx < 0) return true;
                        // 起始指的屏幕位置 = 触摸视图的屏幕原点 + 它在视图内的坐标
                        int dx = Math.round(e.getRawX() - e.getX(0) + e.getX(idx) - downX);
                        int dy = Math.round(e.getRawY() - e.getY(0) + e.getY(idx) - downY);
                        if (Math.abs(dx) > dp(8) || Math.abs(dy) > dp(8)) moved = true;
                        if (moved) {
                            DisplayMetrics dm = getResources().getDisplayMetrics();
                            params.x = Math.max(0, Math.min(startX + dx,
                                    Math.max(0, dm.widthPixels - params.width)));
                            params.y = Math.max(0, Math.min(startY + dy,
                                    Math.max(0, dm.heightPixels - params.height)));
                            try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) {}
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_POINTER_UP:
                        if (e.getPointerId(e.getActionIndex()) != activePointerId) return true;
                        // 起始指抬起（还有别的指按着）也算拖动结束，照常保存/点击
                        finishDrag();
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (e.getPointerId(e.getActionIndex()) != activePointerId) return true;
                        finishDrag();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        // 取消不保存、恢复拖动前位置，重开不跳旧位置也不停在半路
                        activePointerId = MotionEvent.INVALID_POINTER_ID;
                        moved = false;
                        if (params != null && rootView != null) {
                            params.x = startX;
                            params.y = startY;
                            try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) {}
                        }
                        return true;
                    default:
                        return false;
                }
            }

            private void finishDrag() {
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                if (moved) {
                    if (params == null) return;
                    SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
                    prefs.edit()
                            .putInt(panelMode ? "panelX" : "bubbleX", params.x)
                            .putInt(panelMode ? "panelY" : "bubbleY", params.y)
                            .apply();
                } else if (onTap != null) {
                    onTap.run();
                }
                moved = false;
            }
        };
    }

    /** 拖右下角把手自由调节面板宽高，松手保存，下次打开还是这个大小。
     * 只认起始 pointerId；系统取消恢复原大小和位置、不保存。 */
    private View.OnTouchListener resizeListener() {
        return new View.OnTouchListener() {
            private float downX, downY;
            private int startW, startH, startX, startY;
            private int activePointerId = MotionEvent.INVALID_POINTER_ID;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        activePointerId = e.getPointerId(0);
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startW = params == null ? 0 : params.width;
                        startH = params == null ? 0 : params.height;
                        startX = params == null ? 0 : params.x;
                        startY = params == null ? 0 : params.y;
                        return true;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (params == null || rootView == null
                                || activePointerId == MotionEvent.INVALID_POINTER_ID) return true;
                        int idx = e.findPointerIndex(activePointerId);
                        if (idx < 0) return true;
                        DisplayMetrics dm = getResources().getDisplayMetrics();
                        int w = startW + Math.round(e.getRawX() - e.getX(0) + e.getX(idx) - downX);
                        int h = startH + Math.round(e.getRawY() - e.getY(0) + e.getY(idx) - downY);
                        // 不小于最小可用尺寸、不超出屏幕（留 8dp 边）
                        int minW = panelMinWidth(dm), minH = panelMinHeight(dm);
                        params.width = Math.max(minW,
                                Math.min(w, Math.max(minW, dm.widthPixels - dp(8))));
                        params.height = Math.max(minH,
                                Math.min(h, Math.max(minH, dm.heightPixels - dp(8))));
                        // 变大后别把窗口顶出屏幕右/下边
                        params.x = Math.max(0, Math.min(params.x,
                                Math.max(0, dm.widthPixels - params.width)));
                        params.y = Math.max(0, Math.min(params.y,
                                Math.max(0, dm.heightPixels - params.height)));
                        try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) {}
                        return true;
                    }
                    case MotionEvent.ACTION_POINTER_UP:
                    case MotionEvent.ACTION_UP:
                        if (e.getPointerId(e.getActionIndex()) != activePointerId) return true;
                        activePointerId = MotionEvent.INVALID_POINTER_ID;
                        if (params != null) {
                            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
                            prefs.edit()
                                    .putInt("panelW", params.width)
                                    .putInt("panelH", params.height)
                                    .putInt("panelX", params.x)
                                    .putInt("panelY", params.y)
                                    .apply();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        activePointerId = MotionEvent.INVALID_POINTER_ID;
                        if (params != null && rootView != null) {
                            params.width = startW;
                            params.height = startH;
                            params.x = startX;
                            params.y = startY;
                            try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) {}
                        }
                        return true;
                    default:
                        return false;
                }
            }
        };
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s == null ? "" : s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private TextView headerButton(String label, String description,
                                  View.OnClickListener click) {
        TextView b = text(label, 18, Color.WHITE, true);
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(dp(32));
        b.setPadding(dp(4), dp(4), dp(4), dp(4));
        b.setContentDescription(description);
        b.setOnClickListener(click);
        return b;
    }

    private View buildBubble() {
        TextView bubble = text("短", 20, Color.WHITE, true);
        bubble.setGravity(Gravity.CENTER);
        bubble.setBackground(rounded(Color.parseColor("#0F766E"), 28));
        bubble.setElevation(dp(6));
        bubble.setOnTouchListener(dragListener(() -> {
            panelMode = true;
            showWindow();
        }));
        return bubble;
    }

    private View buildPanel() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(rounded(Color.WHITE, 16));
        root.setElevation(dp(8));
        root.setClipToOutline(true);

        // 透明度滑杆行：默认隐藏，点标题栏「◐」展开/收起
        LinearLayout alphaRow = new LinearLayout(this);
        alphaRow.setOrientation(LinearLayout.HORIZONTAL);
        alphaRow.setGravity(Gravity.CENTER_VERTICAL);
        setBgColor(alphaRow, Color.parseColor("#E0F2F1"));
        alphaRow.setPadding(dp(12), dp(2), dp(12), dp(2));
        alphaRow.setVisibility(View.GONE);
        TextView alphaLabel = text("背景透明度 " + alphaPercent + "%", 12,
                Color.parseColor("#1E293B"), true);
        alphaRow.addView(alphaLabel);
        SeekBar alphaBar = new SeekBar(this);
        alphaBar.setMax(80); // 20%~100%，最低 20% 免得淡到找不到窗
        alphaBar.setProgress(alphaPercent - 20);
        alphaBar.setContentDescription("调节悬浮窗背景透明度，文字不变");
        alphaBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                alphaPercent = 20 + progress;
                alphaLabel.setText("背景透明度 " + alphaPercent + "%");
                applyBackgroundAlpha(); // 0.1.154 只改背景，文字不变
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putInt("panelAlpha", alphaPercent).apply();
            }
        });
        alphaRow.addView(alphaBar, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // 标题栏：拖动把手 +「+」再选一条加入（透明度左边）/「◐」调节透明度 /「十」按比例放大 /「—」收起 /「✕」关闭
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        setBgColor(header, Color.parseColor("#0F766E"));
        header.setPadding(dp(12), dp(4), dp(4), dp(4));
        TextView grip = text("⠿ 快捷短语悬浮窗", 14, Color.WHITE, true);
        grip.setMaxLines(1);
        grip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(grip, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(headerButton("+", "再选一条标题加入悬浮窗", v -> openMain(true)));
        header.addView(headerButton("◐", "调节背景透明度", v ->
                alphaRow.setVisibility(alphaRow.getVisibility() == View.VISIBLE
                        ? View.GONE : View.VISIBLE)));
        header.addView(headerButton("十", "按比例放大悬浮窗", v -> enlargePanel())); // 0.1.150 十改按比例放大，长宽一起变大
        header.addView(headerButton("—", "收起悬浮窗", v -> {
            panelMode = false;
            showWindow();
        }));
        header.addView(headerButton("✕", "关闭悬浮窗", v -> stopSelf()));
        header.setOnTouchListener(dragListener(null));
        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(alphaRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        panelScrollView = scroll;
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(8), dp(8), dp(8), dp(8));
        buildContent(content);
        scroll.addView(content);
        final int restoreY = savedPanelScrollY;
        if (restoreY > 0) scroll.post(() -> scroll.scrollTo(0, restoreY));
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底栏：左边提示，右下角把手拖动自由调节窗口大小
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        setBgColor(footer, Color.parseColor("#E0F2F1"));
        footer.setPadding(dp(12), dp(2), dp(2), dp(2));
        TextView hint = text("点短语复制 · +加一条 · ◐背景透明度 · 十放大 · 拖右下角调大小", 11,
                Color.parseColor("#5B6B82"), false);
        footer.addView(hint, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView resizeGrip = text("↘", 20, Color.parseColor("#0F766E"), true);
        resizeGrip.setGravity(Gravity.CENTER);
        resizeGrip.setPadding(dp(10), dp(4), dp(10), dp(4));
        resizeGrip.setOnTouchListener(resizeListener());
        footer.addView(resizeGrip);
        root.addView(footer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return root;
    }

    /** 打开主程序：「+」打开并让主程序进入再选一条加入的点选模式、不关窗。 */
    private void openMain(boolean addPick) {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (addPick) open.putExtra(EXTRA_ADD_PICK, true);
        try { startActivity(open); } catch (Exception ignored) {}
    }

    /** 0.1.150 点「十」按比例放大：长宽同乘 1.15，不超出屏幕，位置收回屏内并保存大小。 */
    private void enlargePanel() {
        if (params == null || rootView == null || !panelMode) return;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int maxW = Math.max(panelMinWidth(dm), dm.widthPixels - dp(8));
        int maxH = Math.max(panelMinHeight(dm), dm.heightPixels - dp(8));
        double scale = 1.15;
        // 任一方向先到上限时按该方向实际倍率同步另一方向，保持比例
        scale = Math.min(scale, (double) maxW / Math.max(1, params.width));
        scale = Math.min(scale, (double) maxH / Math.max(1, params.height));
        if (scale <= 1.001) {
            Toast.makeText(this, "悬浮窗已放大到最大", Toast.LENGTH_SHORT).show();
            return;
        }
        params.width = Math.max(panelMinWidth(dm), Math.min(maxW, Math.round(params.width * (float) scale)));
        params.height = Math.max(panelMinHeight(dm), Math.min(maxH, Math.round(params.height * (float) scale)));
        params.x = Math.max(0, Math.min(params.x, Math.max(0, dm.widthPixels - params.width)));
        params.y = Math.max(0, Math.min(params.y, Math.max(0, dm.heightPixels - params.height)));
        try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) {}
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putInt("panelW", params.width)
                .putInt("panelH", params.height)
                .putInt("panelX", params.x)
                .putInt("panelY", params.y)
                .apply();
    }

    /**
     * 点短语复制：不能在悬浮窗服务里直接写剪贴板——服务没有焦点窗口，
     * 不少系统会拦截后台写剪贴板（0.0.47 真机点短语复制不进去）。
     * 改拉起全透明 CopyActivity，等它获焦后按 App 内同一路径复制，
     * 复制完立即关闭回到桌面。已授予的「显示在其他应用上层」权限
     * 豁免后台启动 Activity 限制。万一拉起抛错，再退回服务直写兜底。
     */
    private void copyViaActivity(String copyText) {
        try {
            Intent intent = new Intent(this, CopyActivity.class);
            intent.putExtra(CopyActivity.EXTRA_TEXT, copyText);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION
                    | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            startActivity(intent);
        } catch (Exception e) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("快捷短语", copyText));
                Toast toast = Toast.makeText(this, "✓ 已复制", Toast.LENGTH_SHORT);
                toast.show();
                // 「已复制」停留缩短一半（约 0.5 秒）
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed(toast::cancel, 500);
            } catch (Exception ignored) {
                Toast.makeText(this, "复制失败，请打开 App 复制", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private static int parseColorOr(String hex, int fallback) {
        try {
            if (hex != null && hex.matches("#[0-9a-fA-F]{6}")) return Color.parseColor(hex);
        } catch (Exception ignored) {}
        return fallback;
    }

    /** 双层内容（0.1.157）：启用解释复制点解释或内容合并复制解释+内容；关闭不能复制解释、能复制内容；长按不再复制。 */
    private void addDualLayers(LinearLayout parent, JSONObject p, String copyText) {
        addDualLayers(parent, p, copyText, -1);
    }

    private void addDualLayers(LinearLayout parent, JSONObject p, String copyText, int bodyColor) {
        String explain = p.optString("explain", p.optString("note", ""));
        boolean bottom = "bottom".equals(p.optString("explainPos", ""));
        boolean explainCopy = p.optBoolean("explainCopy", false);
        boolean explainOpen = p.optBoolean("explainOpen", false);
        String merged = !explainCopy || explain.trim().isEmpty() ? copyText
                : (copyText.trim().isEmpty() ? explain
                : (bottom ? copyText + " " + explain : explain + " " + copyText));
        boolean bodyNoCopy = p.optBoolean("eyeClosed", false); // 0.1.141 关闭复制的备注仍显示、只是点不动
        TextView body = text(copyText.isEmpty() ? "待填写" : copyText, 15,
                copyText.isEmpty() ? Color.parseColor("#9AB3B9")
                        : (bodyColor >= 0 ? (bodyNoCopy ? NO_COPY_GRAY : bodyColor) : Color.parseColor("#0F766E")), !copyText.isEmpty() && !bodyNoCopy); // 0.1.150 不能复制的备注灰色
        if (!copyText.isEmpty() && !bodyNoCopy) { body.setBackground(rounded(Color.parseColor("#CCFBF1"), 8)); body.setPadding(dp(6), dp(2), dp(6), dp(2)); }
        body.setSingleLine(true);
        body.setEllipsize(TextUtils.TruncateAt.MARQUEE); // 同行放不下走动显示，不只截断
        body.setMarqueeRepeatLimit(-1);
        body.setSelected(true);
        TextView exp = explain.isEmpty() && !explainOpen ? null
                : text(explain.isEmpty() ? "待填写" : explain, 12,
                        explainCopy && !explain.isEmpty() ? Color.parseColor("#0F766E") : Color.parseColor("#8A97AD"),
                        explainCopy && !explain.isEmpty());
        if (exp != null) { exp.setSingleLine(true); exp.setEllipsize(TextUtils.TruncateAt.MARQUEE); exp.setMarqueeRepeatLimit(-1); exp.setSelected(true);
            if (explainCopy && !explain.isEmpty()) { exp.setBackground(rounded(Color.parseColor("#CCFBF1"), 8)); exp.setPadding(dp(6), dp(2), dp(6), dp(2)); } }
        // 0.1.169 悬浮窗双内容同一行：解释与内容横排，顺序仍按解释在上/下设置对应左右
        LinearLayout dualRow = new LinearLayout(this);
        dualRow.setOrientation(LinearLayout.HORIZONTAL);
        dualRow.setGravity(Gravity.CENTER_VERTICAL);
        // 同行宽度按文字长短分（夹在 4..24），短解释不占一半、长内容不被挤到只剩一半
        float bodyWeight = Math.max(4f, Math.min(24f, copyText.trim().length()));
        float expWeight = Math.max(4f, Math.min(24f, explain.trim().length()));
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, exp == null ? 1f : bodyWeight);
        LinearLayout.LayoutParams expLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, expWeight);
        if (exp != null && !bottom) {
            dualRow.addView(exp, expLp);
            dualRow.addView(body, bodyLp);
        } else {
            dualRow.addView(body, bodyLp);
            if (exp != null) dualRow.addView(exp, expLp);
        }
        parent.addView(dualRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        body.setOnClickListener(v -> {
            if (bodyNoCopy || merged.trim().isEmpty()) return;
            copyViaActivity(merged);
        });
        body.setOnLongClickListener(v -> true); // 长按双内容不再复制
        if (exp != null) {
            exp.setOnClickListener(v -> {
                if (!explainCopy || explain.trim().isEmpty()) return;
                copyViaActivity(bodyNoCopy ? explain : merged);
            });
            exp.setOnLongClickListener(v -> true); // 长按双内容不再复制
        }
    }

    /** 0.1.142 悬浮窗说明：单行省略，默认黑色，启用复制高亮可点复制；吸附时在标题下面、内容上面贴紧。 */
    private void addShuomingRows(LinearLayout content, JSONObject p) { addShuomingRows(content, p, false); }
    private void addShuomingRows(LinearLayout content, JSONObject p, boolean insideCard) {
        boolean adsorb = p.optBoolean("adsorb", false);
        JSONArray list = p.optJSONArray("shuoming");
        if (list == null) return;
        for (int k = 0; k < list.length(); k++) {
            JSONObject item = list.optJSONObject(k);
            if (item == null) continue;
            final String smText = item.optString("text", "");
            if (smText.trim().isEmpty()) continue;
            final boolean smCopy = item.optBoolean("copy", false);
            TextView sm = text(smText.replaceAll("\\s*\\n\\s*", " "), 12.5f,
                    smCopy ? shuomingColor : NO_COPY_GRAY, smCopy); // 0.1.150 不能复制的说明灰色
            if (smCopy) sm.setBackground(rounded(Color.parseColor("#CCFBF1"), 8)); // 0.1.35 能复制高亮
            sm.setSingleLine(true);
            sm.setEllipsize(TextUtils.TruncateAt.END);
            sm.setPadding(dp(insideCard ? (smCopy ? 6 : 0) : (adsorb ? 16 : 18)), dp(adsorb ? 1 : 3), dp(insideCard ? 6 : 10), dp(adsorb ? 0 : 3));
            LinearLayout.LayoutParams smp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            smp.topMargin = insideCard ? dp(2) : (adsorb ? dp(6) : dp(2));
            if (adsorb) smp.bottomMargin = 0; // 贴紧下面内容框
            if (smCopy) sm.setOnClickListener(v -> copyViaActivity(smText));
            content.addView(sm, smp);
        }
    }

    /** 0.1.143 悬浮窗吸附备注：嵌进内容框里、贴在内容下面，字号和说明一样小（12.5），默认黑色，能复制高亮可点。 */
    private void addRemarkRows(LinearLayout parent, JSONObject p) {
        JSONArray list = p.optJSONArray("remarks");
        if (list == null) return;
        for (int k = 0; k < list.length(); k++) {
            JSONObject item = list.optJSONObject(k);
            if (item == null) continue;
            final String remText = item.optString("text", "");
            if (remText.trim().isEmpty()) continue;
            final boolean remCopy = item.optBoolean("copy", false);
            TextView rem = text(remText.replaceAll("\\s*\\n\\s*", " "), 12.5f, remCopy ? remark2Color : NO_COPY_GRAY, remCopy); // 0.1.150 不能复制的备注灰色
            if (remCopy) rem.setBackground(rounded(Color.parseColor("#CCFBF1"), 8));
            rem.setSingleLine(true);
            rem.setEllipsize(TextUtils.TruncateAt.END);
            rem.setPadding(dp(remCopy ? 6 : 0), dp(1), dp(6), dp(1));
            LinearLayout.LayoutParams rmp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rmp.topMargin = dp(2); // 贴紧上面内容
            if (remCopy) rem.setOnClickListener(v -> copyViaActivity(remText));
            parent.addView(rem, rmp);
            addShuomingRows(parent, item, true); // 0.1.174 吸附备注的说明紧跟这条备注，多条时顺序不乱
        }
    }

    /** 0.1.140 悬浮窗照片：一排缩略图横滑，位置按当前内容顺序。 */
    private void addPhotoRows(LinearLayout content, JSONObject p) {
        JSONArray list = p.optJSONArray("photos");
        if (list == null || list.length() == 0) return;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int k = 0; k < list.length(); k++) {
            String src = list.optString(k, "");
            int comma = src.indexOf(',');
            if (!src.startsWith("data:image/") || comma < 0) continue;
            try {
                byte[] bytes = Base64.decode(src.substring(comma + 1), Base64.DEFAULT);
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                BitmapFactory.Options opts = new BitmapFactory.Options();
                int sample = 1;
                while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) sample *= 2;
                opts.inSampleSize = sample;
                Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                if (bmp == null) continue;
                ImageView iv = new ImageView(this);
                iv.setImageBitmap(bmp);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setBackground(rounded(Color.parseColor("#EEF4FB"), 8));
                LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(72), dp(72));
                ip.rightMargin = dp(6);
                row.addView(iv, ip);
            } catch (Exception ignored) {}
        }
        if (row.getChildCount() == 0) return;
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.addView(row);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hp.topMargin = dp(4);
        hp.leftMargin = dp(10);
        content.addView(hsv, hp);
    }

    /** 分割线的一段线：实线/虚线/点线/双线，按颜色和粗细画在中间。 */
    private View dividerLineView(final String line, final int color, final int widthDp) {
        return new View(this) {
            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                paint.setColor(color);
                paint.setStrokeWidth(Math.max(1f, dp(widthDp)));
                float cy = getHeight() / 2f;
                if ("dashed".equals(line)) {
                    paint.setPathEffect(new DashPathEffect(
                            new float[]{dp(6), dp(4)}, 0));
                    canvas.drawLine(0, cy, getWidth(), cy, paint);
                } else if ("dotted".equals(line)) {
                    paint.setStrokeCap(Paint.Cap.ROUND);
                    paint.setPathEffect(new DashPathEffect(
                            new float[]{0.1f, dp(4)}, 0));
                    canvas.drawLine(0, cy, getWidth(), cy, paint);
                } else if ("double".equals(line)) {
                    float gap = Math.max(dp(2), dp(widthDp));
                    canvas.drawLine(0, cy - gap / 2f, getWidth(), cy - gap / 2f, paint);
                    canvas.drawLine(0, cy + gap / 2f, getWidth(), cy + gap / 2f, paint);
                } else {
                    canvas.drawLine(0, cy, getWidth(), cy, paint);
                }
            }
        };
    }

    private void buildContent(LinearLayout content) {
        content.removeAllViews();
        for (int i = 0; i < titles.length(); i++) {
            JSONObject g = titles.optJSONObject(i);
            if (g == null) continue;
            final int idx = i;
            JSONArray phrases = g.optJSONArray("phrases");
            int count = phrases == null ? 0 : phrases.length();
            int realCount = 0; // 分割线/备注不算短语条数
            for (int j = 0; j < count; j++) {
                JSONObject pp = phrases.optJSONObject(j);
                if (pp == null) continue;
                String tt = pp.optString("type", "");
                if ((!"divider".equals(tt) && !"remark".equals(tt) && !"shuoming".equals(tt) && !"photo".equals(tt)
                        && !pp.optBoolean("remark", false))
                        || ("shuoming".equals(tt) && pp.optBoolean("standalone", false))) realCount++; // 0.1.174 整行说明计入条数，吸附说明不计；无标题备注不算
            }
            boolean open = expandedIdx.contains(idx);

            TextView head = text((open ? "▾ " : "▸ ")
                    + (g.optBoolean("hideName", false) ? "" : g.optString("name", "标题") + "  · ")
                    + realCount + " 条", 15, Color.parseColor("#1E293B"), true);
            head.setBackground(rounded(Color.parseColor("#E0F2F1"), 10));
            head.setPadding(dp(10), dp(9), dp(10), dp(9));
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            hp.topMargin = i == 0 ? 0 : dp(8);
            content.addView(head, hp);
            head.setOnClickListener(v -> {
                if (expandedIdx.contains(idx)) expandedIdx.remove(idx);
                else expandedIdx.add(idx);
                final int keepY = panelScrollView == null ? savedPanelScrollY
                        : panelScrollView.getScrollY();
                savedPanelScrollY = keepY;
                buildContent(content);
                if (panelScrollView != null) {
                    panelScrollView.post(() -> panelScrollView.scrollTo(0, keepY));
                }
            });

            if (!open) continue;
            if (count == 0) {
                TextView empty = text("还没有短语", 13, Color.parseColor("#8A97AD"), false);
                empty.setPadding(dp(10), dp(8), dp(10), dp(8));
                content.addView(empty);
                continue;
            }
            for (int j = 0; j < count; j++) {
                JSONObject p = phrases.optJSONObject(j);
                if (p == null) continue;
                if ("shuoming".equals(p.optString("type", ""))) { addShuomingRows(content, p); continue; }
                if ("photo".equals(p.optString("type", ""))) { addPhotoRows(content, p); continue; }
                if ("free".equals(p.optString("type", ""))) {
                    // 自由标题（0.0.118）：左边眼睛状态、右边一整行内容；眼睛闭上点不动（只管复制，不是隐私）
                    final String freeText = p.optString("text", "");
                    final boolean eyeClosed = p.optBoolean("eyeClosed", false);
                    LinearLayout freeRow = new LinearLayout(this);
                    freeRow.setOrientation(LinearLayout.HORIZONTAL);
                    freeRow.setGravity(Gravity.CENTER_VERTICAL);
                    boolean adsorbRemark = p.optBoolean("adsorb", false); // 0.1.140 备注吸附内容下面贴紧、无眼睛
                    freeRow.setPadding(dp(10), dp(adsorbRemark ? 1 : 8), dp(10), dp(adsorbRemark ? 2 : 8));
                    if (!adsorbRemark) freeRow.setBackground(rounded(Color.parseColor("#F5F7FC"), 10));
                    LinearLayout.LayoutParams frp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
                    frp.topMargin = adsorbRemark ? 0 : dp(6);
                    if (adsorbRemark) frp.leftMargin = dp(6);
                    TextView eye = text(eyeClosed ? "🙈" : "👁", 15,
                            eyeClosed ? Color.parseColor("#9AB3B9") : Color.parseColor("#0F766E"), false);
                    eye.setPadding(0, 0, dp(8), 0);
                    if (!adsorbRemark) freeRow.addView(eye);
                    LinearLayout freeLayers = new LinearLayout(this);
                    freeLayers.setOrientation(LinearLayout.VERTICAL);
                    addShuomingRows(freeLayers, p, true); // 0.1.142 说明在内容上面吸附
                    if (p.optBoolean("remark", false)) {
                        // 0.1.143 无卡可嵌的备注（整行/一级/内容隐藏时）也和说明一样小字，不再 15 号大字
                        int freeRemColor = "group".equals(p.optString("scope", "")) ? remark1Color : remark2Color; // 0.1.174 一级无标题备注用一级颜色
                        TextView remSmall = text(freeText.isEmpty() ? "待填写" : freeText, 12.5f,
                                (eyeClosed || freeText.isEmpty()) ? NO_COPY_GRAY : freeRemColor, !eyeClosed && !freeText.isEmpty()); // 0.1.150 不能复制的备注灰色
                        if (!eyeClosed && !freeText.isEmpty()) { remSmall.setBackground(rounded(Color.parseColor("#CCFBF1"), 8)); remSmall.setPadding(dp(6), dp(2), dp(6), dp(2)); }
                        if ("group".equals(p.optString("scope", "")) || adsorbRemark) { // 一级/吸附备注单行；整行备注保留换行多行显示
                            remSmall.setSingleLine(true);
                            remSmall.setEllipsize(TextUtils.TruncateAt.END);
                        }
                        remSmall.setOnClickListener(v -> { if (!eyeClosed && !freeText.trim().isEmpty()) copyViaActivity(freeText); });
                        freeLayers.addView(remSmall);
                    } else {
                        addDualLayers(freeLayers, p, freeText, adsorbRemark ? remark2Color : -1);
                    }
                    addRemarkRows(freeLayers, p); // 0.1.143 吸附备注在内容下面
                    freeRow.addView(freeLayers, new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    content.addView(freeRow, frp);
                    continue;
                }
                if ("remark".equals(p.optString("type", ""))) {
                    // 备注（0.0.80）：左边标题（可留空）、右边备注内容，灰色小字矮行；点右边只复制备注内容
                    // 0.0.118：hideTitle 不生成左边标题框；noCopy 关闭复制点不动
                    final String remarkText = p.optString("text", "");
                    String remarkTitle = p.optString("title", "");
                    final boolean hideTitle = p.optBoolean("hideTitle", false);
                    final boolean noCopy = p.optBoolean("noCopy", false);
                    LinearLayout remarkRow = new LinearLayout(this);
                    remarkRow.setOrientation(LinearLayout.HORIZONTAL);
                    remarkRow.setGravity(Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams rmp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
                    rmp.topMargin = dp(5);
                    int remColor = "group".equals(p.optString("scope", "")) ? remark1Color : remark2Color;
                    TextView remTitle = text(remarkTitle.isEmpty() ? "备注" : remarkTitle, 12,
                            noCopy ? NO_COPY_GRAY : remColor, !remarkTitle.isEmpty() && !noCopy); // 0.1.150 不能复制的备注灰色
                    remTitle.setGravity(Gravity.CENTER_VERTICAL);
                    remTitle.setBackground(roundedCorners(Color.parseColor("#EEF4FB"), 9, 0, 0, 9)); // 0.0.100：左格右角直角，与右格拼成一个整体，中间不露缝
                    remTitle.setPadding(dp(7), dp(5), dp(7), dp(5));
                    remTitle.setMinHeight(dp(34));
                    LinearLayout.LayoutParams rtp = new LinearLayout.LayoutParams(
                            dp(76), LinearLayout.LayoutParams.WRAP_CONTENT);
                    rtp.rightMargin = 0; // 左右格无间隔拼接，中间没有缝可露
                    if (!hideTitle) remarkRow.addView(remTitle, rtp);
                    TextView rem = text(remarkText.isEmpty() ? "待填写" : remarkText, 12.5f,
                            (remarkText.isEmpty() || noCopy) ? NO_COPY_GRAY : remColor, !noCopy && !remarkText.isEmpty()); // 0.1.150 不能复制的备注灰色
                    rem.setGravity(Gravity.CENTER_VERTICAL);
                    if ("group".equals(p.optString("scope", ""))) {
                        // 一级备注单行显示，长了省略；点右边仍复制完整内容
                        rem.setSingleLine(true);
                        rem.setEllipsize(TextUtils.TruncateAt.END);
                        remTitle.setSingleLine(true);
                        remTitle.setEllipsize(TextUtils.TruncateAt.END);
                    } // 0.1.174 有标题二级备注保留换行多行显示，复制原文
                    rem.setBackground(hideTitle
                            ? rounded(Color.parseColor(noCopy ? "#EEF4FB" : "#CCFBF1"), 9)
                            : roundedCorners(Color.parseColor(noCopy ? "#EEF4FB" : "#CCFBF1"), 0, 9, 9, 0));
                    rem.setPadding(dp(8), dp(5), dp(8), dp(5));
                    rem.setMinHeight(dp(34));
                    LinearLayout.LayoutParams rbp = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    remarkRow.addView(rem, rbp);
                    rem.setOnClickListener(v -> {
                        if (noCopy || remarkText.trim().isEmpty()) return; // 关闭复制点不动
                        rem.setBackground(hideTitle
                                ? rounded(Color.parseColor("#99F6E4"), 9)
                                : roundedCorners(Color.parseColor("#99F6E4"), 0, 9, 9, 0));
                        rem.postDelayed(() -> rem.setBackground(hideTitle
                                ? rounded(Color.parseColor(noCopy ? "#EEF4FB" : "#CCFBF1"), 9)
                                : roundedCorners(Color.parseColor(noCopy ? "#EEF4FB" : "#CCFBF1"), 0, 9, 9, 0)), 650);
                        copyViaActivity(remarkText);
                    });
                    content.addView(remarkRow, rmp);
                    addShuomingRows(content, p);
                    continue;
                }
                if ("divider".equals(p.optString("type", ""))) {
                    // 按这条分割线的线型/颜色/粗细画，中间文字居中，两边是线
                    String label = p.optString("label", "").trim(); // 有字显示、没字（含纯空格）不显示
                    String line = p.optString("divLine", "solid");
                    int color = parseColorOr(p.optString("divColor", ""),
                            Color.parseColor("#0F766E"));
                    int widthDp = p.optInt("divWidth", 2);
                    if (widthDp != 1 && widthDp != 2 && widthDp != 4) widthDp = 2;
                    LinearLayout divRow = new LinearLayout(this);
                    divRow.setOrientation(LinearLayout.HORIZONTAL);
                    divRow.setGravity(Gravity.CENTER_VERTICAL);
                    divRow.setPadding(dp(6), dp(2), dp(6), dp(2)); // 上下留的空间减少
                    LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(
                            0, dp(Math.max(6, widthDp + 4)), 1f);
                    divRow.addView(dividerLineView(line, color, widthDp), lineLp);
                    if (!label.isEmpty()) {
                        TextView divLabel = text(label, 12,
                                Color.parseColor("#64748B"), false);
                        divLabel.setBackground(rounded(Color.parseColor("#EEF4FB"), 999));
                        divLabel.setPadding(dp(12), dp(1), dp(12), dp(1));
                        LinearLayout.LayoutParams labLp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT);
                        labLp.leftMargin = dp(6);
                        labLp.rightMargin = dp(6);
                        divRow.addView(divLabel, labLp);
                        divRow.addView(dividerLineView(line, color, widthDp),
                                new LinearLayout.LayoutParams(0, dp(Math.max(6, widthDp + 4)), 1f));
                    }
                    LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
                    divLp.topMargin = dp(2);
                    divLp.bottomMargin = dp(2);
                    content.addView(divRow, divLp);
                    continue;
                }
                final String copyText = p.optString("text", "");
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(10), dp(8), dp(10), dp(8));
                row.setBackground(rounded(Color.parseColor("#F5F7FC"), 10));
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rp.topMargin = dp(6);
                String title = p.optString("title", "");
                if (!title.isEmpty()) {
                    row.addView(text(title, 12, Color.parseColor("#0F766E"), true));
                }
                addShuomingRows(row, p, true); // 0.1.142 说明在标题下面、内容上面吸附
                addDualLayers(row, p, copyText);
                addRemarkRows(row, p); // 0.1.143 吸附备注小字贴在内容框里下面
                content.addView(row, rp);
            }
        }
    }
}
