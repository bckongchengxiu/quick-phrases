package com.supercopy.app;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

/**
 * 连续复制收集用的透明 Activity（0.0.86）。
 *
 * Android 10+ 只有当前获焦的 App（或默认输入法）能读剪贴板，后台
 * 服务和不获焦的悬浮窗都读不到，所以 0.0.85 只靠监听时，在别的
 * App 连续复制多条，回来只能拿到最后一条。
 *
 * 用户在系统无障碍里打开「快捷短语连续复制收集」后，
 * ClipboardAccessibilityService 发现用户点了「复制/剪切」，
 * 就拉起这个全透明、无动画、不进最近任务的 Activity；它拿到
 * 窗口焦点后把当前剪贴板收进最近复制队列，随即 finish 回到
 * 刚才的 App。连续复制几条就依次收集几条，历史页多点
 * 「从剪贴板粘贴并保存」即可依次保存。
 */
public class ClipboardCaptureActivity extends Activity {
    private boolean done = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);
        View v = new View(this);
        v.setBackgroundColor(Color.TRANSPARENT);
        setContentView(v);
        try { getWindow().setDimAmount(0f); } catch (Exception ignored) {}
        // 焦点回调万一没来，兜底稍后也收一次，避免漏掉这一条。
        handler.postDelayed(this::captureAndFinish, 900);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !done) {
            getWindow().getDecorView().post(this::captureAndFinish);
        }
    }

    private void captureAndFinish() {
        if (done) return;
        done = true;
        handler.removeCallbacksAndMessages(null);
        ClipboardRecent.captureChangedFromAccessibility(this);
        try { finish(); } catch (Exception ignored) {}
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
