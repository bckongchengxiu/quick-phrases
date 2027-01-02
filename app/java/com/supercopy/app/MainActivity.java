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
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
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
import android.webkit.WebViewClient;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int EXPORT_REQUEST = 1002;
    private static final int IMPORT_REQUEST = 1003;
    private static final int SAVE_IMAGE_PERMISSION_REQUEST = 1004;
    private static final int INSTALL_PERMISSION_REQUEST = 1005;
    private static final int LOCATION_PERMISSION_REQUEST = 1006;
    private static final int ROUTE_PERMISSION_REQUEST = 1007;
    private static final int MAP_PICK_REQUEST = 1008;
    private final java.util.List<String> pendingLocationTokens = new java.util.ArrayList<>();
    private String pendingSaveDataUrl;
    private String pendingSaveFilename;
    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private String pendingExport;
    /** 选文件期间进程被杀时页面还没加载完，先存回调结果，onPageFinished 后补发给 JS。 */
    private Boolean pendingExportResult;
    private String pendingExportCode;
    private String pendingImportContent;
    private boolean hasPendingImport;
    private String pendingImportError;
    /** 文件选择/导出导入/权限弹窗/指纹弹窗期间为 true，切后台不触发重新锁定。 */
    private boolean suppressRelock;
    /** 悬浮窗点「+」打开主程序：页面加载好后通知 JS 进入再选一条加入悬浮窗的点选模式。 */
    private boolean pendingFloatingAddPick;
    private String pendingOpenTab;
    private boolean pageLoaded;
    private boolean biometricShowing;
    private boolean exiting;
    private android.os.CancellationSignal biometricCancel;
    /** 最近外部复制队列监听（0.0.85）：系统允许时收集连续复制，历史页多点依次保存。 */
    private ClipboardManager clipboardManager;
    private ClipboardManager.OnPrimaryClipChangedListener clipboardListener;

    private static final java.util.concurrent.atomic.AtomicLong floatingPayloadSeq =
            new java.util.concurrent.atomic.AtomicLong(0);

    /** 悬浮快照写内部文件传路径，带照片时不超 Intent 大小限制。
     *  每次写独立文件名：并发的打开/同步/加入各读各的文件，不共用一个文件互相覆盖；
     *  服务读入后清旧文件，关闭时全清。 */
    private String writeFloatingPayloadFile(String json) {
        try {
            String name = "floating_payload_" + System.currentTimeMillis()
                    + "_" + floatingPayloadSeq.incrementAndGet() + ".json";
            File f = new File(getFilesDir(), name);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            return f.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 待导出内容先落内部文件：选保存位置期间进程被杀，重启后 onActivityResult 还能读回来写入。
     * 落盘的是 KeyStore 密钥 AES-GCM 加密后的密文（IV 前置），不在内部存储留明文备份残留；
     * 密钥只在 Android KeyStore 里，文件被拷走也解不开。导出结束/取消即删文件。
     */
    private File pendingExportFile() {
        return new File(getFilesDir(), "pending_export.json");
    }

    private File pendingImportMarker() {
        return new File(getFilesDir(), "pending_import.marker");
    }

    private javax.crypto.SecretKey pendingExportKey() throws Exception {
        java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        String alias = "quick_phrases_pending_export";
        if (ks.containsAlias(alias)) {
            return ((java.security.KeyStore.SecretKeyEntry) ks.getEntry(alias, null)).getSecretKey();
        }
        javax.crypto.KeyGenerator gen = javax.crypto.KeyGenerator.getInstance(
                android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new android.security.keystore.KeyGenParameterSpec.Builder(alias,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                        | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    private boolean writePendingExportFile(String json) {
        try {
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, pendingExportKey());
            byte[] iv = cipher.getIV();
            byte[] cipherBytes = cipher.doFinal(
                    (json == null ? "" : json).getBytes(StandardCharsets.UTF_8));
            try (FileOutputStream out = new FileOutputStream(pendingExportFile())) {
                out.write(iv.length);
                out.write(iv);
                out.write(cipherBytes);
            }
            return true;
        } catch (Exception e) {
            try { pendingExportFile().delete(); } catch (Exception ignored) {}
            return false;
        }
    }

    private String readPendingExportFile() {
        try {
            byte[] all;
            try (InputStream in = new java.io.FileInputStream(pendingExportFile());
                 java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                all = bos.toByteArray();
            }
            if (all.length < 2) return null;
            int ivLen = all[0] & 0xFF;
            if (ivLen <= 0 || all.length <= 1 + ivLen) return null;
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, pendingExportKey(),
                    new javax.crypto.spec.GCMParameterSpec(128, all, 1, ivLen));
            return new String(cipher.doFinal(all, 1 + ivLen, all.length - 1 - ivLen),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null; // 旧版明文残留/密文损坏一律不读，导出按失败提示重试
        }
    }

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

        /** 最近外部复制队列（最新在前、已去重）的 JSON 数组；点一次保存一条。 */
        @JavascriptInterface
        public String pasteQueue() {
            try {
                return ClipboardRecent.queueJson(MainActivity.this);
            } catch (Exception e) {
                return "[]";
            }
        }

        /** 连续复制收集无障碍服务是否已打开。 */
        @JavascriptInterface
        public boolean clipboardAccessibilityEnabled() {
            try {
                String enabled = android.provider.Settings.Secure.getString(
                        getContentResolver(),
                        android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                if (enabled == null) return false;
                String me = getPackageName() + "/"
                        + ClipboardAccessibilityService.class.getName();
                String meShort = getPackageName() + "/.ClipboardAccessibilityService";
                for (String part : enabled.split(":")) {
                    if (part.equalsIgnoreCase(me) || part.equalsIgnoreCase(meShort)) return true;
                }
            } catch (Exception ignored) {}
            return false;
        }

        /** 打开系统无障碍设置，去开启连续复制收集。 */
        @JavascriptInterface
        public boolean openAccessibilitySettings() {
            try {
                Intent intent = new Intent(
                        android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 清空最近外部复制队列（清空历史时调用，避免旧复制又被点回来）。 */
        @JavascriptInterface
        public void clearClipboardQueue() {
            ClipboardRecent.clear(MainActivity.this);
        }

        /** 删除历史时同步移除剪贴板队列对应文字，粘贴保存不复活。 */
        @JavascriptInterface
        public void removeClipboardTexts(String json) {
            ClipboardRecent.removeTextsJson(MainActivity.this, json);
        }

        /** 暂停记录历史时队列停止收集。 */
        @JavascriptInterface
        public void setClipboardQueuePaused(boolean paused) {
            ClipboardRecent.setPaused(MainActivity.this, paused);
        }

        /** 最近复制队列开关（默认关）：关时清空队列，不收集外部复制。 */
        @JavascriptInterface
        public void setClipboardQueueEnabled(boolean enabled) {
            ClipboardRecent.setEnabled(MainActivity.this, enabled);
        }

        /** 高德/百度地图选点独立页（无桥隔离），结果经 __onMapPickerResult 回调。 */
        @JavascriptInterface
        public boolean openMapPicker(String kind, String key, String sec, double lat, double lng,
                                     int hasCenter, String kw) {
            try {
                if (!"amap".equals(kind) && !"baidu".equals(kind)) return false;
                if (key == null || key.isEmpty()) return false;
                Intent intent = new Intent(MainActivity.this, MapPickerActivity.class);
                intent.putExtra(MapPickerActivity.EXTRA_KIND, kind);
                intent.putExtra(MapPickerActivity.EXTRA_KEY, key);
                intent.putExtra(MapPickerActivity.EXTRA_SEC, sec == null ? "" : sec);
                intent.putExtra(MapPickerActivity.EXTRA_LAT, lat);
                intent.putExtra(MapPickerActivity.EXTRA_LNG, lng);
                intent.putExtra(MapPickerActivity.EXTRA_HAS_CENTER, hasCenter != 0);
                intent.putExtra(MapPickerActivity.EXTRA_KW, kw == null ? "" : kw);
                suppressRelock = true;
                runOnUiThread(() -> {
                    try {
                        startActivityForResult(intent, MAP_PICK_REQUEST);
                    } catch (Exception e) {
                        notifyMapPickerResult(null);
                    }
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 手动粘贴保存读队列（暂停时也读当前剪贴板，已删不复活）。 */
        @JavascriptInterface
        public String pasteQueueManual() {
            try {
                return ClipboardRecent.queueJsonManual(MainActivity.this);
            } catch (Exception e) {
                return "[]";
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

        /** 导航（0.1.12）：检测已装地图 App，返回 JSON 数组字符串，如 ["tencent","amap"]。
         *  通用 geo: 链接只有公司名没坐标时腾讯地图打不开、会退回本 App，
         *  所以改用各地图自己的 scheme 唤起搜索，目的地为主标题全文。 */
        @JavascriptInterface
        public String getNavigationApps() {
            JSONArray arr = new JSONArray();
            String[][] known = {
                {"tencent", "com.tencent.map"},
                {"amap", "com.autonavi.minimap"},
                {"baidu", "com.baidu.BaiduMap"}
            };
            for (String[] k : known) {
                try {
                    getPackageManager().getPackageInfo(k[1], 0);
                    arr.put(k[0]);
                } catch (Exception ignored) {}
            }
            return arr.toString();
        }

        /** 按指定地图 App 唤起搜索/导航；appKey 为 tencent/amap/baidu，
         *  空或 geo 走通用 geo: 链接。唤起失败返回 false，由页面提示，不静默退回。 */
        @JavascriptInterface
        public boolean openNavigationApp(String destination, String appKey) {
            try {
                if (destination == null || destination.trim().isEmpty()) return false;
                String dest = destination.trim();
                String enc = Uri.encode(dest);
                String url;
                String pkg = null;
                if ("tencent".equals(appKey)) {
                    url = "qqmap://map/search?keyword=" + enc;
                    pkg = "com.tencent.map";
                } else if ("amap".equals(appKey)) {
                    url = "androidamap://poi?sourceApplication=" + Uri.encode("快捷短语")
                        + "&keywords=" + enc + "&dev=0";
                    pkg = "com.autonavi.minimap";
                } else if ("baidu".equals(appKey)) {
                    url = "baidumap://map/place/search?query=" + enc + "&src=" + Uri.encode("快捷短语");
                    pkg = "com.baidu.BaiduMap";
                } else {
                    url = "geo:0,0?q=" + enc;
                }
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                if (pkg != null) intent.setPackage(pkg);
                if (intent.resolveActivity(getPackageManager()) == null) return false;
                // 腾讯地图冷启动会吞掉单独的 qqmap 搜索 Intent（提前打开过才跳）。
                // 官方 URI 要求 referer 为开发者 Key，不能借用示例 Key；改用任务栈：
                // 先拉起腾讯主界面，紧接着把搜索页压到同一任务栈，冷启动也能进搜索。
                Intent[] stack = new Intent[1];
                stack[0] = intent;
                if ("tencent".equals(appKey)) {
                    Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        stack = new Intent[]{launch, intent};
                    }
                }
                final Intent[] toStart = stack;
                final boolean[] started = {false};
                // 在 UI 线程同步启动，失败要能报回页面提示，不能异步吞掉
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    startActivities(toStart);
                    return true;
                }
                runOnUiThread(() -> {
                    try { startActivities(toStart); started[0] = true; }
                    catch (Exception ignored) {}
                    synchronized (started) { started.notifyAll(); }
                });
                synchronized (started) { started.wait(1500); }
                return started[0];
            } catch (Exception e) {
                return false;
            }
        }

        /** 兼容旧调用：通用 geo: 唤起。 */
        @JavascriptInterface
        public boolean openNavigation(String destination) {
            return openNavigationApp(destination, "geo");
        }

        /** 按记录坐标导航（0.1.44）：坐标已由页面按目标地图转换
         *  （腾讯/高德 GCJ-02，百度 BD-09）。 */
        @JavascriptInterface
        public boolean openNavigationCoord(double lat, double lng, String name, String appKey) {
            try {
                String encName = Uri.encode(name == null ? "" : name.trim());
                String url;
                String pkg = null;
                if ("tencentMarker".equals(appKey)) {
                    // 0.1.65 打开腾讯地图看这个坐标点（标记），不是路线规划
                    url = "qqmap://map/marker?marker=coord:" + lat + "," + lng
                        + ";title:" + encName + ";addr:" + encName
                        + "&referer=" + Uri.encode("快捷短语");
                    pkg = "com.tencent.map";
                } else if ("tencent".equals(appKey)) {
                    url = "qqmap://map/routeplan?type=drive&to=" + encName
                        + "&tocoord=" + lat + "," + lng
                        + "&referer=" + Uri.encode("快捷短语");
                    pkg = "com.tencent.map";
                } else if ("amap".equals(appKey)) {
                    url = "androidamap://route/plan/?sourceApplication=" + Uri.encode("快捷短语")
                        + "&dlat=" + lat + "&dlon=" + lng + "&dname=" + encName + "&dev=0&t=0";
                    pkg = "com.autonavi.minimap";
                } else if ("baidu".equals(appKey)) {
                    url = "baidumap://map/direction?destination=name:" + encName
                        + "|latlng:" + lat + "," + lng
                        + "&coord_type=bd09ll&mode=driving&src=" + Uri.encode("快捷短语");
                    pkg = "com.baidu.BaiduMap";
                } else {
                    url = "geo:" + lat + "," + lng + "?q=" + lat + "," + lng + "(" + encName + ")";
                }
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                if (pkg != null) intent.setPackage(pkg);
                if (intent.resolveActivity(getPackageManager()) == null) return false;
                Intent[] stack = new Intent[]{intent};
                if ("tencent".equals(appKey) || "tencentMarker".equals(appKey)) {
                    Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        stack = new Intent[]{launch, intent};
                    }
                }
                final Intent[] toStart = stack;
                final boolean[] started = {false};
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    startActivities(toStart);
                    return true;
                }
                runOnUiThread(() -> {
                    try { startActivities(toStart); started[0] = true; }
                    catch (Exception ignored) {}
                    synchronized (started) { started.notifyAll(); }
                });
                synchronized (started) { started.wait(1500); }
                return started[0];
            } catch (Exception e) {
                return false;
            }
        }

        /** 记录当前位置（0.1.44）：原生 GPS/网络定位，结果经
         *  window.__onCurrentLocation(lat,lng,acc,token) 回调，token 原样带回，
         *  多个定位请求同时等时页面按 token 分发、不串。坐标 WGS-84，页面转 GCJ-02。 */
        @JavascriptInterface
        public void requestCurrentLocation(String token) {
            final String tk = token == null ? "" : token;
            runOnUiThread(() -> {
                try {
                    if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                                != PackageManager.PERMISSION_GRANTED
                            && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                                != PackageManager.PERMISSION_GRANTED) {
                        suppressRelock = true;
                        synchronized (pendingLocationTokens) {
                            if (!pendingLocationTokens.contains(tk)) pendingLocationTokens.add(tk);
                        }
                        requestPermissions(new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION},
                                LOCATION_PERMISSION_REQUEST);
                        return;
                    }
                    fetchCurrentLocation(tk);
                } catch (Exception e) {
                    notifyCurrentLocation(null, null, null, tk);
                }
            });
        }

        /**
         * 自动定位反查路名（0.1.95）：坐标 WGS-84，结果经
         * window.__onRoadName(token, road, address) 回调；查不到 road 为空串。
         * 页面用路名给自动获取的定位命名。
         */
        @JavascriptInterface
        public void reverseRoadName(double lat, double lng, String token) {
            reverseRoadNameAsync(lat, lng, token == null ? "" : token);
        }

        /** 企业查询：用系统浏览器打开平台网页。 */
        @JavascriptInterface
        public boolean openUrl(String url) {
            try {
                if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return false;
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                if (intent.resolveActivity(getPackageManager()) == null) return false;
                // 等真正拉起的结果再返回：打开失败不报成功（手动更新据此提示群号）
                final boolean[] launched = {false};
                final java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                Runnable task = () -> {
                    try {
                        startActivity(intent);
                        launched[0] = true;
                    } catch (Exception ignored) {
                        launched[0] = false;
                    }
                    latch.countDown();
                };
                if (Looper.myLooper() == Looper.getMainLooper()) task.run();
                else {
                    runOnUiThread(task);
                    if (!latch.await(3, java.util.concurrent.TimeUnit.SECONDS)) return false;
                }
                return launched[0];
            } catch (Exception e) {
                return false;
            }
        }

        /** 锁屏盖住时防截图/最近任务预览；解锁后恢复（平时不挡用户截图反馈）。 */
        @JavascriptInterface
        public void setSecureScreen(boolean on) {
            runOnUiThread(() -> {
                try {
                    if (on) getWindow().addFlags(
                            android.view.WindowManager.LayoutParams.FLAG_SECURE);
                    else getWindow().clearFlags(
                            android.view.WindowManager.LayoutParams.FLAG_SECURE);
                } catch (Exception ignored) {}
            });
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
                    suppressRelock = true;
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

        /** 悬浮窗权限：是否已允许「显示在其他应用上层」。 */
        @JavascriptInterface
        public boolean floatingPermission() {
            try {
                return Build.VERSION.SDK_INT < 23
                        || android.provider.Settings.canDrawOverlays(MainActivity.this);
            } catch (Exception e) {
                return false;
            }
        }

        /** 去系统设置开启悬浮窗权限；返回时 onResume 回调 JS 复查并自动打开。 */
        @JavascriptInterface
        public boolean openFloatingPermission() {
            try {
                suppressRelock = true;
                runOnUiThread(() -> {
                    try {
                        Intent intent = new Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(intent);
                    } catch (Exception e) {
                        notifyFloatingPermissionResume();
                    }
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /**
         * 把单条/多条标题展开订到桌面（悬浮窗）。json 为标题快照。
         * 返回 ok / need_permission（还没开上层显示权限）/ fail。
         */
        @JavascriptInterface
        public String showFloating(String json) {
            try {
                if (json == null || json.isEmpty()) return "fail";
                if (!floatingPermission()) return "need_permission";
                Intent intent = new Intent(MainActivity.this, FloatingService.class);
                intent.setAction(FloatingService.ACTION_SHOW);
                String payloadFile = writeFloatingPayloadFile(json);
                if (payloadFile != null) intent.putExtra(FloatingService.EXTRA_JSON_FILE, payloadFile);
                else intent.putExtra(FloatingService.EXTRA_JSON, json);
                // 同步启动，启动抛错就返回 fail，不异步吞异常假报 ok
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
                else startService(intent);
                return "ok";
            } catch (Exception e) {
                return "fail";
            }
        }

        @JavascriptInterface
        public boolean stopFloating() {
            try {
                runOnUiThread(() -> {
                    try { stopService(new Intent(MainActivity.this, FloatingService.class)); }
                    catch (Exception ignored) {}
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean floatingRunning() {
            return FloatingService.isRunning();
        }

        /** 当前悬浮窗里的标题 id 数组（App 重启后同步编辑/删除/闭眼用）。 */
        @JavascriptInterface
        public String floatingTitleIds() {
            try {
                if (!FloatingService.isRunning()) return "[]";
                android.content.SharedPreferences prefs =
                        getSharedPreferences("floating_window", MODE_PRIVATE);
                String current = "";
                String payloadFile = prefs.getString("payload_file", "");
                if (payloadFile != null && !payloadFile.isEmpty()) {
                    try {
                        current = new String(java.nio.file.Files.readAllBytes(
                                new File(payloadFile).toPath()), StandardCharsets.UTF_8);
                    } catch (Exception ignored) { current = ""; }
                }
                if (current == null || current.isEmpty()) {
                    current = prefs.getString("payload", "");
                }
                JSONArray titles = new JSONObject(current == null ? "" : current)
                        .optJSONArray("titles");
                JSONArray ids = new JSONArray();
                if (titles != null) {
                    for (int i = 0; i < titles.length(); i++) {
                        JSONObject t = titles.optJSONObject(i);
                        if (t != null && !t.optString("id", "").isEmpty()) {
                            ids.put(t.optString("id", ""));
                        }
                    }
                }
                return ids.toString();
            } catch (Exception e) {
                return "[]";
            }
        }

        /** 同步悬浮快照（编辑/删除/闭眼后）：内容为空时服务清快照并关闭。 */
        @JavascriptInterface
        public boolean updateFloating(String json) {
            try {
                if (json == null || json.isEmpty()) return false;
                if (!FloatingService.isRunning()) return false;
                Intent intent = new Intent(MainActivity.this, FloatingService.class);
                intent.setAction(FloatingService.ACTION_UPDATE);
                String payloadFile = writeFloatingPayloadFile(json);
                if (payloadFile != null) intent.putExtra(FloatingService.EXTRA_JSON_FILE, payloadFile);
                else intent.putExtra(FloatingService.EXTRA_JSON, json);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
                else startService(intent);
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 路线导航权限状态：定位、上层显示（后台自动切地图）、通知。 */
        @JavascriptInterface
        public String routeNavPermissionState() {
            try {
                JSONObject o = new JSONObject();
                o.put("location",
                        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                                == PackageManager.PERMISSION_GRANTED
                        || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                                == PackageManager.PERMISSION_GRANTED);
                o.put("overlay", floatingPermission());
                o.put("notification", Build.VERSION.SDK_INT < 33
                        || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                                == PackageManager.PERMISSION_GRANTED);
                return o.toString();
            } catch (Exception e) {
                return "{\"location\":false,\"overlay\":false,\"notification\":false}";
            }
        }

        /** 请求路线导航需要的定位和通知权限；结果经 __onRoutePermission 回调。 */
        @JavascriptInterface
        public void requestRoutePermissions() {
            runOnUiThread(() -> {
                try {
                    java.util.List<String> perms = new java.util.ArrayList<>();
                    if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                            != PackageManager.PERMISSION_GRANTED) {
                        perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
                        perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
                    }
                    if (Build.VERSION.SDK_INT >= 33
                            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                                    != PackageManager.PERMISSION_GRANTED) {
                        perms.add(Manifest.permission.POST_NOTIFICATIONS);
                    }
                    if (perms.isEmpty()) {
                        notifyRoutePermission(true);
                        return;
                    }
                    suppressRelock = true;
                    requestPermissions(perms.toArray(new String[0]),
                            ROUTE_PERMISSION_REQUEST);
                } catch (Exception e) {
                    notifyRoutePermission(false);
                }
            });
        }

        /**
         * 开始路线打包导航。返回 ok / need_location / need_overlay / fail。
         * 上层显示权限是后台自动打开下一站地图的关键，缺了不假装能全程自动切换。
         */
        @JavascriptInterface
        public String startRouteNav(String json) {
            try {
                if (json == null || json.isEmpty()) return "fail";
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                                != PackageManager.PERMISSION_GRANTED
                        && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                                != PackageManager.PERMISSION_GRANTED) {
                    return "need_location";
                }
                if (!floatingPermission()) return "need_overlay";
                Intent intent = new Intent(MainActivity.this, RouteNavService.class);
                intent.setAction(RouteNavService.ACTION_START);
                intent.putExtra(RouteNavService.EXTRA_JSON, json);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
                else startService(intent);
                return "ok";
            } catch (Exception e) {
                return "fail";
            }
        }

        @JavascriptInterface
        public boolean stopRouteNav() {
            try {
                Intent intent = new Intent(MainActivity.this, RouteNavService.class);
                intent.setAction(RouteNavService.ACTION_STOP);
                runOnUiThread(() -> {
                    try { startService(intent); } catch (Exception ignored) {}
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean skipRouteNav() {
            try {
                Intent intent = new Intent(MainActivity.this, RouteNavService.class);
                intent.setAction(RouteNavService.ACTION_SKIP);
                runOnUiThread(() -> {
                    try { startService(intent); } catch (Exception ignored) {}
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String routeNavStatus() {
            return RouteNavService.statusJson(MainActivity.this);
        }

        /**
         * 再选一条标题加入正在运行的悬浮窗：把这一条的快照追加到现有悬浮内容后面，
         * 已在悬浮窗里的刷新快照。返回 ok:总数 / updated:总数 / not_running /
         * need_permission / fail。
         */
        @JavascriptInterface
        public String addFloating(String json) {
            try {
                if (json == null || json.isEmpty()) return "fail";
                if (!floatingPermission()) return "need_permission";
                if (!FloatingService.isRunning()) return "not_running";
                JSONObject incoming = new JSONObject(json);
                JSONArray add = incoming.optJSONArray("titles");
                if (add == null || add.length() == 0) return "fail";
                JSONObject one = add.optJSONObject(0);
                if (one == null) return "fail";
                android.content.SharedPreferences prefs =
                        getSharedPreferences("floating_window", MODE_PRIVATE);
                // 当前悬浮内容可能在 payload 文件里（showFloating 写文件并清 payload），
                // 只读 payload 会丢掉原有标题，必须先读文件再读 payload
                String current = "";
                String payloadFile = prefs.getString("payload_file", "");
                if (payloadFile != null && !payloadFile.isEmpty()) {
                    try {
                        current = new String(java.nio.file.Files.readAllBytes(
                                new File(payloadFile).toPath()), StandardCharsets.UTF_8);
                    } catch (Exception ignored) { current = ""; }
                }
                if (current == null || current.isEmpty()) {
                    current = prefs.getString("payload", "");
                }
                JSONArray titles = new JSONArray();
                try {
                    JSONArray old = new JSONObject(current == null ? "" : current)
                            .optJSONArray("titles");
                    if (old != null) titles = old;
                } catch (Exception ignored) {}
                if (titles.length() == 0) return "fail"; // 读不到原内容就不覆盖，避免丢原标题
                String oneId = one.optString("id", "");
                boolean updated = false;
                for (int i = 0; i < titles.length(); i++) {
                    JSONObject t = titles.optJSONObject(i);
                    if (t == null) continue;
                    boolean same = !oneId.isEmpty()
                            ? oneId.equals(t.optString("id", ""))
                            : (t.optString("name", "").equals(one.optString("name", ""))
                                && String.valueOf(t.optJSONArray("phrases"))
                                        .equals(String.valueOf(one.optJSONArray("phrases"))));
                    if (same) {
                        titles.put(i, one); // 同标题再选刷新快照，不留旧内容
                        updated = true;
                        break;
                    }
                }
                if (!updated) titles.put(one);
                JSONObject payload = new JSONObject();
                payload.put("titles", titles);
                payload.put("remark1Color", incoming.optString("remark1Color", ""));
                payload.put("remark2Color", incoming.optString("remark2Color", ""));
                payload.put("shuomingColor", incoming.optString("shuomingColor", ""));
                String merged = payload.toString();
                Intent intent = new Intent(MainActivity.this, FloatingService.class);
                intent.setAction(FloatingService.ACTION_SHOW);
                intent.putExtra(FloatingService.EXTRA_PRESERVE_STATE, true); // 加入一条保留已有收起状态
                String mergedFile = writeFloatingPayloadFile(merged);
                if (mergedFile != null) intent.putExtra(FloatingService.EXTRA_JSON_FILE, mergedFile);
                else intent.putExtra(FloatingService.EXTRA_JSON, merged);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
                else startService(intent);
                return (updated ? "updated:" : "ok:") + titles.length();
            } catch (Exception e) {
                return "fail";
            }
        }

        /**
         * 确认退出后关闭后台：停掉悬浮窗前台服务、把任务从最近任务里移除，
         * 稍等数据落盘后结束进程，避免只 finish 后还留在后台/最近任务。
         */
        @JavascriptInterface
        public void exitApp() {
            closeAppAndBackground();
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
                if (!writePendingExportFile(pendingExport)) {
                    pendingExport = null;
                    return false;
                }
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                intent.putExtra(Intent.EXTRA_TITLE,
                        filename == null || filename.isEmpty() ? "快捷短语备份.json" : filename);
                suppressRelock = true;
                runOnUiThread(() -> {
                    try {
                        startActivityForResult(intent, EXPORT_REQUEST);
                    } catch (Exception e) {
                        pendingExport = null;
                        try { pendingExportFile().delete(); } catch (Exception ignored) {}
                        notifyExport(false, "error");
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
                try (FileOutputStream marker = new FileOutputStream(pendingImportMarker())) {
                    marker.write(1);
                } catch (Exception ignored) {}
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES,
                        new String[]{"application/json", "text/plain", "*/*"});
                suppressRelock = true;
                runOnUiThread(() -> {
                    try {
                        startActivityForResult(intent, IMPORT_REQUEST);
                    } catch (Exception e) {
                        try { pendingImportMarker().delete(); } catch (Exception ignored) {}
                        notifyImportError("没能打开文件选择，导入没有完成，原数据没有改动。请重试。");
                    }
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }


        /**
         * 安全锁屏指纹状态：ok=可用，not_enrolled=未录入指纹/人脸，
         * no_hardware=无生物识别硬件，unavailable=暂时不可用，
         * unsupported=系统版本太低（需 Android 9+）。
         */
        @JavascriptInterface
        public String biometricStatus() {
            try {
                if (Build.VERSION.SDK_INT < 28) return "unsupported";
                if (Build.VERSION.SDK_INT >= 29) {
                    android.hardware.biometrics.BiometricManager bm =
                            (android.hardware.biometrics.BiometricManager)
                                    getSystemService(Context.BIOMETRIC_SERVICE);
                    if (bm == null) return "no_hardware";
                    int r = bm.canAuthenticate();
                    if (r == android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS)
                        return "ok";
                    if (r == android.hardware.biometrics.BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED)
                        return "not_enrolled";
                    if (r == android.hardware.biometrics.BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE)
                        return "no_hardware";
                    return "unavailable";
                }
                // Android 9：无 BiometricManager，按硬件特性判断，未录入时弹窗会报错回退数字密码
                return getPackageManager().hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)
                        ? "ok" : "no_hardware";
            } catch (Exception e) {
                return "unavailable";
            }
        }

        /**
         * 安全锁屏指纹解锁：系统 BiometricPrompt 弹窗（指纹/人脸），
         * 成功/失败经 window.__onBiometric(ok, code, msg) 回调 JS，
         * 单次不匹配经 window.__onBiometricFailed() 回调（弹窗不关，可重试）。
         * 点「使用数字密码」或取消也会回调，JS 切回数字键盘。
         */
        @JavascriptInterface
        public boolean authenticateBiometric() {
            if (Build.VERSION.SDK_INT < 28) return false;
            runOnUiThread(() -> {
                try {
                    if (biometricShowing) return;
                    biometricShowing = true;
                    suppressRelock = true; // 系统弹窗期间不触发切后台重新锁定
                    android.hardware.biometrics.BiometricPrompt prompt =
                            new android.hardware.biometrics.BiometricPrompt.Builder(MainActivity.this)
                                    .setTitle("快捷短语已锁定")
                                    .setSubtitle("用指纹解锁，或点下方使用数字密码")
                                    .setNegativeButton("使用数字密码", getMainExecutor(),
                                            (dialog, which) -> notifyBiometric(false, 13, "negative"))
                                    .build();
                    biometricCancel = new android.os.CancellationSignal();
                    prompt.authenticate(biometricCancel, getMainExecutor(),
                            new android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                                @Override
                                public void onAuthenticationSucceeded(
                                        android.hardware.biometrics.BiometricPrompt.AuthenticationResult result) {
                                    notifyBiometric(true, 0, "");
                                }
                                @Override
                                public void onAuthenticationError(int errorCode, CharSequence errString) {
                                    notifyBiometric(false, errorCode,
                                            errString == null ? "" : errString.toString());
                                }
                                @Override
                                public void onAuthenticationFailed() {
                                    runOnUiThread(() -> {
                                        if (web != null) web.evaluateJavascript(
                                                "window.__onBiometricFailed && window.__onBiometricFailed()",
                                                null);
                                    });
                                }
                            });
                } catch (Exception e) {
                    notifyBiometric(false, -1, String.valueOf(e.getMessage()));
                }
            });
            return true;
        }

        /**
         * 备份加密导出：AES-GCM + PBKDF2-HMAC-SHA256（1200000 次迭代，32 字节随机盐/12 字节 IV；
         * 密码固定 4 位是既定取舍，靠高迭代拉长离线试错成本，旧备份照常解密），
         * 返回信封 JSON 字符串（与 JS WebCrypto 兜底同格式，可互相解密）；失败返回 null。
         * 密码只在本机参与加解密，不保存、不外传；忘了密码无法恢复。
         */
        @JavascriptInterface
        public String encryptBackup(String plain, String password) {
            try {
                if (plain == null || password == null || password.isEmpty()) return null;
                java.security.SecureRandom rnd = new java.security.SecureRandom();
                byte[] salt = new byte[32]; rnd.nextBytes(salt);
                byte[] iv = new byte[12]; rnd.nextBytes(iv);
                javax.crypto.SecretKey key = deriveBackupKey(password, salt, 1200000);
                javax.crypto.Cipher cipher =
                        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key,
                        new javax.crypto.spec.GCMParameterSpec(128, iv));
                byte[] cipherBytes = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
                JSONObject env = new JSONObject();
                env.put("app", "quick-phrases");
                env.put("type", "quick-phrases-encrypted-backup");
                env.put("encrypted", true);
                env.put("algorithm", "AES-GCM");
                env.put("backupVersion", 1);
                env.put("kdf", "PBKDF2-SHA256");
                env.put("iterations", 1200000);
                env.put("salt", Base64.encodeToString(salt, Base64.NO_WRAP));
                env.put("iv", Base64.encodeToString(iv, Base64.NO_WRAP));
                env.put("cipher", Base64.encodeToString(cipherBytes, Base64.NO_WRAP));
                return env.toString();
            } catch (Exception e) {
                return null;
            }
        }

        /**
         * 导入加密备份解密：密码不对/文件损坏/弱参数返回 null（JS 提示重试，不兜底重算）；
         * 原生加解密本身失败（算法不可用等）返回空串，JS 落到 WebCrypto 兜底。
         * 弱参数不接受：迭代 <100000 或 >5000000、盐 <16 字节、IV 不是 12 字节、
         * 算法/KDF 对不上都拒绝；旧备份（210000 次、16 字节盐）照常解密。
         */
        @JavascriptInterface
        public String decryptBackup(String envelopeJson, String password) {
            try {
                if (envelopeJson == null || password == null || password.isEmpty()) return null;
                JSONObject env = new JSONObject(envelopeJson);
                String algorithm = env.optString("algorithm", "AES-GCM");
                String kdf = env.optString("kdf", "PBKDF2-SHA256");
                if (!"AES-GCM".equals(algorithm) || !"PBKDF2-SHA256".equals(kdf)) return null;
                int iterations = env.optInt("iterations", env.optInt("kdfIterations", 210000));
                if (iterations < 100000 || iterations > 5000000) return null;
                byte[] salt = Base64.decode(env.getString("salt"), Base64.DEFAULT);
                byte[] iv = Base64.decode(env.has("iv") ? env.getString("iv") : env.getString("nonce"), Base64.DEFAULT);
                if (salt.length < 16 || iv.length != 12) return null;
                String cipherText = env.has("cipher") ? env.getString("cipher")
                        : env.has("ciphertext") ? env.getString("ciphertext")
                        : env.getString("encryptedData");
                byte[] cipherBytes = Base64.decode(cipherText, Base64.DEFAULT);
                if (cipherBytes.length < 17) return null;
                javax.crypto.Cipher cipher =
                        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                try {
                    cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                            deriveBackupKey(password, salt, iterations),
                            new javax.crypto.spec.GCMParameterSpec(128, iv));
                    return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
                } catch (javax.crypto.BadPaddingException e) {
                    // 非 ASCII 密码的旧备份是 PBEKeySpec 低 8 位编码，再试一次旧编码
                    boolean nonAscii = false;
                    for (int i = 0; i < password.length(); i++) {
                        if (password.charAt(i) > 127) { nonAscii = true; break; }
                    }
                    if (!nonAscii) return null; // 密码不对或密文被改
                    try {
                        cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                                deriveBackupKeyBytes(legacyPasswordBytes(password), salt, iterations),
                                new javax.crypto.spec.GCMParameterSpec(128, iv));
                        return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
                    } catch (javax.crypto.BadPaddingException e2) {
                        return null;
                    }
                }
            } catch (org.json.JSONException | IllegalArgumentException e) {
                return null; // 信封损坏/Base64 不合法
            } catch (Exception e) {
                return ""; // 原生实现失败，JS 走 WebCrypto 兜底
            }
        }


        /** 备份加解密异步版：PBKDF2 高迭代不在 JS 线程同步跑，页面不卡死；
         *  结果经 window.__onBackupCrypto(token, resultOrNull) 回调，空串=原生失败走兜底。 */
        @JavascriptInterface
        public boolean encryptBackupAsync(String plain, String password, String token) {
            return backupCryptoAsync(true, plain, password, token);
        }

        @JavascriptInterface
        public boolean decryptBackupAsync(String envelopeJson, String password, String token) {
            return backupCryptoAsync(false, envelopeJson, password, token);
        }

        private boolean backupCryptoAsync(boolean encrypt, String input,
                                          String password, String token) {
            if (input == null || password == null || token == null || token.isEmpty()) {
                return false;
            }
            try {
                new Thread(() -> {
                    String result;
                    try {
                        result = encrypt ? encryptBackup(input, password)
                                : decryptBackup(input, password);
                    } catch (Exception e) {
                        result = encrypt ? null : "";
                    }
                    final String payload = result;
                    runOnUiThread(() -> {
                        if (web != null) {
                            web.evaluateJavascript(
                                    "window.__onBackupCrypto && window.__onBackupCrypto("
                                            + JSONObject.quote(token) + ","
                                            + (payload == null ? "null"
                                                    : JSONObject.quote(payload)) + ")",
                                    null);
                        }
                    });
                }).start();
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 当前安装包的 versionCode（更新判断以它为准，不比版本号字符串）。 */
        @JavascriptInterface
        public long appVersionCode() {
            try {
                android.content.pm.PackageInfo info =
                        getPackageManager().getPackageInfo(getPackageName(), 0);
                return Build.VERSION.SDK_INT >= 28
                        ? info.getLongVersionCode() : info.versionCode;
            } catch (Exception e) {
                return 0;
            }
        }

        /** 更新资产选择：多个 APK 时按名字评分选正式包，不拿第一个凑数。
         *  精确名 > 带本版版本号 > 本项目名前缀 > 任意 APK；debug/test/unsigned 等降权，
         *  同分取体积大的（正式包通常比残包大）。下载后仍校验版本/签名。 */
        private JSONObject chooseUpdateAsset(JSONArray assets, String tag) {
            if (assets == null) return null;
            String ver = tag == null ? "" : tag.trim();
            if (ver.startsWith("v") || ver.startsWith("V")) ver = ver.substring(1);
            JSONObject best = null;
            int bestScore = -1;
            long bestSize = -1;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                if (a == null) continue;
                String name = a.optString("name", "");
                String low = name.toLowerCase();
                if (!low.endsWith(".apk")) continue;
                if (a.optString("browser_download_url", "").isEmpty()) continue;
                int score = 10;
                if (name.equals("快捷短语.apk")) score = 100;
                else if (!ver.isEmpty() && name.contains(ver)) score = 80;
                else if (low.startsWith("quick-phrases") || low.startsWith("super-copy")
                        || name.startsWith("快捷短语")) score = 60;
                if (low.contains("debug") || low.contains("test")
                        || low.contains("unsigned") || low.contains("sources")
                        || low.contains("javadoc")) score -= 50;
                long size = a.optLong("size", 0);
                if (score > bestScore || (score == bestScore && size > bestSize)) {
                    best = a; bestScore = score; bestSize = size;
                }
            }
            return best;
        }

        /**
         * 自动检测更新：查 GitHub Releases 最新版（公开仓库，免登录）。
         * 结果经 window.__onUpdateCheck(json) 回调 JS：成功含 tag、说明、
         * APK 下载地址；失败含 error（http_403 限流/no_apk/network），
         * 自动检测时 JS 静默，手动检查时 JS 明确提示原因。请求不走缓存。
         * 是否比当前新由 JS 按 versionCode 标记/发布顺序判断。
         */
        @JavascriptInterface
        public boolean checkUpdate() {
            if (!updateOperation.compareAndSet(false, true)) return false; // 更新一次只跑一个，JS 据此解除「正在检查」
            try {
            new Thread(() -> {
                String result = null;
                HttpURLConnection conn = null;
                try {
                    URL url = new URL("https://api.github.com/repos/"
                            + "bckongchengxiu/quick-phrases/releases/latest?t="
                            + System.currentTimeMillis());
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(8000);
                    conn.setReadTimeout(8000);
                    conn.setUseCaches(false);
                    conn.setRequestProperty("Accept", "application/vnd.github+json");
                    conn.setRequestProperty("Cache-Control", "no-cache");
                    conn.setRequestProperty("User-Agent", "quick-phrases-android");
                    int httpCode = conn.getResponseCode();
                    if (httpCode != 200) {
                        result = new JSONObject().put("error", "http_" + httpCode).toString();
                    } else {
                        StringBuilder sb = new StringBuilder();
                        try (InputStream in = conn.getInputStream();
                             BufferedReader reader = new BufferedReader(
                                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
                            char[] buf = new char[8192];
                            int n;
                            while ((n = reader.read(buf)) > 0) {
                                sb.append(buf, 0, n);
                                if (sb.length() > 512 * 1024) break;
                            }
                        }
                        JSONObject rel = new JSONObject(sb.toString());
                        String apkUrl = "", apkName = "";
                        long apkSize = 0;
                        JSONArray assets = rel.optJSONArray("assets");
                        JSONObject chosen = chooseUpdateAsset(assets,
                                rel.optString("tag_name", ""));
                        if (chosen != null) {
                            apkName = chosen.optString("name", "");
                            apkUrl = chosen.optString("browser_download_url", "");
                            apkSize = chosen.optLong("size", 0);
                        }
                        if (!apkUrl.isEmpty()) {
                            JSONObject out = new JSONObject();
                            out.put("tag", rel.optString("tag_name", ""));
                            out.put("name", rel.optString("name", ""));
                            out.put("body", rel.optString("body", ""));
                            out.put("htmlUrl", rel.optString("html_url", ""));
                            out.put("publishedAt", rel.optString("published_at", ""));
                            out.put("apkUrl", apkUrl);
                            out.put("apkName", apkName);
                            out.put("apkSize", apkSize);
                            result = out.toString();
                        } else {
                            result = new JSONObject().put("error", "no_apk").toString();
                        }
                    }
                } catch (Exception ignored) {
                    try {
                        result = new JSONObject().put("error", "network").toString();
                    } catch (Exception e2) {
                        result = null;
                    }
                } finally {
                    if (conn != null) conn.disconnect();
                    updateOperation.set(false);
                }
                final String payload = result;
                runOnUiThread(() -> {
                    if (web != null) {
                        web.evaluateJavascript(
                                "window.__onUpdateCheck && window.__onUpdateCheck("
                                        + (payload == null ? "null"
                                                : JSONObject.quote(payload)) + ")",
                                null);
                    }
                });
            }).start();
            return true;
            } catch (Exception e) {
                updateOperation.set(false);
                return false;
            }
        }

        /**
         * 自动下载更新 APK 到 cacheDir/updates/，进度经
         * window.__onUpdateProgress(0-100) 回调；下载完弹系统安装确认
         * （安卓不能静默安装，最后一步用户点确认，同签名覆盖保数据）。
         * 结果经 window.__onUpdateDownloaded(ok, code) 回调：
         * code=need_install_permission 表示还没允许本 App 安装应用，
         * JS 引导去系统设置开启后重试；其余失败 JS 提示可手动更新。
         * 只允许从 GitHub 官方域名下载。
         */
        @JavascriptInterface
        public boolean downloadUpdate(String apkUrl, String apkName) {
            return downloadUpdate(apkUrl, apkName, 0, "");
        }

        @JavascriptInterface
        public boolean downloadUpdate(String apkUrl, String apkName,
                                      long expectedSize, String expectedVersion) {
            try {
                URL url = new URL(apkUrl == null ? "" : apkUrl);
                if (!isAllowedUpdateUrl(url)) return false;
                if (expectedSize > MAX_UPDATE_BYTES) return false;
                String name = apkName == null ? "" : apkName.replaceAll("[^A-Za-z0-9._\\u4e00-\\u9fff-]", "_");
                if (!name.toLowerCase().endsWith(".apk") || name.length() < 5) {
                    name = "quick-phrases-update.apk";
                }
                final String fileName = name;
                final long expSize = expectedSize;
                final String expVer = expectedVersion == null ? "" : expectedVersion.trim();
                if (!updateOperation.compareAndSet(false, true)) return false;
                try {
                    new Thread(() -> downloadAndInstall(url, fileName, expSize, expVer)).start();
                } catch (Exception e) {
                    updateOperation.set(false);
                    return false;
                }
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 本 App 是否已被允许安装未知应用（Android 8 以下无此限制，恒 true）。 */
        @JavascriptInterface
        public boolean canInstallPackages() {
            try {
                return Build.VERSION.SDK_INT < 26
                        || getPackageManager().canRequestPackageInstalls();
            } catch (Exception e) {
                return false;
            }
        }

        /** 指定更新包是否已下载：同名非空不算，必须校验版本/签名/完整性。 */
        @JavascriptInterface
        public boolean hasDownloadedUpdate(String apkName) {
            return hasDownloadedUpdate(apkName, "", 0);
        }

        @JavascriptInterface
        public boolean hasDownloadedUpdate(String apkName, String expectedVersion,
                                           long expectedSize) {
            try {
                File file = updateFile(apkName);
                return file != null && validateUpdateFile(file, expectedVersion, expectedSize);
            } catch (Exception e) {
                return false;
            }
        }

        /** 校验更新包：长度与发布资产一致、包名一致、版本比当前新且与 tag 一致、
         *  签名与当前 App 一致、zip 完整含清单与 dex。旧包/残包一律不算已下载。 */
        private boolean validateUpdateFile(File file, String expectedVersion, long expectedSize) {
            try {
                if (file == null || !file.isFile() || file.length() == 0) return false;
                if (expectedSize > 0 && file.length() != expectedSize) return false;
                try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file)) {
                    if (zip.getEntry("AndroidManifest.xml") == null
                            || zip.getEntry("classes.dex") == null) return false;
                }
                int flags = Build.VERSION.SDK_INT >= 28
                        ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                        : android.content.pm.PackageManager.GET_SIGNATURES;
                android.content.pm.PackageInfo info =
                        getPackageManager().getPackageArchiveInfo(file.getAbsolutePath(), flags);
                if (info == null || !getPackageName().equals(info.packageName)) return false;
                long code = Build.VERSION.SDK_INT >= 28
                        ? info.getLongVersionCode() : info.versionCode;
                if (code <= appVersionCode()) return false;
                String exp = expectedVersion == null ? "" : expectedVersion.trim();
                if (exp.startsWith("v") || exp.startsWith("V")) exp = exp.substring(1);
                if (!exp.isEmpty() && !exp.equals(info.versionName)) return false;
                java.util.Set<String> mine = signingDigests(
                        getPackageManager().getPackageInfo(getPackageName(), flags));
                java.util.Set<String> theirs = signingDigests(info);
                return !mine.isEmpty() && mine.equals(theirs);
            } catch (Exception e) {
                return false;
            }
        }

        private java.util.Set<String> signingDigests(android.content.pm.PackageInfo info) {
            java.util.Set<String> out = new java.util.HashSet<>();
            try {
                android.content.pm.Signature[] sigs = null;
                if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
                    sigs = info.signingInfo.getApkContentsSigners();
                } else {
                    sigs = info.signatures;
                }
                if (sigs != null) {
                    java.security.MessageDigest md =
                            java.security.MessageDigest.getInstance("SHA-256");
                    for (android.content.pm.Signature sig : sigs) {
                        if (sig == null) continue;
                        byte[] d = md.digest(sig.toByteArray());
                        StringBuilder sb = new StringBuilder();
                        for (byte b : d) sb.append(String.format("%02x", b));
                        out.add(sb.toString());
                    }
                }
            } catch (Exception ignored) {}
            return out;
        }

        /**
         * 安装已下载好的更新包：开启安装权限返回后 JS 调用，直接弹系统安装确认。
         * 未授权或包不存在返回 false，JS 据此切回「去开启安装权限/自动下载更新」按钮，
         * 不会停在没有安装按钮的状态。
         */
        @JavascriptInterface
        public boolean installDownloadedUpdate(String apkName) {
            return installDownloadedUpdate(apkName, "", 0);
        }

        @JavascriptInterface
        public boolean installDownloadedUpdate(String apkName, String expectedVersion,
                                               long expectedSize) {
            if (!updateOperation.compareAndSet(false, true)) return false;
            try {
                if (!canInstallPackages()) return false;
                File file = updateFile(apkName);
                if (file == null || !validateUpdateFile(file, expectedVersion, expectedSize)) {
                    return false;
                }
                return launchUpdateInstaller(file);
            } catch (Exception e) {
                return false;
            } finally {
                updateOperation.set(false);
            }
        }

        /**
         * 打开系统「允许安装未知应用」设置页。用 startActivityForResult，
         * 返回时 onActivityResult + onResume 都会通知 JS 重新检测权限并切换按钮；
         * 旧版只 startActivity 且回前台不复查，弹窗停在「去开启安装权限」无安装按钮。
         */
        @JavascriptInterface
        public boolean openInstallPermissionSettings() {
            try {
                suppressRelock = true;
                runOnUiThread(() -> {
                    try {
                        Intent intent = new Intent(
                                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName()));
                        startActivityForResult(intent, INSTALL_PERMISSION_REQUEST);
                    } catch (Exception e) {
                        notifyUpdatePermissionResume();
                    }
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        private static final long MAX_UPDATE_BYTES = 100L * 1024 * 1024;
        /** 0.1.169 检查/下载/安装更新共用一把锁，一次只跑一个。 */
        private final java.util.concurrent.atomic.AtomicBoolean updateOperation =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        private boolean isAllowedUpdateUrl(URL url) {
            if (url == null || !"https".equals(url.getProtocol())) return false;
            String host = url.getHost() == null ? "" : url.getHost();
            return host.equals("github.com")
                    || host.equals("objects.githubusercontent.com")
                    || host.equals("release-assets.githubusercontent.com");
        }

        private void downloadAndInstall(URL url, String fileName,
                                        long expectedSize, String expectedVersion) {
            HttpURLConnection conn = null;
            try {
                File dir = new File(getCacheDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("mkdirs");
                File file = new File(dir, fileName);
                File part = new File(dir, fileName + ".part"); /* 先下到残包文件，校验过才转正 */
                // 手动跟重定向：每一跳都验 https+域名白名单，不被重定向带去别处下载
                URL cur = url;
                int code = 0;
                for (int hop = 0; hop <= 5; hop++) {
                    if (!isAllowedUpdateUrl(cur)) throw new Exception("host");
                    conn = (HttpURLConnection) cur.openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", "quick-phrases-android");
                    code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303
                            || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        conn = null;
                        if (loc == null || loc.isEmpty() || hop == 5) {
                            throw new Exception("redirect");
                        }
                        cur = new URL(cur, loc);
                        continue;
                    }
                    break;
                }
                if (conn == null || code != 200) throw new Exception("http");
                long total = conn.getContentLengthLong();
                long cap = expectedSize > 0
                        ? Math.min(expectedSize, MAX_UPDATE_BYTES) : MAX_UPDATE_BYTES;
                if (total > cap) throw new Exception("too_large");
                long done = 0;
                int lastPct = -1;
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        done += n;
                        if (done > cap) throw new Exception("too_large");
                        out.write(buf, 0, n);
                        if (total > 0) {
                            int pct = (int) Math.min(100, done * 100 / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                final int p = pct;
                                final long doneBytes = done;
                                final long totalBytes = total;
                                runOnUiThread(() -> {
                                    if (web != null) web.evaluateJavascript(
                                            "window.__onUpdateProgress && "
                                                    + "window.__onUpdateProgress(" + p + ","
                                                    + doneBytes + "," + totalBytes + ")",
                                            null);
                                });
                            }
                        }
                    }
                    out.flush();
                }
                if (part.length() == 0) throw new Exception("empty");
                if (total > 0 && done != total) throw new Exception("truncated");
                if (!validateUpdateFile(part, expectedVersion, expectedSize)) {
                    try { part.delete(); } catch (Exception ignored) {}
                    throw new Exception("invalid_package");
                }
                if (file.exists() && !file.delete()) throw new Exception("replace");
                if (!part.renameTo(file)) throw new Exception("rename");
                if (!canInstallPackages()) {
                    // 包已下载好留在 cacheDir/updates/，开启权限返回后 JS 直接安装它
                    updateOperation.set(false);
                    notifyUpdateDownloaded(false, "need_install_permission");
                    return;
                }
                if (launchUpdateInstaller(file)) {
                    updateOperation.set(false);
                    notifyUpdateDownloaded(true, "");
                } else {
                    updateOperation.set(false);
                    notifyUpdateDownloaded(false, "install_failed");
                }
            } catch (Exception e) {
                try {
                    File partFile = new File(new File(getCacheDir(), "updates"),
                            fileName + ".part");
                    if (partFile.exists()) partFile.delete();
                } catch (Exception ignored) {}
                updateOperation.set(false);
                notifyUpdateDownloaded(false, "download_failed");
            } finally {
                if (conn != null) conn.disconnect();
                updateOperation.set(false);
            }
        }

        /** 更新包文件（cacheDir/updates/<清洗后的文件名>），防路径穿越。 */
        private File updateFile(String apkName) {
            String name = apkName == null ? "" : apkName.replaceAll("[^A-Za-z0-9._\\u4e00-\\u9fff-]", "_");
            if (!name.toLowerCase().endsWith(".apk") || name.length() < 5
                    || name.contains("..")) {
                return null;
            }
            File dir = new File(getCacheDir(), "updates");
            File file = new File(dir, name);
            try {
                if (!file.getCanonicalPath().startsWith(dir.getCanonicalPath())) return null;
            } catch (Exception e) {
                return null;
            }
            return file;
        }

        /** 弹系统安装确认；真正拉起成功才返回 true，失败保留弹窗可重试。 */
        private boolean launchUpdateInstaller(File file) {
            try {
                Uri uri = new Uri.Builder()
                        .scheme("content")
                        .authority(getPackageName() + ".fileprovider")
                        .appendPath(file.getName())
                        .build();
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(uri, "application/vnd.android.package-archive");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
                suppressRelock = true; // 系统安装弹窗期间不触发重新锁定
                final boolean[] launched = {false};
                final java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                Runnable task = () -> {
                    try {
                        exiting = true;
                        try {
                            if (biometricCancel != null) biometricCancel.cancel();
                        } catch (Exception ignored) {}
                        startActivity(intent); /* 抛错即拉起失败：悬浮窗/路线都还没停，不用恢复 */
                        launched[0] = true;
                        try {
                            stopService(new Intent(MainActivity.this, FloatingService.class));
                            stopService(new Intent(MainActivity.this, RouteNavService.class));
                        } catch (Exception ignored) {}
                    } catch (Exception e) {
                        exiting = false;
                        suppressRelock = false;
                        launched[0] = false;
                        latch.countDown();
                        return;
                    }
                    try {
                        finishAndRemoveTask();
                    } catch (Exception ignored) {
                        try { finish(); } catch (Exception ignored2) {}
                    }
                    new Handler(Looper.getMainLooper()).postDelayed(() -> {
                        try { Process.killProcess(Process.myPid()); } catch (Exception ignored) {}
                        System.exit(0);
                    }, 1200);
                    latch.countDown();
                };
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    task.run();
                } else {
                    runOnUiThread(task);
                    if (!latch.await(5, java.util.concurrent.TimeUnit.SECONDS)) return false;
                }
                return launched[0];
            } catch (Exception e) {
                return false;
            }
        }

        private void notifyUpdateDownloaded(boolean ok, String code) {
            runOnUiThread(() -> {
                if (web != null) {
                    web.evaluateJavascript(
                            "window.__onUpdateDownloaded && window.__onUpdateDownloaded("
                                    + ok + "," + JSONObject.quote(code == null ? "" : code) + ")",
                            null);
                }
            });
        }

        /**
         * PBKDF2-HMAC-SHA256 手工实现，密码按 UTF-8 编码，与浏览器 WebCrypto
         * TextEncoder 一致。PBEKeySpec 把每个 char 截成低 8 位，中文等非 ASCII
         * 密码在 App 加密、浏览器解密（或反过来）会对不上。dkLen=32=hLen 只需一块。
         */
        private javax.crypto.SecretKey deriveBackupKey(String password, byte[] salt, int iterations)
                throws Exception {
            return deriveBackupKeyBytes(password.getBytes(StandardCharsets.UTF_8), salt, iterations);
        }

        private javax.crypto.SecretKey deriveBackupKeyBytes(byte[] passwordBytes, byte[] salt,
                                                            int iterations) throws Exception {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(passwordBytes, "HmacSHA256"));
            mac.update(salt);
            byte[] u = mac.doFinal(new byte[]{0, 0, 0, 1});
            byte[] t = u.clone();
            for (int i = 1; i < iterations; i++) {
                u = mac.doFinal(u);
                for (int j = 0; j < t.length; j++) t[j] ^= u[j];
            }
            return new javax.crypto.spec.SecretKeySpec(t, "AES");
        }

        /** 旧版 PBEKeySpec 的密码字节：每 char 取低 8 位。只用于解密旧备份兜底。 */
        private byte[] legacyPasswordBytes(String password) {
            byte[] out = new byte[password.length()];
            for (int i = 0; i < password.length(); i++) out[i] = (byte) password.charAt(i);
            return out;
        }
    }

    private void notifyBiometric(boolean ok, int code, String msg) {
        biometricShowing = false;
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(
                        "window.__onBiometric && window.__onBiometric(" + ok + "," + code
                                + "," + JSONObject.quote(msg == null ? "" : msg) + ")",
                        null);
            }
            // 弹窗关闭后稍等再解除抑制，避免弹窗引起的 pause/resume 误触发锁屏
            if (web != null) web.postDelayed(() -> suppressRelock = false, 800);
            else suppressRelock = false;
        });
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
            // MIME/扩展名按图片实际格式（魔数）定，不把 PNG/GIF/WebP 标成 JPEG
            String mime = "image/jpeg";
            String ext = ".jpg";
            if (bytes.length >= 8 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P'
                    && bytes[2] == 'N' && bytes[3] == 'G') {
                mime = "image/png"; ext = ".png";
            } else if (bytes.length >= 6 && bytes[0] == 'G' && bytes[1] == 'I'
                    && bytes[2] == 'F' && bytes[3] == '8') {
                mime = "image/gif"; ext = ".gif";
            } else if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I'
                    && bytes[2] == 'F' && bytes[3] == 'F' && bytes[8] == 'W'
                    && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
                mime = "image/webp"; ext = ".webp";
            }
            String name = filename == null || filename.isEmpty() ? "快捷短语" + ext : filename;
            int dot = name.lastIndexOf('.');
            if (dot > 0) name = name.substring(0, dot) + ext;
            else name = name + ext;
            final String mimeType = mime;
            final String displayName = name;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
                values.put(MediaStore.Images.Media.MIME_TYPE, mimeType);
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/快捷短语");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return false;
                try {
                    OutputStream out = getContentResolver().openOutputStream(uri);
                    if (out == null) throw new Exception("no stream");
                    try {
                        out.write(bytes);
                        out.flush();
                    } finally {
                        out.close();
                    }
                    values.clear();
                    values.put(MediaStore.Images.Media.IS_PENDING, 0);
                    if (getContentResolver().update(uri, values, null, null) <= 0) {
                        throw new Exception("publish failed");
                    }
                    return true;
                } catch (Exception e) {
                    // 失败删掉 pending 条目，不留相册里看不见的残留
                    try { getContentResolver().delete(uri, null, null); }
                    catch (Exception ignored) {}
                    return false;
                }
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES), "快捷短语");
                if (!dir.exists() && !dir.mkdirs()) return false;
                File file = new File(dir, displayName);
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(bytes);
                    out.flush();
                } catch (Exception e) {
                    try { file.delete(); } catch (Exception ignored) {}
                    return false;
                }
                MediaScannerConnection.scanFile(this,
                        new String[]{file.getAbsolutePath()},
                        new String[]{mimeType}, null);
                return true;
            }
        } catch (Exception e) {
            return false;
        }
    }

    private void notifyRoadName(String token, String road, String address) {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript("window.__onRoadName && window.__onRoadName("
                        + JSONObject.quote(token == null ? "" : token) + ","
                        + JSONObject.quote(road == null ? "" : road) + ","
                        + JSONObject.quote(address == null ? "" : address) + ")", null);
            }
        });
    }

    private void handleRoadAddresses(String token, java.util.List<android.location.Address> list) {
        String road = "";
        String address = "";
        try {
            if (list != null && !list.isEmpty()) {
                android.location.Address a = list.get(0);
                if (a.getThoroughfare() != null) road = a.getThoroughfare().trim();
                if (road.isEmpty() && a.getFeatureName() != null) {
                    String f = a.getFeatureName().trim();
                    if (f.matches(".*(大道|大街|公路|高速|快速路|路|街|巷|弄|胡同|桥|隧道|环线|国道|省道|县道|乡道)$")) road = f;
                }
                if (a.getMaxAddressLineIndex() >= 0 && a.getAddressLine(0) != null) {
                    address = a.getAddressLine(0).trim();
                }
            }
        } catch (Exception ignored) {
        }
        notifyRoadName(token, road, address);
    }

    private void reverseRoadNameAsync(double lat, double lng, String token) {
        try {
            if (!android.location.Geocoder.isPresent()) {
                notifyRoadName(token, "", "");
                return;
            }
            android.location.Geocoder geocoder =
                    new android.location.Geocoder(this, java.util.Locale.CHINA);
            if (Build.VERSION.SDK_INT >= 33) {
                geocoder.getFromLocation(lat, lng, 1,
                        new android.location.Geocoder.GeocodeListener() {
                            @Override
                            public void onGeocode(java.util.List<android.location.Address> addresses) {
                                handleRoadAddresses(token, addresses);
                            }

                            @Override
                            public void onError(String errorMessage) {
                                notifyRoadName(token, "", "");
                            }
                        });
            } else {
                new Thread(() -> {
                    try {
                        handleRoadAddresses(token, geocoder.getFromLocation(lat, lng, 1));
                    } catch (Exception e) {
                        notifyRoadName(token, "", "");
                    }
                }).start();
            }
        } catch (Exception e) {
            notifyRoadName(token, "", "");
        }
    }

    private void notifyCurrentLocation(Double lat, Double lng, Double acc, String token) {
        notifyCurrentLocation(lat, lng, acc, token, null);
    }

    private void notifyCurrentLocation(Double lat, Double lng, Double acc, String token, String err) {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript("window.__onCurrentLocation && window.__onCurrentLocation("
                        + (lat == null ? "null" : lat.toString()) + ","
                        + (lng == null ? "null" : lng.toString()) + ","
                        + (acc == null ? "null" : acc.toString()) + ","
                        + JSONObject.quote(token == null ? "" : token) + ","
                        + (err == null ? "null" : JSONObject.quote(err)) + ")", null);
            }
        });
    }

    private void fetchCurrentLocation(String token) {
        final String tk = token == null ? "" : token;
        try {
            android.location.LocationManager lm =
                    (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) { notifyCurrentLocation(null, null, null, tk); return; }
            java.util.List<String> providers = new java.util.ArrayList<>();
            if (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER))
                providers.add(android.location.LocationManager.GPS_PROVIDER);
            if (lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER))
                providers.add(android.location.LocationManager.NETWORK_PROVIDER);
            if (Build.VERSION.SDK_INT >= 31
                    && lm.isProviderEnabled(android.location.LocationManager.FUSED_PROVIDER))
                providers.add(android.location.LocationManager.FUSED_PROVIDER);
            if (providers.isEmpty()) { notifyCurrentLocation(null, null, null, tk, "timeout"); return; }
            // 0.1.158 不用旧缓存：不读 getLastKnownLocation，只收本次请求开始后新产生的定位；
            // 精度 50 米内马上用，100 米内先留作备选等更准的，15 秒仍超 100 米报精度不够，
            // 一个新定位都没有报超时。两种情况都不回退保存旧位置。
            final long startElapsed = android.os.SystemClock.elapsedRealtimeNanos();
            final boolean[] done = {false};
            final android.location.Location[] best = {null};
            final Handler handler = new Handler(Looper.getMainLooper());
            final Runnable[] timeoutRef = new Runnable[1];
            android.location.LocationListener listener = new android.location.LocationListener() {
                @Override public void onLocationChanged(android.location.Location loc) {
                    if (done[0] || loc == null) return;
                    // 请求开始前产生的缓存定位不要（容 1 秒时钟取整）
                    if (loc.getElapsedRealtimeNanos() < startElapsed - 1000000000L) return;
                    float acc = loc.hasAccuracy() ? loc.getAccuracy() : Float.MAX_VALUE;
                    // 兼顾新旧：备选每旧 1 秒约按多 8 米误差算，不拿十几秒前的
                    // 高精度旧位置冒充当前位置。
                    boolean better = best[0] == null;
                    if (!better) {
                        float bestAcc = best[0].hasAccuracy()
                                ? best[0].getAccuracy() : Float.MAX_VALUE;
                        double ageSec = Math.max(0,
                                (loc.getElapsedRealtimeNanos()
                                        - best[0].getElapsedRealtimeNanos()) / 1e9);
                        better = acc < bestAcc + ageSec * 8;
                    }
                    if (better) best[0] = loc;
                    if (acc <= 50f) {
                        done[0] = true;
                        handler.removeCallbacks(timeoutRef[0]);
                        try { lm.removeUpdates(this); } catch (Exception ignored) {}
                        notifyCurrentLocation(loc.getLatitude(), loc.getLongitude(),
                                loc.hasAccuracy() ? (double) loc.getAccuracy() : null, tk);
                    }
                }
                @Override public void onProviderDisabled(String p) {}
                @Override public void onProviderEnabled(String p) {}
                @Override public void onStatusChanged(String p, int st, android.os.Bundle ex) {}
            };
            boolean anyRequested = false;
            for (String pr : providers) {
                try { lm.requestLocationUpdates(pr, 0, 0, listener, Looper.getMainLooper()); anyRequested = true; }
                catch (Exception ignored) {}
            }
            if (!anyRequested) { notifyCurrentLocation(null, null, null, tk, "timeout"); return; }
            timeoutRef[0] = () -> {
                if (done[0]) return; done[0] = true;
                try { lm.removeUpdates(listener); } catch (Exception ignored) {}
                android.location.Location b = best[0];
                if (b != null && b.hasAccuracy() && b.getAccuracy() <= 100f)
                    notifyCurrentLocation(b.getLatitude(), b.getLongitude(),
                            (double) b.getAccuracy(), tk);
                else if (b != null)
                    notifyCurrentLocation(null, null,
                            b.hasAccuracy() ? (double) b.getAccuracy() : null, tk, "accuracy");
                else notifyCurrentLocation(null, null, null, tk, "timeout");
            };
            handler.postDelayed(timeoutRef[0], 15000);
        } catch (Exception e) {
            notifyCurrentLocation(null, null, null, tk);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == LOCATION_PERMISSION_REQUEST) {
            boolean granted = false;
            for (int r : grantResults) if (r == PackageManager.PERMISSION_GRANTED) granted = true;
            java.util.List<String> tokens;
            synchronized (pendingLocationTokens) {
                tokens = new java.util.ArrayList<>(pendingLocationTokens);
                pendingLocationTokens.clear();
            }
            // tokens 为空说明是重复的权限结果，不发无 token 回调，避免串到新请求
            for (String tk : tokens) {
                if (granted) fetchCurrentLocation(tk);
                else notifyCurrentLocation(null, null, null, tk);
            }
            return;
        }
        if (requestCode == ROUTE_PERMISSION_REQUEST) {
            boolean granted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED;
            notifyRoutePermission(granted);
            return;
        }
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

    /** 回到 App 时通知 JS 复查安装权限并切换更新弹窗按钮（开启权限返回必走）。 */
    private void notifyUpdatePermissionResume() {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(
                        "window.__onUpdatePermissionResume && window.__onUpdatePermissionResume()",
                        null);
            }
        });
    }

    /** 回到 App 时通知 JS 复查悬浮窗权限（开启权限返回后自动打开待订标题）。 */
    private void notifyFloatingPermissionResume() {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(
                        "window.__onFloatingPermissionResume && window.__onFloatingPermissionResume();"
                                + "window.__onRouteResume && window.__onRouteResume()",
                        null);
            }
        });
    }

    private void notifyRoutePermission(boolean granted) {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(
                        "window.__onRoutePermission && window.__onRoutePermission("
                                + granted + ")", null);
            }
        });
    }

    /** 路线导航通知点回 App：打开路线页。 */
    private void handleOpenTabIntent(Intent intent) {
        if (intent != null) {
            String tab = intent.getStringExtra("open_tab");
            if (tab != null && !tab.isEmpty()) {
                pendingOpenTab = tab;
                intent.removeExtra("open_tab");
            }
        }
        notifyOpenTab();
    }

    private void notifyOpenTab() {
        if (pendingOpenTab == null || !pageLoaded || web == null) return;
        String tab = pendingOpenTab;
        pendingOpenTab = null;
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(
                        "window.__onOpenTab && window.__onOpenTab("
                                + JSONObject.quote(tab) + ")", null);
            }
        });
    }

    /** 悬浮窗「+」打开主程序：页面就绪后通知 JS 进入再选一条加入悬浮窗的点选模式。 */
    private void handleFloatingAddIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(FloatingService.EXTRA_ADD_PICK, false)) {
            intent.removeExtra(FloatingService.EXTRA_ADD_PICK);
            pendingFloatingAddPick = true;
        }
        notifyFloatingAddPick();
    }

    private void notifyFloatingAddPick() {
        if (!pendingFloatingAddPick || !pageLoaded || web == null) return;
        pendingFloatingAddPick = false;
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(
                        "window.__onFloatingAddPick && window.__onFloatingAddPick()", null);
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleFloatingAddIntent(intent);
        handleOpenTabIntent(intent);
    }

    private void notifyExport(boolean ok, String code) {
        runOnUiThread(() -> {
            if (web == null || !pageLoaded) {
                pendingExportResult = ok;
                pendingExportCode = code;
                return;
            }
            web.evaluateJavascript(
                    "window.__onExportDone && window.__onExportDone(" + ok + ","
                            + JSONObject.quote(code == null ? "" : code) + ")", null);
        });
    }

    private void notifyMapPickerResult(String json) {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(
                        "window.__onMapPickerResult && window.__onMapPickerResult("
                                + (json == null ? "null" : JSONObject.quote(json)) + ")",
                        null);
            }
        });
    }

    private void notifyImportError(String msg) {
        runOnUiThread(() -> {
            if (web == null || !pageLoaded) {
                pendingImportError = msg;
                return;
            }
            web.evaluateJavascript(
                    "window.__onImportError && window.__onImportError("
                            + JSONObject.quote(msg == null ? "" : msg) + ")", null);
        });
    }

    private void notifyImport(String json) {
        runOnUiThread(() -> {
            if (web == null || !pageLoaded) {
                pendingImportContent = json;
                hasPendingImport = true;
                return;
            }
            String arg = json == null ? "null" : JSONObject.quote(json);
            web.evaluateJavascript(
                    "window.__onImportBackup && window.__onImportBackup(" + arg + ")", null);
        });
    }

    /** 进程被杀后重启、页面加载完时，把选文件期间存下的导入/导出回调补发给 JS。 */
    private void deliverPendingFileCallbacks() {
        if (!pageLoaded || web == null) return;
        if (pendingExportResult != null) {
            boolean ok = pendingExportResult;
            String code = pendingExportCode;
            pendingExportResult = null;
            pendingExportCode = null;
            notifyExport(ok, code);
        }
        if (pendingImportError != null) {
            String msg = pendingImportError;
            pendingImportError = null;
            notifyImportError(msg);
        }
        if (hasPendingImport) {
            String json = pendingImportContent;
            pendingImportContent = null;
            hasPendingImport = false;
            notifyImport(json);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState == null) {
            // 全新启动：上次选文件没走完留下的待导出文件/标记清掉，不留明文备份在内部存储
            try { pendingExportFile().delete(); } catch (Exception ignored) {}
            try { pendingImportMarker().delete(); } catch (Exception ignored) {}
        } else if (pendingExportFile().exists() || pendingImportMarker().exists()) {
            suppressRelock = true;
        }
        // 状态栏/导航栏与顶栏渐变衔接：浅色顶栏渐变起点，深色同步深色渐变起点，白色图标
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        Window win = getWindow();
        win.setStatusBarColor(Color.parseColor(night ? "#0D5A68" : "#0A6B7C"));
        win.setNavigationBarColor(Color.parseColor(night ? "#0D181B" : "#EDF4F4"));
        win.getDecorView().setSystemUiVisibility(0);
        web = new WebView(this);
        // 0.1.184 恢复硬件加速保帧率；0.1.185 防穿模靠滚动中暂停走动动画、
        // 去列表阴影/滤镜层，滚动停稳后强制重绘一次清残影（不拖慢滚动本身）。
        web.setLayerType(View.LAYER_TYPE_NONE, null);
        final Handler scrollStopHandler = new Handler(Looper.getMainLooper());
        final Runnable scrollStopRepaint = () -> { if (web != null) web.invalidate(); };
        web.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
            scrollStopHandler.removeCallbacks(scrollStopRepaint);
            scrollStopHandler.postDelayed(scrollStopRepaint, 160);
        });
        web.setBackgroundColor(Color.parseColor(night ? "#0F172A" : "#EEF1F8"));
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);
        // 0.1.183 恢复正常大小：宽视口必须开着，页面 width=device-width
        // 才按手机宽度排版；182 关掉后个别机型按桌面宽度排版、整页缩得很小。
        // 整页总览关掉，不把页面再缩放一遍。
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            s.setForceDark(WebSettings.FORCE_DARK_OFF);
        }
        // 不设初始缩放：交给页面 initial-scale=1 按手机宽度正常显示。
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
                suppressRelock = true;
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
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view,
                    android.webkit.WebResourceRequest request) {
                return handleNavigation(request == null || request.getUrl() == null
                        ? null : request.getUrl().toString());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleNavigation(url);
            }

            /** 外链走系统浏览器/对应 App，不在带 Bridge 的 WebView 内打开。 */
            private boolean handleNavigation(String url) {
                if (url == null || url.startsWith("file:///android_asset/")
                        || url.startsWith("about:")) return false;
                try {
                    String lower = url.toLowerCase(java.util.Locale.ROOT);
                    if (lower.startsWith("http://") || lower.startsWith("https://")
                            || lower.startsWith("geo:") || lower.startsWith("qqmap:")
                            || lower.startsWith("androidamap:") || lower.startsWith("baidumap:")) {
                        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                        startActivity(intent);
                    }
                    // javascript:/data:/其它 scheme 一律拦截，不在 WebView 内执行
                } catch (Exception ignored) {}
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageLoaded = true;
                notifyFloatingAddPick();
                notifyOpenTab();
                deliverPendingFileCallbacks();
            }
        });
        setContentView(web);
        // 收集最近外部复制：App 存活/前台时监听剪贴板变化进队列（见 ClipboardRecent）。
        try {
            clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            clipboardListener = () -> ClipboardRecent.captureChanged(MainActivity.this);
            if (clipboardManager != null) {
                clipboardManager.addPrimaryClipChangedListener(clipboardListener);
            }
        } catch (Exception ignored) {}
        ClipboardRecent.captureCurrent(this);
        handleFloatingAddIntent(getIntent());
        handleOpenTabIntent(getIntent());
        web.loadUrl("file:///android_asset/index.html");
    }


    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == INSTALL_PERMISSION_REQUEST) {
            // 从「允许安装未知应用」设置返回：立刻让 JS 复查权限、切出安装按钮
            notifyUpdatePermissionResume();
            return;
        }
        if (requestCode == MAP_PICK_REQUEST) {
            String result = null;
            if (resultCode == RESULT_OK && data != null) {
                result = data.getStringExtra(MapPickerActivity.EXTRA_RESULT);
            }
            notifyMapPickerResult(result);
            return;
        }
        if (requestCode == EXPORT_REQUEST) {
            // 大文件写入放后台线程，主线程不卡死；结果经 notifyExport 回主线程提示
            final Uri exportUri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
            final String inMemory = pendingExport;
            pendingExport = null;
            new Thread(() -> {
                boolean ok = false;
                String code = exportUri == null ? "cancel" : "error";
                if (exportUri != null) {
                    String content = inMemory != null ? inMemory : readPendingExportFile();
                    if (content != null) {
                        OutputStream out = null;
                        try {
                            out = getContentResolver().openOutputStream(exportUri, "wt");
                            if (out != null) {
                                out.write(content.getBytes(StandardCharsets.UTF_8));
                                out.flush();
                                out.close();
                                out = null;
                                ok = true; // 关闭成功后才算导出成功，关闭失败不报成功
                                code = "";
                            }
                        } catch (Exception ignored) {
                            ok = false;
                        } finally {
                            if (out != null) {
                                try { out.close(); } catch (Exception ignored) {}
                            }
                        }
                    }
                }
                try { pendingExportFile().delete(); } catch (Exception ignored) {}
                notifyExport(ok, code);
            }).start();
            return;
        }
        if (requestCode == IMPORT_REQUEST) {
            try { pendingImportMarker().delete(); } catch (Exception ignored) {}
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                notifyImport(null); // 用户取消选文件
                return;
            }
            // 大文件读取放后台线程，主线程不卡死；结果经 notifyImport 回主线程
            final Uri importUri = data.getData();
            new Thread(() -> {
                String content = null;
                String error = null;
                try (InputStream in = getContentResolver().openInputStream(importUri);
                     BufferedReader reader = new BufferedReader(
                             new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    if (in == null) throw new Exception("no stream");
                    StringBuilder sb = new StringBuilder();
                    char[] buf = new char[8192];
                    int n;
                    while ((n = reader.read(buf)) > 0) {
                        sb.append(buf, 0, n);
                        if (sb.length() > 128 * 1024 * 1024) {
                            error = "备份文件太大了（超过 128MB），没有导入，原数据没有改动。";
                            break;
                        }
                    }
                    if (error == null) content = sb.toString();
                } catch (Exception e) {
                    error = "备份文件读取失败，导入没有完成，原数据没有改动。请重新选择文件重试。";
                }
                if (error != null) notifyImportError(error);
                else if (content == null || content.isEmpty()) {
                    notifyImportError("选的文件是空的，导入没有完成，原数据没有改动。请选择快捷短语导出的备份文件。");
                } else notifyImport(content);
            }).start();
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

    /** 切后台/回前台通知 JS：安全锁屏按设置决定是否重新锁定（抑制期间不锁）。 */
    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) {
            web.evaluateJavascript(
                    "window.__onAppPause && window.__onAppPause(" + (suppressRelock ? 1 : 0) + ")",
                    null);
        }
    }

    // 0.1.182 横竖屏/字体/显示大小变化后只通知页面重排并整页重绘；
    // 不再给整页加 translateZ 图层，那会在部分机型留下旧画面重影。
    private void forceWebRelayout() {
        if (web == null) return;
        web.requestLayout();
        web.invalidate();
        web.evaluateJavascript("window.dispatchEvent(new Event('resize'));", null);
        web.postInvalidateDelayed(80);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        forceWebRelayout();
    }

    @Override
    protected void onResume() {
        super.onResume();
        forceWebRelayout();
        // 从外部 App 回来时先把当前剪贴板（最后复制的一条）收进队列。
        ClipboardRecent.captureCurrent(this);
        notifyUpdatePermissionResume();
        notifyFloatingPermissionResume();
        notifyFloatingAddPick();
        if (web != null) {
            web.evaluateJavascript(
                    "window.__onAppResume && window.__onAppResume(" + (suppressRelock ? 1 : 0) + ")",
                    null);
            if (suppressRelock) web.postDelayed(() -> suppressRelock = false, 800);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 获焦后再读一次：onResume 时窗口可能还没真正获焦，读到的是空。
        if (hasFocus) ClipboardRecent.captureCurrent(this);
    }

    @Override
    protected void onDestroy() {
        try {
            if (clipboardManager != null && clipboardListener != null) {
                clipboardManager.removePrimaryClipChangedListener(clipboardListener);
            }
        } catch (Exception ignored) {}
        super.onDestroy();
    }

    /** 关闭 App 并清后台：悬浮窗、最近任务和进程一起关掉。 */
    private void closeAppAndBackground() {
        runOnUiThread(() -> {
            if (exiting) return;
            exiting = true;
            try {
                if (biometricCancel != null) biometricCancel.cancel();
            } catch (Exception ignored) {}
            try {
                stopService(new Intent(MainActivity.this, FloatingService.class));
                stopService(new Intent(MainActivity.this, RouteNavService.class));
            } catch (Exception ignored) {}
            try {
                finishAndRemoveTask();
            } catch (Exception ignored) {
                try { finish(); } catch (Exception ignored2) {}
            }
            // 留一点时间让 WebView/localStorage 与服务停止收尾，再结束进程清后台。
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try { Process.killProcess(Process.myPid()); } catch (Exception ignored) {}
                System.exit(0);
            }, 500);
        });
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript(
            "(window.__onBack && window.__onBack()) ? 'handled' : 'exit'",
            value -> {
                if (value == null || !value.contains("handled")) {
                    closeAppAndBackground();
                }
            });
    }
}
