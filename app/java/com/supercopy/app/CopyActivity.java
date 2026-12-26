package com.supercopy.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Toast;

/**
 * 悬浮窗点短语复制用的透明 Activity。
 *
 * 0.0.47 在 FloatingService（后台前台服务、无焦点窗口）里直接
 * setPrimaryClip，真机上能订到桌面但点短语复制不进去：不少国产
 * 系统的隐私层会拦截后台/无焦点应用写剪贴板（静默无-op 或抛错），
 * 而 App 内复制正常正是因为 MainActivity 当时有焦点。
 *
 * 修法：点短语时拉起这个全透明、无动画、不进最近任务的 Activity，
 * 等它拿到窗口焦点（和 App 内复制同一条路径）再写剪贴板、弹
 * 「✓ 已复制」，随即 finish 回到桌面/刚才的 App，悬浮窗仍在上层。
 * 启动它靠已授予的 SYSTEM_ALERT_WINDOW 权限豁免后台启动限制。
 */
public class CopyActivity extends Activity {
    public static final String EXTRA_TEXT = "copy_text";

    private String text = "";
    private boolean done = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);
        String t = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_TEXT);
        text = t == null ? "" : t;
        View v = new View(this);
        v.setBackgroundColor(Color.TRANSPARENT);
        setContentView(v);
        try { getWindow().setDimAmount(0f); } catch (Exception ignored) {}
        if (text.trim().isEmpty()) {
            finishQuietly();
            return;
        }
        // 焦点回调万一没来（个别系统时序差异），兜底稍后也复制一次，
        // 避免点了没反应；done 保证只复制/提示一次。
        handler.postDelayed(this::copyAndFinish, 900);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !done) {
            // 等一帧确保窗口已成为焦点窗口再写剪贴板
            getWindow().getDecorView().post(this::copyAndFinish);
        }
    }

    private void copyAndFinish() {
        if (done) return;
        done = true;
        handler.removeCallbacksAndMessages(null);
        boolean ok = false;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("快捷短语", text));
                ok = true;
            }
        } catch (Exception ignored) {}
        try {
            Toast toast = Toast.makeText(this, ok ? "✓ 已复制" : "复制失败，请打开 App 复制",
                    Toast.LENGTH_SHORT);
            toast.show();
            // 「已复制」停留缩短一半（约 0.5 秒）；失败提示不缩短。
            // 用独立 Handler，finish/onDestroy 清理实例 handler 不会取消它。
            if (ok) new Handler(Looper.getMainLooper()).postDelayed(toast::cancel, 500);
        } catch (Exception ignored) {}
        finishQuietly();
    }

    private void finishQuietly() {
        try { finish(); } catch (Exception ignored) {}
        try { overridePendingTransition(0, 0); } catch (Exception ignored) {}
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
