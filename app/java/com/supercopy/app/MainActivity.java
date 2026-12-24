package com.supercopy.app;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.ClipboardManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int EXPORT_REQUEST = 1002;
    private static final int IMPORT_REQUEST = 1003;
    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private String pendingExport;
    private String pendingSharedText;
    private boolean pageLoaded = false;

    public class Bridge {
        @JavascriptInterface
        public boolean copy(String text) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("快捷短语", text == null ? "" : text));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String paste() {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(MainActivity.this);
                    return t == null ? "" : t.toString();
                }
            } catch (Exception ignored) {}
            return "";
        }

        @JavascriptInterface
        public void exitApp() {
            runOnUiThread(() -> finish());
        }

        @JavascriptInterface
        public void vibrate(int ms) {
            try {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null && v.hasVibrator()) {
                    v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
                }
            } catch (Exception ignored) {}
        }

        /** 导出备份：用系统文件保存（SAF）让用户选保存位置，内容在 onActivityResult 写入。 */
        @JavascriptInterface
        public boolean exportBackup(String json, String filename) {
            try {
                pendingExport = json == null ? "" : json;
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                intent.putExtra(Intent.EXTRA_TITLE,
                        filename == null || filename.isEmpty() ? "快捷短语备份.json" : filename);
                runOnUiThread(() -> {
                    try {
                        startActivityForResult(intent, EXPORT_REQUEST);
                    } catch (Exception e) {
                        notifyExport(false);
                    }
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 导入恢复：用系统文件选择（SAF）选备份文件，读出后回调 JS 确认覆盖。 */
        @JavascriptInterface
        public boolean importBackup() {
            try {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES,
                        new String[]{"application/json", "text/plain", "*/*"});
                runOnUiThread(() -> {
                    try {
                        startActivityForResult(intent, IMPORT_REQUEST);
                    } catch (Exception e) {
                        notifyImport(null);
                    }
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 把常用/收藏短语同步给桌面小部件（SharedPreferences），并刷新小部件。 */
        @JavascriptInterface
        public void syncWidget(String json) {
            try {
                SharedPreferences sp = getSharedPreferences(
                        QuickCopyWidgetProvider.PREFS, Context.MODE_PRIVATE);
                sp.edit().putString(QuickCopyWidgetProvider.KEY_ITEMS,
                        json == null ? "[]" : json).apply();
                AppWidgetManager mgr = AppWidgetManager.getInstance(MainActivity.this);
                int[] ids = mgr.getAppWidgetIds(new ComponentName(
                        MainActivity.this, QuickCopyWidgetProvider.class));
                if (ids.length > 0) {
                    Intent update = new Intent(MainActivity.this, QuickCopyWidgetProvider.class);
                    update.setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE);
                    update.putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids);
                    sendBroadcast(update);
                }
            } catch (Exception ignored) {}
        }
    }

    private void notifyExport(boolean ok) {
        if (web != null) {
            web.evaluateJavascript(
                    "window.__onExportDone && window.__onExportDone(" + ok + ")", null);
        }
    }

    private void notifyImport(String json) {
        if (web != null) {
            String arg = json == null ? "null" : JSONObject.quote(json);
            web.evaluateJavascript(
                    "window.__onImportBackup && window.__onImportBackup(" + arg + ")", null);
        }
    }

    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (text == null) {
                CharSequence cs = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                text = cs == null ? null : cs.toString();
            }
            if (text != null && !text.trim().isEmpty()) {
                pendingSharedText = text;
                deliverSharedText();
            }
        }
    }

    private void deliverSharedText() {
        if (!pageLoaded || pendingSharedText == null || web == null) return;
        String text = pendingSharedText;
        pendingSharedText = null;
        web.evaluateJavascript(
                "window.__onSharedText && window.__onSharedText(" + JSONObject.quote(text) + ")",
                null);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageLoaded = true;
                deliverSharedText();
            }
        });
        // Let <input type="file" accept="image/*"> open the system photo picker.
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent;
                try {
                    intent = params.createIntent();
                } catch (Exception e) {
                    intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("image/*");
                }
                // <input multiple> -> allow picking several photos at once.
                if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                try {
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                } catch (Exception e) {
                    filePathCallback = null;
                    callback.onReceiveValue(null);
                    return false;
                }
                return true;
            }
        });
        // Consume native long-press so text selection / context menu does not
        // steal the in-page long-press drag gesture.
        web.setOnLongClickListener(v -> true);
        web.setLongClickable(false);
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        handleShareIntent(getIntent());
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == EXPORT_REQUEST) {
            boolean ok = false;
            if (resultCode == RESULT_OK && data != null && data.getData() != null
                    && pendingExport != null) {
                try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                    if (out != null) {
                        out.write(pendingExport.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        ok = true;
                    }
                } catch (Exception ignored) {}
            }
            pendingExport = null;
            notifyExport(ok);
            return;
        }
        if (requestCode == IMPORT_REQUEST) {
            String content = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try (InputStream in = getContentResolver().openInputStream(data.getData());
                     BufferedReader reader = new BufferedReader(
                             new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    char[] buf = new char[8192];
                    int n;
                    while ((n = reader.read(buf)) > 0) sb.append(buf, 0, n);
                    content = sb.toString();
                } catch (Exception ignored) {}
            }
            notifyImport(content);
            return;
        }
        if (requestCode != FILE_CHOOSER_REQUEST || filePathCallback == null) return;
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int count = data.getClipData().getItemCount();
                results = new Uri[count];
                for (int i = 0; i < count; i++) {
                    results[i] = data.getClipData().getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        filePathCallback.onReceiveValue(results);
        filePathCallback = null;
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript(
            "(window.__onBack && window.__onBack()) ? 'handled' : 'exit'",
            value -> {
                if (value == null || !value.contains("handled")) {
                    finish();
                }
            });
    }
}
