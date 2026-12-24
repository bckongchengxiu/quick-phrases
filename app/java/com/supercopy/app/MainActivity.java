package com.supercopy.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.content.Context;
import android.content.Intent;
import android.content.ClipboardManager;
import android.net.Uri;
import android.os.Bundle;
import android.content.res.Configuration;
import android.graphics.Color;
import android.view.View;
import android.view.Window;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int EXPORT_REQUEST = 1002;
    private static final int IMPORT_REQUEST = 1003;
    private static final int SAVE_IMAGE_PERMISSION_REQUEST = 1004;
    private String pendingSaveDataUrl;
    private String pendingSaveFilename;
    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private String pendingExport;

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

        /** 企业查询：用系统浏览器打开平台网页。 */
        @JavascriptInterface
        public boolean openUrl(String url) {
            try {
                if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return false;
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                runOnUiThread(() -> {
                    try { startActivity(intent); } catch (Exception ignored) {}
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /**
         * 保存图片到相册：dataUrl 为 base64 图片（JPEG）。
         * Android 10+ 写 MediaStore（Pictures/快捷短语），无需权限；
         * Android 9 及以下需 WRITE_EXTERNAL_STORAGE 运行时权限，授权后重试。
         * 结果经 window.__onSaveImage(ok) 回调 JS 提示。
         */
        @JavascriptInterface
        public boolean saveImage(String dataUrl, String filename) {
            try {
                if (dataUrl == null || dataUrl.isEmpty()) return false;
                String name = (filename == null || filename.isEmpty())
                        ? "快捷短语.jpg" : filename;
                if (Build.VERSION.SDK_INT < 29
                        && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                != PackageManager.PERMISSION_GRANTED) {
                    pendingSaveDataUrl = dataUrl;
                    pendingSaveFilename = name;
                    runOnUiThread(() -> requestPermissions(
                            new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                            SAVE_IMAGE_PERMISSION_REQUEST));
                    return true;
                }
                new Thread(() -> notifySaveImage(writeImageToGallery(dataUrl, name))).start();
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /**
         * 编辑状态切换：JS 在触摸落到 input/textarea 时传 true，原生放行
         * 长按，系统弹出全选/复制/粘贴/剪切菜单；非编辑区传 false，
         * 恢复拦截长按，避免系统选择菜单抢走列表长按拖动/分区长按。
         */
        @JavascriptInterface
        public void setEditing(boolean editing) {
            runOnUiThread(() -> {
                if (web == null) return;
                if (editing) {
                    web.setOnLongClickListener(null);
                    web.setLongClickable(true);
                } else {
                    web.setOnLongClickListener(v -> true);
                    web.setLongClickable(false);
                }
            });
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

    }

    private void notifySaveImage(boolean ok) {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(
                        "window.__onSaveImage && window.__onSaveImage(" + ok + ")", null);
            }
        });
    }

    /** 把 base64 图片写入相册，成功返回 true。 */
    private boolean writeImageToGallery(String dataUrl, String filename) {
        try {
            String b64 = dataUrl;
            int comma = b64.indexOf(',');
            if (b64.startsWith("data:") && comma >= 0) b64 = b64.substring(comma + 1);
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
            if (bytes.length == 0) return false;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, filename);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/快捷短语");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return false;
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) return false;
                    out.write(bytes);
                    out.flush();
                }
                values.clear();
                values.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(uri, values, null, null);
                return true;
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES), "快捷短语");
                if (!dir.exists() && !dir.mkdirs()) return false;
                File file = new File(dir, filename);
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(bytes);
                    out.flush();
                }
                MediaScannerConnection.scanFile(this,
                        new String[]{file.getAbsolutePath()},
                        new String[]{"image/jpeg"}, null);
                return true;
            }
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != SAVE_IMAGE_PERMISSION_REQUEST) return;
        boolean granted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        String dataUrl = pendingSaveDataUrl;
        String filename = pendingSaveFilename;
        pendingSaveDataUrl = null;
        pendingSaveFilename = null;
        if (granted && dataUrl != null) {
            new Thread(() -> notifySaveImage(writeImageToGallery(dataUrl, filename))).start();
        } else {
            notifySaveImage(false);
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 状态栏/导航栏与顶栏渐变衔接：浅色顶栏渐变起点，深色同步深色渐变起点，白色图标
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        Window win = getWindow();
        win.setStatusBarColor(Color.parseColor(night ? "#0D5A68" : "#0A6B7C"));
        win.setNavigationBarColor(Color.parseColor(night ? "#0D181B" : "#EDF4F4"));
        win.getDecorView().setSystemUiVisibility(0);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);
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
        // 默认拦截原生长按，避免系统选择菜单抢走页面内长按拖动；
        // 编辑输入框时 JS 经 Bridge.setEditing(true) 临时放行系统文本菜单。
        web.setOnLongClickListener(v -> true);
        web.setLongClickable(false);
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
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
