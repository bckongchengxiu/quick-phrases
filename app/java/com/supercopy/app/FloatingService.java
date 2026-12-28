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
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;

/**
 * 悬浮窗：把单条/多条标题展开订到桌面（盖在其他 App 上层）。
 * 内容是点「悬浮到桌面」那一刻的快照（标题名+短语标题/内容/说明/分割线/备注标题和内容，
 * 不带照片）；标题后来改了，重新悬浮一次刷新。点短语直接复制内容。
 * 面板可拖标题栏移动，标题栏「+」弹出主程序再选一条标题加入悬浮窗（在透明度「◐」左边）、
 * 「◐」调节透明度、「十」打开 App 后关闭悬浮窗、
 * 「—」收起成小圆点「短」、「✕」关闭悬浮窗，
 * 点圆点再展开，✕ 关闭。
 * 需要系统「显示在其他应用上层」权限（SYSTEM_ALERT_WINDOW），
 * 由 MainActivity 引导用户去系统设置开启。
 */
public class FloatingService extends Service {
    public static final String ACTION_SHOW = "com.supercopy.app.FLOATING_SHOW";
    public static final String ACTION_STOP = "com.supercopy.app.FLOATING_STOP";
    public static final String EXTRA_JSON = "floating_json";
    /** 点标题栏「+」打开主程序时带上：主程序进入「再选一条加入悬浮窗」点选模式。 */
    public static final String EXTRA_ADD_PICK = "floating_add_pick";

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
    private int remark1Color = Color.parseColor("#5B6B82"); // 一级备注颜色（0.0.101，主程序快照带入）
    private int remark2Color = Color.parseColor("#5B6B82"); // 二级备注颜色
    private final Set<Integer> expandedIdx = new HashSet<>();
    private boolean panelMode = true;
    /** 悬浮窗存活期间也收集最近外部复制（系统/厂商权限允许时），供历史页多点依次保存。 */
    private ClipboardManager clipboardManager;
    private ClipboardManager.OnPrimaryClipChangedListener clipboardListener;
    private int alphaPercent = 100; // 悬浮窗不透明度 20~100%，「◐」滑杆调节并保存

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        try {
            clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            clipboardListener = () -> ClipboardRecent.captureCurrent(FloatingService.this);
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
            stopSelf();
            return START_NOT_STICKY;
        }
        // 前台服务必须尽快 startForeground，否则系统会杀进程
        try {
            startForegroundCompat();
        } catch (Exception ignored) {}
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String json = intent == null ? null : intent.getStringExtra(EXTRA_JSON);
        if (json != null && !json.isEmpty()) {
            prefs.edit().putString("payload", json).apply();
        } else {
            json = prefs.getString("payload", "");
        }
        if (json == null || json.isEmpty() || !canDraw()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            JSONObject root = new JSONObject(json);
            titles = root.optJSONArray("titles");
            if (titles == null) titles = new JSONArray();
            remark1Color = parseColorOr(root.optString("remark1Color", ""), Color.parseColor("#5B6B82"));
            remark2Color = parseColorOr(root.optString("remark2Color", ""), Color.parseColor("#5B6B82"));
        } catch (Exception e) {
            titles = new JSONArray();
        }
        if (titles.length() == 0) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // 单条/多条标题默认全部展开订在桌面上，点标题头可收起单个
        expandedIdx.clear();
        for (int i = 0; i < titles.length(); i++) expandedIdx.add(i);
        panelMode = true;
        running = true;
        showWindow();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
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

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    // 四个角分别设圆角（左上/右上/右下/左下）：备注左右格相邻角用 0，拼成一个整体不露缝（0.0.100）
    private GradientDrawable roundedCorners(int color, int tl, int tr, int br, int bl) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadii(new float[]{dp(tl), dp(tl), dp(tr), dp(tr), dp(br), dp(br), dp(bl), dp(bl)});
        return d;
    }

    private void removeWindow() {
        if (rootView != null && wm != null) {
            try { wm.removeView(rootView); } catch (Exception ignored) {}
        }
        rootView = null;
        params = null;
    }

    private void showWindow() {
        removeWindow();
        if (!canDraw()) {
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
            width = Math.max(dp(220), Math.min(width, Math.max(dp(220), dm.widthPixels - dp(8))));
            height = Math.max(dp(260), Math.min(height, Math.max(dp(260), dm.heightPixels - dp(8))));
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
        // 透明度只作用于展开面板；小圆点保持不透明，免得太淡找不到
        params.alpha = panelMode ? alphaPercent / 100f : 1f;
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

    /** 拖动：按住拖动把手/小圆点移动，松手保存位置；没拖动则当点击。 */
    private View.OnTouchListener dragListener(final Runnable onTap) {
        return new View.OnTouchListener() {
            private float downX, downY;
            private int startX, startY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = params == null ? 0 : params.x;
                        startY = params == null ? 0 : params.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (params == null || rootView == null) return true;
                        int dx = Math.round(e.getRawX() - downX);
                        int dy = Math.round(e.getRawY() - downY);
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
                    case MotionEvent.ACTION_UP:
                        if (moved) {
                            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
                            prefs.edit()
                                    .putInt(panelMode ? "panelX" : "bubbleX", params.x)
                                    .putInt(panelMode ? "panelY" : "bubbleY", params.y)
                                    .apply();
                        } else if (onTap != null) {
                            onTap.run();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        return true;
                    default:
                        return false;
                }
            }
        };
    }

    /** 拖右下角把手自由调节面板宽高，松手保存，下次打开还是这个大小。 */
    private View.OnTouchListener resizeListener() {
        return new View.OnTouchListener() {
            private float downX, downY;
            private int startW, startH;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startW = params == null ? 0 : params.width;
                        startH = params == null ? 0 : params.height;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (params == null || rootView == null) return true;
                        DisplayMetrics dm = getResources().getDisplayMetrics();
                        int w = startW + Math.round(e.getRawX() - downX);
                        int h = startH + Math.round(e.getRawY() - downY);
                        // 不小于最小可用尺寸、不超出屏幕（留 8dp 边）
                        params.width = Math.max(dp(220),
                                Math.min(w, Math.max(dp(220), dm.widthPixels - dp(8))));
                        params.height = Math.max(dp(260),
                                Math.min(h, Math.max(dp(260), dm.heightPixels - dp(8))));
                        // 变大后别把窗口顶出屏幕右/下边
                        params.x = Math.max(0, Math.min(params.x,
                                Math.max(0, dm.widthPixels - params.width)));
                        params.y = Math.max(0, Math.min(params.y,
                                Math.max(0, dm.heightPixels - params.height)));
                        try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) {}
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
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
        b.setMinWidth(dp(36));
        b.setPadding(dp(6), dp(4), dp(6), dp(4));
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

        // 透明度滑杆行：默认隐藏，点标题栏「十」左边的「◐」展开/收起
        LinearLayout alphaRow = new LinearLayout(this);
        alphaRow.setOrientation(LinearLayout.HORIZONTAL);
        alphaRow.setGravity(Gravity.CENTER_VERTICAL);
        alphaRow.setBackgroundColor(Color.parseColor("#E0F2F1"));
        alphaRow.setPadding(dp(12), dp(2), dp(12), dp(2));
        alphaRow.setVisibility(View.GONE);
        TextView alphaLabel = text("透明度 " + alphaPercent + "%", 12,
                Color.parseColor("#1E293B"), true);
        alphaRow.addView(alphaLabel);
        SeekBar alphaBar = new SeekBar(this);
        alphaBar.setMax(80); // 20%~100%，最低 20% 免得淡到找不到窗
        alphaBar.setProgress(alphaPercent - 20);
        alphaBar.setContentDescription("调节悬浮窗透明度");
        alphaBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                alphaPercent = 20 + progress;
                alphaLabel.setText("透明度 " + alphaPercent + "%");
                if (params != null && rootView != null) {
                    params.alpha = alphaPercent / 100f;
                    try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) {}
                }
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

        // 标题栏：拖动把手 +「+」再选一条加入（透明度左边）/「◐」调节透明度 /「十」打开 App 后关闭悬浮窗 /「—」收起 /「✕」关闭
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(Color.parseColor("#0F766E"));
        header.setPadding(dp(12), dp(4), dp(4), dp(4));
        TextView grip = text("⠿ 快捷短语悬浮窗", 14, Color.WHITE, true);
        grip.setMaxLines(1);
        grip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(grip, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(headerButton("+", "再选一条标题加入悬浮窗", v -> openMain(true)));
        header.addView(headerButton("◐", "调节透明度", v ->
                alphaRow.setVisibility(alphaRow.getVisibility() == View.VISIBLE
                        ? View.GONE : View.VISIBLE)));
        header.addView(headerButton("十", "打开 App 并关闭悬浮窗", v -> openMain(false)));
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
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(8), dp(8), dp(8), dp(8));
        buildContent(content);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底栏：左边提示，右下角把手拖动自由调节窗口大小
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setBackgroundColor(Color.parseColor("#E0F2F1"));
        footer.setPadding(dp(12), dp(2), dp(2), dp(2));
        TextView hint = text("点短语复制 · +加一条 · ◐透明度 · 拖右下角调大小", 11,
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

    /** 打开主程序：「十」弹出主程序后关闭悬浮窗；「+」打开并让主程序进入再选一条加入的点选模式、不关窗。 */
    private void openMain(boolean addPick) {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (addPick) open.putExtra(EXTRA_ADD_PICK, true);
        try { startActivity(open); } catch (Exception ignored) {}
        if (!addPick) stopSelf(); // 点完十弹出主程序后，叉掉悬浮窗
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

    /** 0.1.23 双层内容：按编辑框上下顺序，点层复制该层，长按合并一行。 */
    private void addDualLayers(LinearLayout parent, JSONObject p, String copyText) {
        String explain = p.optString("explain", p.optString("note", ""));
        boolean bottom = "bottom".equals(p.optString("explainPos", ""));
        boolean explainCopy = p.optBoolean("explainCopy", false);
        boolean explainOpen = p.optBoolean("explainOpen", false);
        String merged = explain.isEmpty() ? copyText
                : (bottom ? copyText + " " + explain : explain + " " + copyText);
        TextView body = text(copyText.isEmpty() ? "待填写" : copyText, 15,
                copyText.isEmpty() ? Color.parseColor("#9AB3B9") : Color.parseColor("#0F766E"), !copyText.isEmpty());
        if (!copyText.isEmpty()) { body.setBackground(rounded(Color.parseColor("#CCFBF1"), 8)); body.setPadding(dp(6), dp(2), dp(6), dp(2)); }
        body.setSingleLine(true);
        body.setEllipsize(TextUtils.TruncateAt.END);
        TextView exp = explain.isEmpty() && !explainOpen ? null
                : text(explain.isEmpty() ? "待填写" : explain, 12,
                        explainCopy && !explain.isEmpty() ? Color.parseColor("#0F766E") : Color.parseColor("#8A97AD"),
                        explainCopy && !explain.isEmpty());
        if (exp != null) { exp.setSingleLine(true); exp.setEllipsize(TextUtils.TruncateAt.END);
            if (explainCopy && !explain.isEmpty()) { exp.setBackground(rounded(Color.parseColor("#CCFBF1"), 8)); exp.setPadding(dp(6), dp(2), dp(6), dp(2)); } }
        if (exp != null && !bottom) parent.addView(exp);
        parent.addView(body);
        if (exp != null && bottom) parent.addView(exp);
        body.setOnClickListener(v -> {
            if (copyText.trim().isEmpty()) return;
            copyViaActivity(copyText);
        });
        body.setOnLongClickListener(v -> {
            if (merged.trim().isEmpty()) return true;
            copyViaActivity(merged);
            return true;
        });
        if (exp != null) {
            exp.setOnClickListener(v -> {
                if (!explainCopy || explain.trim().isEmpty()) return;
                copyViaActivity(explain);
            });
            exp.setOnLongClickListener(v -> {
                if (merged.trim().isEmpty()) return true;
                copyViaActivity(merged);
                return true;
            });
        }
    }

    /** 0.1.35 悬浮窗说明：单行省略，启用复制正常色可点复制，未启用灰色点不动。 */
    private void addShuomingRows(LinearLayout content, JSONObject p) {
        JSONArray list = p.optJSONArray("shuoming");
        if (list == null) return;
        for (int k = 0; k < list.length(); k++) {
            JSONObject item = list.optJSONObject(k);
            if (item == null) continue;
            final String smText = item.optString("text", "");
            if (smText.trim().isEmpty()) continue;
            final boolean smCopy = item.optBoolean("copy", false);
            TextView sm = text(smText.replaceAll("\\s*\\n\\s*", " "), 12.5f,
                    smCopy ? Color.parseColor("#0F766E") : Color.parseColor("#8A97AD"), smCopy);
            if (smCopy) sm.setBackground(rounded(Color.parseColor("#CCFBF1"), 8)); // 0.1.35 能复制高亮
            sm.setSingleLine(true);
            sm.setEllipsize(TextUtils.TruncateAt.END);
            sm.setPadding(dp(18), dp(3), dp(10), dp(3));
            LinearLayout.LayoutParams smp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            smp.topMargin = dp(2);
            if (smCopy) sm.setOnClickListener(v -> copyViaActivity(smText));
            content.addView(sm, smp);
        }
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
                if (!"divider".equals(tt) && !"remark".equals(tt) && !"shuoming".equals(tt)) realCount++;
            }
            boolean open = expandedIdx.contains(idx);

            TextView head = text((open ? "▾ " : "▸ ") + g.optString("name", "标题")
                    + "  · " + realCount + " 条", 15, Color.parseColor("#1E293B"), true);
            head.setBackground(rounded(Color.parseColor("#E0F2F1"), 10));
            head.setPadding(dp(10), dp(9), dp(10), dp(9));
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            hp.topMargin = i == 0 ? 0 : dp(8);
            content.addView(head, hp);
            head.setOnClickListener(v -> {
                if (expandedIdx.contains(idx)) expandedIdx.remove(idx);
                else expandedIdx.add(idx);
                buildContent(content);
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
                if ("free".equals(p.optString("type", ""))) {
                    // 自由标题（0.0.118）：左边眼睛状态、右边一整行内容；眼睛闭上点不动（只管复制，不是隐私）
                    final String freeText = p.optString("text", "");
                    final boolean eyeClosed = p.optBoolean("eyeClosed", false);
                    LinearLayout freeRow = new LinearLayout(this);
                    freeRow.setOrientation(LinearLayout.HORIZONTAL);
                    freeRow.setGravity(Gravity.CENTER_VERTICAL);
                    freeRow.setPadding(dp(10), dp(8), dp(10), dp(8));
                    freeRow.setBackground(rounded(Color.parseColor("#F5F7FC"), 10));
                    LinearLayout.LayoutParams frp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
                    frp.topMargin = dp(6);
                    TextView eye = text(eyeClosed ? "🙈" : "👁", 15,
                            eyeClosed ? Color.parseColor("#9AB3B9") : Color.parseColor("#0F766E"), false);
                    eye.setPadding(0, 0, dp(8), 0);
                    freeRow.addView(eye);
                    LinearLayout freeLayers = new LinearLayout(this);
                    freeLayers.setOrientation(LinearLayout.VERTICAL);
                    addDualLayers(freeLayers, p, freeText);
                    freeRow.addView(freeLayers, new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    content.addView(freeRow, frp);
                    addShuomingRows(content, p);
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
                            remColor, !remarkTitle.isEmpty());
                    remTitle.setGravity(Gravity.CENTER_VERTICAL);
                    remTitle.setBackground(roundedCorners(Color.parseColor("#EEF4FB"), 9, 0, 0, 9)); // 0.0.100：左格右角直角，与右格拼成一个整体，中间不露缝
                    remTitle.setPadding(dp(7), dp(5), dp(7), dp(5));
                    remTitle.setMinHeight(dp(34));
                    LinearLayout.LayoutParams rtp = new LinearLayout.LayoutParams(
                            dp(76), LinearLayout.LayoutParams.WRAP_CONTENT);
                    rtp.rightMargin = 0; // 左右格无间隔拼接，中间没有缝可露
                    if (!hideTitle) remarkRow.addView(remTitle, rtp);
                    TextView rem = text(remarkText.isEmpty() ? "待填写" : remarkText, 12.5f,
                            remarkText.isEmpty() || noCopy ? Color.parseColor("#8A97AD") : Color.parseColor("#0F766E"), !noCopy && !remarkText.isEmpty());
                    rem.setGravity(Gravity.CENTER_VERTICAL);
                    if ("group".equals(p.optString("scope", ""))) {
                        // 一级备注单行显示，长了省略；点右边仍复制完整内容
                        rem.setSingleLine(true);
                        rem.setEllipsize(TextUtils.TruncateAt.END);
                        remTitle.setSingleLine(true);
                        remTitle.setEllipsize(TextUtils.TruncateAt.END);
                    }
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
                    String label = p.optString("label", "");
                    TextView div = text(label.isEmpty() ? "————" : "—— " + label + " ——",
                            12, Color.parseColor("#8A97AD"), false);
                    div.setGravity(Gravity.CENTER);
                    div.setPadding(dp(6), dp(2), dp(6), dp(2)); // 0.0.104：分割线上下留的空间减少
                    content.addView(div);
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
                addDualLayers(row, p, copyText);
                content.addView(row, rp);
                addShuomingRows(content, p);
            }
        }
    }
}
