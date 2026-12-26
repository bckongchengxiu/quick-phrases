package com.supercopy.app;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.Locale;

/**
 * 连续复制收集无障碍服务（0.0.86，可选，用户在系统设置里手动打开）。
 *
 * 只做一件事：发现用户在别的 App 里点了「复制/剪切」类按钮后，
 * 稍等复制完成，拉起透明的 ClipboardCaptureActivity 短暂获焦，
 * 把这一条收进最近复制队列。连续复制 5 条就依次收集 5 条，
 * 回历史页多点「从剪贴板粘贴并保存」依次保存、自动去重。
 *
 * 不读屏幕内容、不记录按键、不截图；事件里只看被点控件的文字
 * 是不是复制/剪切。自己 App 里的复制不处理（标签已排除，
 * 这里也跳过本包名）。系统标记敏感的内容不进队列
 * （见 ClipboardRecent）。
 */
public class ClipboardAccessibilityService extends AccessibilityService {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private long lastCaptureAt = 0;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkg = event.getPackageName();
        if (pkg != null && getPackageName().equals(pkg.toString())) return;
        if (!isCopyAction(event)) return;
        long now = System.currentTimeMillis();
        if (now - lastCaptureAt < 350) return; // 同一次复制的重复事件只收一次
        lastCaptureAt = now;
        // 等源 App 把内容写进剪贴板，再拉透明页获焦读取。
        handler.postDelayed(this::launchCapture, 280);
    }

    private boolean isCopyAction(AccessibilityEvent event) {
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return false;
        }
        if (looksLikeCopy(event.getText() == null ? null
                : String.join(" ", event.getText()))) return true;
        CharSequence desc = event.getContentDescription();
        if (desc != null && looksLikeCopy(desc.toString())) return true;
        AccessibilityNodeInfo source = null;
        try {
            source = event.getSource();
            if (source != null) {
                CharSequence t = source.getText();
                if (t != null && looksLikeCopy(t.toString())) return true;
                CharSequence d = source.getContentDescription();
                if (d != null && looksLikeCopy(d.toString())) return true;
            }
        } catch (Exception ignored) {
        } finally {
            if (source != null) {
                try { source.recycle(); } catch (Exception ignored) {}
            }
        }
        return false;
    }

    private boolean looksLikeCopy(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.isEmpty() || t.length() > 40) return false;
        if (t.equals("复制") || t.equals("拷贝") || t.equals("剪切")
                || t.startsWith("复制 ") || t.startsWith("复制：")
                || t.contains("已复制") || t.contains("复制成功")) return true;
        String low = t.toLowerCase(Locale.ROOT);
        return low.equals("copy") || low.equals("cut")
                || low.startsWith("copy ") || low.contains("copied");
    }

    private void launchCapture() {
        try {
            Intent intent = new Intent(this, ClipboardCaptureActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION
                    | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
        } catch (Exception ignored) {
            // 个别系统拦截后台启动时静默跳过，回来点按钮仍能拿到最后一条。
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
