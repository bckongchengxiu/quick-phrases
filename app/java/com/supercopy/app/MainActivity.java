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
    private String pendingSaveDataUrl;
    private String pendingSaveFilename;
    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private String pendingExport;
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
         *  window.__onCurrentLocation(lat,lng,acc) 回调，坐标 WGS-84，页面转 GCJ-02。 */
        @JavascriptInterface
        public void requestCurrentLocation() {
            runOnUiThread(() -> {
                try {
                    if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                                != PackageManager.PERMISSION_GRANTED
                            && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                                != PackageManager.PERMISSION_GRANTED) {
                        suppressRelock = true;
                        requestPermissions(new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION},
                                LOCATION_PERMISSION_REQUEST);
                        return;
                    }
                    fetchCurrentLocation();
                } catch (Exception e) {
                    notifyCurrentLocation(null, null, null);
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
                intent.putExtra(FloatingService.EXTRA_JSON, json);
                runOnUiThread(() -> {
                    try {
                        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
                        else startService(intent);
                    } catch (Exception ignored) {}
                });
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
                runOnUiThread(() -> {
                    try {
                        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
                        else startService(intent);
                    } catch (Exception ignored) {}
                });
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
         * 已在悬浮窗里的不重复加。返回 ok:总数 / already:总数 / not_running /
         * need_permission / fail。
         */
        @JavascriptInterface
        public String addFloating(String json) {
            try {
                if (json == null || json.isEmpty()) return "fail";
                if (!floatingPermission()) return "need_permission";
                if (!FloatingService.isRunning()) return "not_running";
                JSONArray add = new JSONObject(json).optJSONArray("titles");
                if (add == null || add.length() == 0) return "fail";
                JSONObject one = add.optJSONObject(0);
                if (one == null) return "fail";
                android.content.SharedPreferences prefs =
                        getSharedPreferences("floating_window", MODE_PRIVATE);
                JSONArray titles = new JSONArray();
                try {
                    JSONArray old = new JSONObject(prefs.getString("payload", ""))
                            .optJSONArray("titles");
                    if (old != null) titles = old;
                } catch (Exception ignored) {}
                String oneId = one.optString("id", "");
                for (int i = 0; i < titles.length(); i++) {
                    JSONObject t = titles.optJSONObject(i);
                    if (t == null) continue;
                    boolean same = (!oneId.isEmpty() && oneId.equals(t.optString("id", "")))
                            || (t.optString("name", "").equals(one.optString("name", ""))
                                && String.valueOf(t.optJSONArray("phrases"))
                                        .equals(String.valueOf(one.optJSONArray("phrases"))));
                    if (same) return "already:" + titles.length();
                }
                titles.put(one);
                JSONObject payload = new JSONObject();
                payload.put("titles", titles);
                // 一级/二级备注颜色随新快照带入，合并后悬浮窗备注颜色不丢（0.0.101）
                JSONObject incoming = new JSONObject(json);
                payload.put("remark1Color", incoming.optString("remark1Color", ""));
                payload.put("remark2Color", incoming.optString("remark2Color", ""));
                String merged = payload.toString();
                Intent intent = new Intent(MainActivity.this, FloatingService.class);
                intent.setAction(FloatingService.ACTION_SHOW);
                intent.putExtra(FloatingService.EXTRA_JSON, merged);
                runOnUiThread(() -> {
                    try {
                        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
                        else startService(intent);
                    } catch (Exception ignored) {}
                });
                return "ok:" + titles.length();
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
                suppressRelock = true;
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
         * 备份加密导出：AES-GCM + PBKDF2-HMAC-SHA256（210000 次迭代，随机盐/IV），
         * 返回信封 JSON 字符串（与 JS WebCrypto 兜底同格式，可互相解密）；失败返回 null。
         * 密码只在本机参与加解密，不保存、不外传；忘了密码无法恢复。
         */
        @JavascriptInterface
        public String encryptBackup(String plain, String password) {
            try {
                if (plain == null || password == null || password.isEmpty()) return null;
                java.security.SecureRandom rnd = new java.security.SecureRandom();
                byte[] salt = new byte[16]; rnd.nextBytes(salt);
                byte[] iv = new byte[12]; rnd.nextBytes(iv);
                javax.crypto.SecretKey key = deriveBackupKey(password, salt, 210000);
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
                env.put("iterations", 210000);
                env.put("salt", Base64.encodeToString(salt, Base64.NO_WRAP));
                env.put("iv", Base64.encodeToString(iv, Base64.NO_WRAP));
                env.put("cipher", Base64.encodeToString(cipherBytes, Base64.NO_WRAP));
                return env.toString();
            } catch (Exception e) {
                return null;
            }
        }

        /** 导入加密备份解密：密码不对或文件损坏返回 null，JS 提示重试。 */
        @JavascriptInterface
        public String decryptBackup(String envelopeJson, String password) {
            try {
                if (envelopeJson == null || password == null || password.isEmpty()) return null;
                JSONObject env = new JSONObject(envelopeJson);
                int iterations = env.optInt("iterations", env.optInt("kdfIterations", 210000));
                if (iterations < 10000 || iterations > 1000000) return null;
                byte[] salt = Base64.decode(env.getString("salt"), Base64.DEFAULT);
                byte[] iv = Base64.decode(env.has("iv") ? env.getString("iv") : env.getString("nonce"), Base64.DEFAULT);
                String cipherText = env.has("cipher") ? env.getString("cipher")
                        : env.has("ciphertext") ? env.getString("ciphertext")
                        : env.getString("encryptedData");
                byte[] cipherBytes = Base64.decode(cipherText, Base64.DEFAULT);
                javax.crypto.SecretKey key = deriveBackupKey(password, salt, iterations);
                javax.crypto.Cipher cipher =
                        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key,
                        new javax.crypto.spec.GCMParameterSpec(128, iv));
                return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return null;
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

        /**
         * 自动检测更新：查 GitHub Releases 最新版（公开仓库，免登录）。
         * 结果经 window.__onUpdateCheck(json) 回调 JS：成功含 tag、说明、
         * APK 下载地址；失败含 error（http_403 限流/no_apk/network），
         * 自动检测时 JS 静默，手动检查时 JS 明确提示原因。请求不走缓存。
         * 是否比当前新由 JS 按 versionCode 标记/发布顺序判断。
         */
        @JavascriptInterface
        public void checkUpdate() {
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
                        JSONArray assets = rel.optJSONArray("assets");
                        if (assets != null) {
                            // 优先新资产名「快捷短语.apk」（中文命名、不带版本号），
                            // 兼容旧资产名 super-copy-版本号.apk 等任意 .apk。
                            for (int pass = 0; pass < 2 && apkUrl.isEmpty(); pass++) {
                                for (int i = 0; i < assets.length(); i++) {
                                    JSONObject a = assets.optJSONObject(i);
                                    if (a == null) continue;
                                    String name = a.optString("name", "");
                                    boolean isApk = name.toLowerCase().endsWith(".apk");
                                    if (isApk && (pass == 1 || name.equals("快捷短语.apk"))) {
                                        apkName = name;
                                        apkUrl = a.optString("browser_download_url", "");
                                        break;
                                    }
                                }
                            }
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
            try {
                URL url = new URL(apkUrl == null ? "" : apkUrl);
                String host = url.getHost() == null ? "" : url.getHost();
                boolean hostOk = host.equals("github.com")
                        || host.equals("objects.githubusercontent.com")
                        || host.equals("release-assets.githubusercontent.com");
                if (!"https".equals(url.getProtocol()) || !hostOk) return false;
                String name = apkName == null ? "" : apkName.replaceAll("[^A-Za-z0-9._\\u4e00-\\u9fff-]", "_");
                if (!name.toLowerCase().endsWith(".apk") || name.length() < 5) {
                    name = "quick-phrases-update.apk";
                }
                final String fileName = name;
                new Thread(() -> downloadAndInstall(url, fileName)).start();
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

        /** 指定更新包是否已下载到 cacheDir/updates/（弹窗重开时据此显示立即安装）。 */
        @JavascriptInterface
        public boolean hasDownloadedUpdate(String apkName) {
            try {
                File file = updateFile(apkName);
                return file != null && file.isFile() && file.length() > 0;
            } catch (Exception e) {
                return false;
            }
        }

        /**
         * 安装已下载好的更新包：开启安装权限返回后 JS 调用，直接弹系统安装确认。
         * 未授权或包不存在返回 false，JS 据此切回「去开启安装权限/自动下载更新」按钮，
         * 不会停在没有安装按钮的状态。
         */
        @JavascriptInterface
        public boolean installDownloadedUpdate(String apkName) {
            try {
                if (!canInstallPackages()) return false;
                File file = updateFile(apkName);
                if (file == null || !file.isFile() || file.length() == 0) return false;
                return launchUpdateInstaller(file);
            } catch (Exception e) {
                return false;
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

        private void downloadAndInstall(URL url, String fileName) {
            HttpURLConnection conn = null;
            try {
                File dir = new File(getCacheDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("mkdirs");
                File file = new File(dir, fileName);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "quick-phrases-android");
                if (conn.getResponseCode() != 200) throw new Exception("http");
                long total = conn.getContentLengthLong();
                long done = 0;
                int lastPct = -1;
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(file)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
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
                if (file.length() == 0) throw new Exception("empty");
                if (!canInstallPackages()) {
                    // 包已下载好留在 cacheDir/updates/，开启权限返回后 JS 直接安装它
                    notifyUpdateDownloaded(false, "need_install_permission");
                    return;
                }
                if (launchUpdateInstaller(file)) {
                    notifyUpdateDownloaded(true, "");
                } else {
                    notifyUpdateDownloaded(false, "install_failed");
                }
            } catch (Exception e) {
                notifyUpdateDownloaded(false, "download_failed");
            } finally {
                if (conn != null) conn.disconnect();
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

        /** 弹系统安装确认；成功拉起返回 true。 */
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
                runOnUiThread(() -> {
                    // 先关悬浮窗、停服务，再拉起系统安装程序；
                    // 安装程序一打开就清掉本 App 的最近任务并强退后台，
                    // 装完不残留旧任务。进程稍晚结束，留时间让安装器
                    // 打开更新包；之后再读包时系统会按临时授权重新拉起
                    // UpdateFileProvider，不影响安装。
                    exiting = true;
                    try {
                        if (biometricCancel != null) biometricCancel.cancel();
                    } catch (Exception ignored) {}
                    try {
                        stopService(new Intent(MainActivity.this, FloatingService.class));
                stopService(new Intent(MainActivity.this, RouteNavService.class));
                        stopService(new Intent(MainActivity.this, RouteNavService.class));
                    } catch (Exception ignored) {}
                    try {
                        startActivity(intent);
                    } catch (Exception ignored) {
                        exiting = false;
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
                });
                return true;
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

        private javax.crypto.SecretKey deriveBackupKey(String password, byte[] salt, int iterations)
                throws Exception {
            javax.crypto.SecretKeyFactory factory =
                    javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            java.security.spec.KeySpec spec = new javax.crypto.spec.PBEKeySpec(
                    password.toCharArray(), salt, iterations, 256);
            return new javax.crypto.spec.SecretKeySpec(
                    factory.generateSecret(spec).getEncoded(), "AES");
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

    private void notifyCurrentLocation(Double lat, Double lng, Double acc) {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript("window.__onCurrentLocation && window.__onCurrentLocation("
                        + (lat == null ? "null" : lat.toString()) + ","
                        + (lng == null ? "null" : lng.toString()) + ","
                        + (acc == null ? "null" : acc.toString()) + ")", null);
            }
        });
    }

    private void fetchCurrentLocation() {
        try {
            android.location.LocationManager lm =
                    (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) { notifyCurrentLocation(null, null, null); return; }
            java.util.List<String> providers = new java.util.ArrayList<>();
            if (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER))
                providers.add(android.location.LocationManager.GPS_PROVIDER);
            if (lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER))
                providers.add(android.location.LocationManager.NETWORK_PROVIDER);
            if (providers.isEmpty()) { notifyCurrentLocation(null, null, null); return; }
            android.location.Location last = null;
            for (String pr : providers) {
                try {
                    android.location.Location l = lm.getLastKnownLocation(pr);
                    if (l != null && (last == null || l.getTime() > last.getTime())) last = l;
                } catch (Exception ignored) {}
            }
            // 0.1.65 最近 5 分钟内的位置直接用，点「记录当前位置」马上能存，不干等 GPS
            if (last != null && System.currentTimeMillis() - last.getTime() < 5 * 60 * 1000L) {
                notifyCurrentLocation(last.getLatitude(), last.getLongitude(),
                        last.hasAccuracy() ? (double) last.getAccuracy() : null);
                return;
            }
            final boolean[] done = {false};
            android.location.LocationListener listener = new android.location.LocationListener() {
                @Override public void onLocationChanged(android.location.Location loc) {
                    if (done[0]) return; done[0] = true;
                    try { lm.removeUpdates(this); } catch (Exception ignored) {}
                    notifyCurrentLocation(loc.getLatitude(), loc.getLongitude(),
                            loc.hasAccuracy() ? (double) loc.getAccuracy() : null);
                }
                @Override public void onProviderDisabled(String p) {}
                @Override public void onProviderEnabled(String p) {}
                @Override public void onStatusChanged(String p, int st, android.os.Bundle ex) {}
            };
            for (String pr : providers) {
                try { lm.requestLocationUpdates(pr, 0, 0, listener, Looper.getMainLooper()); }
                catch (Exception ignored) {}
            }
            final android.location.Location lastFinal = last;
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (done[0]) return; done[0] = true;
                try { lm.removeUpdates(listener); } catch (Exception ignored) {}
                if (lastFinal != null && System.currentTimeMillis() - lastFinal.getTime() < 30 * 60 * 1000L)
                    notifyCurrentLocation(lastFinal.getLatitude(), lastFinal.getLongitude(),
                            lastFinal.hasAccuracy() ? (double) lastFinal.getAccuracy() : null);
                else notifyCurrentLocation(null, null, null);
            }, 12000);
        } catch (Exception e) {
            notifyCurrentLocation(null, null, null);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == LOCATION_PERMISSION_REQUEST) {
            boolean granted = false;
            for (int r : grantResults) if (r == PackageManager.PERMISSION_GRANTED) granted = true;
            if (granted) fetchCurrentLocation();
            else notifyCurrentLocation(null, null, null);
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
            public void onPageFinished(WebView view, String url) {
                pageLoaded = true;
                notifyFloatingAddPick();
                notifyOpenTab();
            }
        });
        setContentView(web);
        // 收集最近外部复制：App 存活/前台时监听剪贴板变化进队列（见 ClipboardRecent）。
        try {
            clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            clipboardListener = () -> ClipboardRecent.captureCurrent(MainActivity.this);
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

    @Override
    protected void onResume() {
        super.onResume();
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
