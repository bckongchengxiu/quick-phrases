package com.supercopy.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 路线打包导航（0.1.95）：前台定位服务按顺序盯已保存坐标。
 * 地图 App 在前台时网页会暂停，所以到点判断和自动切下一站必须放原生服务。
 * 坐标统一 GCJ-02；原生定位 WGS-84 先转 GCJ-02 再算距离，百度导航再转 BD-09。
 */
public class RouteNavService extends Service implements LocationListener {
    public static final String ACTION_START = "com.supercopy.app.ROUTE_NAV_START";
    public static final String ACTION_STOP = "com.supercopy.app.ROUTE_NAV_STOP";
    public static final String ACTION_SKIP = "com.supercopy.app.ROUTE_NAV_SKIP";
    public static final String ACTION_OPEN_CURRENT = "com.supercopy.app.ROUTE_NAV_OPEN_CURRENT";
    public static final String EXTRA_JSON = "route_nav_json";

    private static final String PREFS = "route_nav";
    private static final String CHANNEL_ID = "route_navigation";
    private static final int NOTIF_ID = 4702;
    private static final int DONE_NOTIF_ID = 4703;
    private static final int ARRIVAL_NOTIF_ID = 4704;
    private static final String ARRIVAL_CHANNEL_ID = "route_arrival";

    private static volatile boolean running = false;

    public static boolean isRunning() {
        return running;
    }

    public static String statusJson(Context ctx) {
        try {
            SharedPreferences p = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
            JSONObject o = new JSONObject();
            o.put("running", running && p.getBoolean("running", false));
            o.put("routeId", p.getString("routeId", ""));
            o.put("name", p.getString("name", ""));
            o.put("index", p.getInt("index", 0));
            o.put("total", p.getInt("total", 0));
            o.put("currentName", p.getString("currentName", ""));
            o.put("nextName", p.getString("nextName", ""));
            o.put("appKey", p.getString("appKey", ""));
            o.put("threshold", p.getInt("threshold", 500));
            if (p.contains("distance")) o.put("distance", p.getFloat("distance", -1f));
            if (p.contains("accuracy")) o.put("accuracy", p.getFloat("accuracy", -1f));
            try {
                // 已结束路线的点位快照不对外暴露（旧版本残留的 payload 也一样）
                String payloadJson = (running && p.getBoolean("running", false))
                        ? p.getString("payload", "") : "";
                if (payloadJson != null && !payloadJson.isEmpty()) {
                    JSONArray pts = new JSONObject(payloadJson).optJSONArray("points");
                    o.put("points", pts == null ? new JSONArray() : pts);
                } else {
                    o.put("points", new JSONArray());
                }
            } catch (Exception ignored) {
                o.put("points", new JSONArray());
            }
            o.put("status", p.getString("status", ""));
            o.put("message", p.getString("message", ""));
            o.put("updatedAt", p.getLong("updatedAt", 0));
            return o.toString();
        } catch (Exception e) {
            return "{\"running\":false}";
        }
    }

    private JSONObject payload;
    private JSONArray points = new JSONArray();
    private int index = 0;
    private int threshold = 500;
    private String appKey = "";
    private LocationManager locationManager;
    private int insideFixes = 0;
    private double minDistance = Double.MAX_VALUE;
    private long targetStartedAt = 0;
    private long targetStartedElapsedNanos = 0;
    private long lastAcceptedElapsedNanos = 0;
    private long lastAdvanceAt = 0;
    private boolean advancing = false;
    /** 已过点误判防护：接近与远离都要多次定位确认，单次 GPS 跳点不跳站。 */
    private int nearFixes = 0;
    private int passedFixes = 0;
    private long passedSinceElapsedNanos = 0;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? "" : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            finishRoute("stopped", "路线导航已停止", false);
            return START_NOT_STICKY;
        }
        if (ACTION_SKIP.equals(action)) {
            if (!restoreIfNeeded()) {
                cancelRouteNotification();
                stopSelf();
                return START_NOT_STICKY;
            }
            running = true;
            startForegroundCompat("正在跳过当前点位…");
            startLocationUpdates();
            advance(true);
            return START_STICKY;
        }
        if (ACTION_OPEN_CURRENT.equals(action)) {
            if (!restoreIfNeeded()) {
                cancelRouteNotification();
                stopSelf();
                return START_NOT_STICKY;
            }
            running = true;
            startForegroundCompat(currentStatusText());
            startLocationUpdates();
            launchCurrentNavigation();
            return START_STICKY;
        }

        String json = intent == null ? null : intent.getStringExtra(EXTRA_JSON);
        if (json != null && !json.isEmpty()) {
            try {
                payload = new JSONObject(json);
                points = payload.optJSONArray("points");
                if (points == null) points = new JSONArray();
                index = Math.max(0, Math.min(payload.optInt("index", 0),
                        Math.max(0, points.length() - 1)));
                threshold = clampThreshold(payload.optInt("threshold", 500));
                appKey = payload.optString("appKey", "");
            } catch (Exception e) {
                payload = null;
                points = new JSONArray();
            }
            if (points.length() == 0) {
                saveStatus("error", "路线里没有可导航的点位", -1, -1);
                stopSelf();
                return START_NOT_STICKY;
            }
            resetTargetWatch();
            running = true;
            persistState("running", "正在前往第 " + (index + 1) + " 个点位");
            startForegroundCompat(currentStatusText());
            if (!startLocationUpdates()) {
                finishRoute("error", "没有定位权限，路线导航没有开始", false);
                return START_NOT_STICKY;
            }
            if (!anyProviderEnabled()) {
                // 系统定位开关关着不是没权限：路线保持运行等打开定位，不终止、不误报
                saveStatus("running", "系统定位已关闭，打开定位后继续自动切换", -1, -1);
                updateNotification("系统定位已关闭，打开定位后继续自动切换");
                Toast.makeText(this, "系统定位已关闭，打开定位后路线继续自动切换",
                        Toast.LENGTH_LONG).show();
            }
            if (!launchCurrentNavigation()) {
                saveStatus("error", "打开地图导航失败，请确认所选地图能正常打开", -1, -1);
                updateNotification("打开地图失败，点通知重试当前点位");
                Toast.makeText(this, "打开地图导航失败，请确认所选地图能正常打开",
                        Toast.LENGTH_LONG).show();
            }
            return START_STICKY;
        }

        // START_STICKY 被系统重启时恢复未完成路线，继续盯当前点位，不重复打开地图。
        if (restoreIfNeeded()) {
            running = true;
            startForegroundCompat(currentStatusText());
            if (!startLocationUpdates()) {
                finishRoute("error", "定位权限已关闭，路线导航已停止", false);
                return START_NOT_STICKY;
            }
            if (!anyProviderEnabled()) {
                saveStatus("running", "系统定位已关闭，打开定位后继续自动切换", -1, -1);
                updateNotification("系统定位已关闭，打开定位后继续自动切换");
            }
            return START_STICKY;
        }
        stopSelf();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        stopLocationUpdates();
        super.onDestroy();
    }

    private boolean restoreIfNeeded() {
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            // 已结束/已停止的路线不靠内存里残留的 payload 复活：旧通知的跳过/打开动作晚到也无效
            if (!p.getBoolean("running", false)) return false;
            if (payload != null && points.length() > 0) return true;
            String json = p.getString("payload", "");
            if (json == null || json.isEmpty()) return false;
            payload = new JSONObject(json);
            points = payload.optJSONArray("points");
            if (points == null) points = new JSONArray();
            index = p.getInt("index", payload.optInt("index", 0));
            threshold = clampThreshold(payload.optInt("threshold", 500));
            appKey = payload.optString("appKey", "");
            if (points.length() == 0 || index < 0 || index >= points.length()) return false;
            resetTargetWatch();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private int clampThreshold(int v) {
        // 到达距离选项 200/500/1000/2000；旧 1500 迁移到 1000
        if (v <= 200) return 200;
        if (v <= 500) return 500;
        if (v <= 1000) return 1000;
        if (v == 1500) return 1000;
        return 2000;
    }

    private void resetTargetWatch() {
        insideFixes = 0;
        minDistance = Double.MAX_VALUE;
        targetStartedAt = System.currentTimeMillis();
        targetStartedElapsedNanos = SystemClock.elapsedRealtimeNanos();
        lastAcceptedElapsedNanos = 0;
        advancing = false;
        nearFixes = 0;
        passedFixes = 0;
        passedSinceElapsedNanos = 0;
        // 新路线/恢复路线不继承上一条的 8 秒防重复计时；
        // advance() 切站时在本方法之后重新写入 lastAdvanceAt，防重复仍生效。
        lastAdvanceAt = 0;
    }

    // 0.1.161 路线只用新定位判断到点：定位必须在本目标开始后产生、年龄不超过 15 秒，
    // 且比上一条已采用定位更新。缓存旧定位、迟到回调和重复定位都不算，不提前切换。
    private boolean isFreshLocation(Location loc) {
        if (loc == null) return false;
        long elapsed = loc.getElapsedRealtimeNanos();
        if (elapsed <= 0 || elapsed <= targetStartedElapsedNanos) return false;
        if (elapsed <= lastAcceptedElapsedNanos) return false;
        long ageNanos = SystemClock.elapsedRealtimeNanos() - elapsed;
        return ageNanos >= 0 && ageNanos <= 15_000_000_000L;
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean startLocationUpdates() {
        if (!hasLocationPermission()) return false;
        try {
            locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (locationManager == null) return false;
            stopLocationUpdates();
            boolean any = false;
            String[] providers = {
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER
            };
            for (String provider : providers) {
                try {
                    // 系统定位关着也先注册：打开定位后 onProviderEnabled/新定位会自己来，
                    // 不把「定位开关关」误判成「没权限」终止路线。
                    locationManager.requestLocationUpdates(
                            provider, 2000L, 5f, this, Looper.getMainLooper());
                    any = true;
                } catch (Exception ignored) {}
            }
            return any;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean anyProviderEnabled() {
        try {
            LocationManager lm = locationManager != null ? locationManager
                    : (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            return lm != null
                    && (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
        } catch (Exception e) {
            return false;
        }
    }

    private void stopLocationUpdates() {
        try {
            if (locationManager != null) locationManager.removeUpdates(this);
        } catch (Exception ignored) {}
    }

    @Override
    public void onLocationChanged(Location loc) {
        if (!running || advancing || loc == null || index >= points.length()) return;
        if (!isFreshLocation(loc)) return;
        lastAcceptedElapsedNanos = loc.getElapsedRealtimeNanos();
        JSONObject point = points.optJSONObject(index);
        if (point == null) return;
        double[] gcj = wgsToGcj(loc.getLatitude(), loc.getLongitude());
        double distance = haversineMeters(gcj[0], gcj[1],
                point.optDouble("lat"), point.optDouble("lng"));
        float accuracy = loc.hasAccuracy() ? loc.getAccuracy() : 9999f;
        // 精度须明显小于到达距离（不超过 1/3）才算数：2000 米档不接受 2000 米精度，
        // 低精度定位不更新最近距离、不触发到点和已过该点。
        boolean usableAccuracy = accuracy <= threshold / 3f;
        if (usableAccuracy) minDistance = Math.min(minDistance, distance);
        saveStatus("running", currentStatusText(), (float) distance, accuracy);
        updateNotification(currentStatusText() + " · 距离约 " + Math.round(distance) + " 米");

        long now = System.currentTimeMillis();
        if (now - lastAdvanceAt < 8000L) return;

        if (distance <= threshold && usableAccuracy) {
            insideFixes++;
            boolean strongFix = accuracy <= 60f && distance <= threshold * 0.75;
            if (strongFix || insideFixes >= 2) {
                advance(false);
                return;
            }
        } else {
            insideFixes = 0;
        }

        // GPS 跳点导致没采到圈内位置时：已经很接近、随后明显远离，视为已过该点。
        // 接近上限只比到达距离多 300 米封顶：2000 米档不再接近到约 3 公里就判已过点。
        // 误判防护：接近至少 2 次定位确认，远离至少 2 次且跨度 4 秒以上，
        // 单次跳近再跳远、或临时绕行一下，都不跳站。
        if (usableAccuracy && distance <= threshold + 300) nearFixes++;
        boolean passedCandidate = usableAccuracy
                && now - targetStartedAt > 30000L
                && nearFixes >= 2
                && minDistance <= threshold + 300
                && distance >= minDistance + 180
                && distance > threshold + 100;
        if (passedCandidate) {
            long elapsed = loc.getElapsedRealtimeNanos();
            if (passedFixes == 0) passedSinceElapsedNanos = elapsed;
            passedFixes++;
            if (passedFixes >= 2
                    && elapsed - passedSinceElapsedNanos >= 4_000_000_000L) {
                advance(false);
            }
        } else if (distance <= threshold + 300) {
            passedFixes = 0;
            passedSinceElapsedNanos = 0;
        }
    }

    @Override public void onProviderDisabled(String provider) {
        if (!anyProviderEnabled()) {
            saveStatus("running", "系统定位已关闭，打开定位后继续自动切换", -1, -1);
            updateNotification("系统定位已关闭，打开定位后继续自动切换");
        }
    }

    @Override public void onProviderEnabled(String provider) {
        saveStatus("running", currentStatusText(), -1, -1);
        updateNotification(currentStatusText());
    }

    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}

    private void advance(boolean skipped) {
        if (advancing || points.length() == 0) return;
        advancing = true;
        lastAdvanceAt = System.currentTimeMillis();
        String arrivedName = currentPointName();
        if (index >= points.length() - 1) {
            vibrate(350);
            finishRoute("completed",
                    skipped ? "已跳过最后一个点位，路线结束" : "已到达最后一个点位「" + arrivedName + "」，路线结束",
                    true);
            return;
        }
        index++;
        resetTargetWatch();
        lastAdvanceAt = System.currentTimeMillis();
        persistState("running", currentStatusText());
        vibrate(220);
        String msg = (skipped ? "已跳过「" : "快到「") + arrivedName
                + "」，自动切换到第 " + (index + 1) + " 个点位「" + currentPointName() + "」";
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        updateNotification(currentStatusText());
        showArrivalNotification(msg); // 0.1.169 到点先通知，再切下一站；系统拦住时点通知继续
        if (!launchCurrentNavigation()) {
            saveStatus("error", "自动切换时打开地图失败，点通知重试当前点位", -1, -1);
            updateNotification("打开地图失败，点通知重试第 " + (index + 1) + " 个点位");
        }
        advancing = false;
    }

    private void finishRoute(String status, String message, boolean notifyDone) {
        running = false;
        advancing = false;
        stopLocationUpdates();
        // 先清内存再写终态：点位快照（payload/当前/下一点名称坐标）不留在 prefs 里，
        // 只保留状态、提示和结束时间给页面复查。
        payload = null;
        points = new JSONArray();
        index = 0;
        saveStatus(status, message, -1, -1);
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean("running", false)
                    .remove("payload").remove("routeId").remove("name")
                    .remove("currentName").remove("nextName")
                    .remove("distance").remove("accuracy")
                    .putInt("index", 0).putInt("total", 0)
                    .apply();
        } catch (Exception ignored) {}
        if (notifyDone) showDoneNotification(message);
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {}
        cancelRouteNotification();
        stopSelf();
    }

    private void cancelRouteNotification() {
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
    }

    private JSONObject currentPoint() {
        return index >= 0 && index < points.length() ? points.optJSONObject(index) : null;
    }

    private String currentPointName() {
        JSONObject p = currentPoint();
        String name = p == null ? "" : p.optString("name", "");
        return name == null || name.trim().isEmpty() ? "自定义位置" : name.trim();
    }

    private String nextPointName() {
        if (index + 1 >= points.length()) return "";
        JSONObject p = points.optJSONObject(index + 1);
        String name = p == null ? "" : p.optString("name", "");
        return name == null || name.trim().isEmpty() ? "自定义位置" : name.trim();
    }

    private String routeName() {
        String name = payload == null ? "" : payload.optString("name", "");
        return name == null || name.trim().isEmpty() ? "路线导航" : name.trim();
    }

    private String currentStatusText() {
        if (points.length() == 0) return "路线导航";
        return routeName() + " · 第 " + (index + 1) + "/" + points.length()
                + " 站「" + currentPointName() + "」";
    }

    private void persistState(String status, String message) {
        saveStatus(status, message, -1, -1);
    }

    private void saveStatus(String status, String message, float distance, float accuracy) {
        try {
            SharedPreferences.Editor e = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
            e.putBoolean("running", running);
            if (payload != null) {
                e.putString("payload", payload.toString());
                e.putString("routeId", payload.optString("routeId", ""));
                e.putString("name", routeName());
            }
            e.putInt("index", index);
            e.putInt("total", points.length());
            e.putString("currentName", currentPointName());
            e.putString("nextName", nextPointName());
            e.putString("appKey", appKey == null ? "" : appKey);
            e.putInt("threshold", threshold);
            // 切换点位/新开始/结束时没有当前距离：清掉上一个点的旧距离，不让页面显示旧值
            if (distance >= 0) e.putFloat("distance", distance);
            else e.remove("distance");
            if (accuracy >= 0) e.putFloat("accuracy", accuracy);
            else e.remove("accuracy");
            e.putString("status", status == null ? "" : status);
            e.putString("message", message == null ? "" : message);
            e.putLong("updatedAt", System.currentTimeMillis());
            e.apply();
        } catch (Exception ignored) {}
    }

    private void startForegroundCompat(String text) {
        ensureChannel();
        Notification notif = buildNotification(text);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Exception e) {
            try { startForeground(NOTIF_ID, notif); } catch (Exception ignored) {}
        }
    }

    private void updateNotification(String text) {
        if (!running) return;
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
        } catch (Exception ignored) {}
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "快捷短语路线导航", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("按顺序导航多个点位，快到当前点位时自动切换下一站");
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Intent openRoute = new Intent(this, MainActivity.class);
        openRoute.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        openRoute.putExtra("open_tab", "routes");
        PendingIntent openPi = PendingIntent.getActivity(this, 11, openRoute,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent openCurrent = new Intent(this, RouteNavService.class)
                .setAction(ACTION_OPEN_CURRENT);
        PendingIntent currentPi = PendingIntent.getService(this, 12, openCurrent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent skip = new Intent(this, RouteNavService.class).setAction(ACTION_SKIP);
        PendingIntent skipPi = PendingIntent.getService(this, 13, skip,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, RouteNavService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 14, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle("路线导航进行中")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text
                        + "。快到当前点位会自动切换下一站，不用手动切换。"))
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_menu_directions, "打开当前导航", currentPi)
                .addAction(android.R.drawable.ic_media_next, "跳过此点", skipPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    /** 到点通知：高优先级单独通道，点通知或「打开当前导航」继续下一站。 */
    private void showArrivalNotification(String message) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = (NotificationManager)
                        getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    NotificationChannel ch = new NotificationChannel(
                            ARRIVAL_CHANNEL_ID, "快捷短语路线到点",
                            NotificationManager.IMPORTANCE_HIGH);
                    ch.setDescription("路线快到当前点位时提醒并切换下一站");
                    nm.createNotificationChannel(ch);
                }
            }
            Intent openCurrent = new Intent(this, RouteNavService.class)
                    .setAction(ACTION_OPEN_CURRENT);
            PendingIntent currentPi = PendingIntent.getService(this, 16, openCurrent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, ARRIVAL_CHANNEL_ID)
                    : new Notification.Builder(this);
            Notification notif = b.setSmallIcon(android.R.drawable.ic_dialog_map)
                    .setContentTitle("路线到点，切换下一站")
                    .setContentText(message)
                    .setStyle(new Notification.BigTextStyle().bigText(message
                            + "。如果地图没自动打开，点这条通知继续。"))
                    .setContentIntent(currentPi)
                    .addAction(android.R.drawable.ic_menu_directions,
                            "打开当前导航", currentPi)
                    .setAutoCancel(true)
                    .build();
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(ARRIVAL_NOTIF_ID, notif);
        } catch (Exception ignored) {}
    }

    private void showDoneNotification(String message) {
        try {
            ensureChannel();
            Intent openRoute = new Intent(this, MainActivity.class);
            openRoute.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            openRoute.putExtra("open_tab", "routes");
            PendingIntent openPi = PendingIntent.getActivity(this, 15, openRoute,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            Notification notif = b.setSmallIcon(android.R.drawable.ic_dialog_map)
                    .setContentTitle("路线导航完成")
                    .setContentText(message)
                    .setStyle(new Notification.BigTextStyle().bigText(message))
                    .setContentIntent(openPi)
                    .setAutoCancel(true)
                    .build();
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(DONE_NOTIF_ID, notif);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {}
    }

    private boolean launchCurrentNavigation() {
        JSONObject p = currentPoint();
        if (p == null) return false;
        double lat = p.optDouble("lat");
        double lng = p.optDouble("lng");
        String name = currentPointName();
        String encName = Uri.encode(name);
        String key = appKey == null ? "" : appKey;
        String url;
        String pkg = null;
        if ("tencent".equals(key)) {
            url = "qqmap://map/routeplan?type=drive&to=" + encName
                    + "&tocoord=" + lat + "," + lng
                    + "&referer=" + Uri.encode("快捷短语");
            pkg = "com.tencent.map";
        } else if ("amap".equals(key)) {
            url = "androidamap://route/plan/?sourceApplication=" + Uri.encode("快捷短语")
                    + "&dlat=" + lat + "&dlon=" + lng + "&dname=" + encName + "&dev=0&t=0";
            pkg = "com.autonavi.minimap";
        } else if ("baidu".equals(key)) {
            double[] bd = gcjToBd(lat, lng);
            url = "baidumap://map/direction?destination=name:" + encName
                    + "|latlng:" + bd[0] + "," + bd[1]
                    + "&coord_type=bd09ll&mode=driving&src=" + Uri.encode("快捷短语");
            pkg = "com.baidu.BaiduMap";
        } else {
            url = "geo:" + lat + "," + lng + "?q=" + lat + "," + lng + "(" + encName + ")";
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            if (pkg != null) intent.setPackage(pkg);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (intent.resolveActivity(getPackageManager()) == null) return false;
            if ("tencent".equals(key)) {
                Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivities(new Intent[]{launch, intent});
                    return true;
                }
            }
            startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void vibrate(long ms) {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(VibrationEffect.createOneShot(
                            ms, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    v.vibrate(ms);
                }
            }
        } catch (Exception ignored) {}
    }

    private static double haversineMeters(double lat1, double lng1,
                                          double lat2, double lng2) {
        double r = 6371000d;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    private static boolean outOfChina(double lat, double lng) {
        return lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271;
    }

    private static double transformLat(double x, double y) {
        double r = -100 + 2 * x + 3 * y + 0.2 * y * y + 0.1 * x * y
                + 0.2 * Math.sqrt(Math.abs(x));
        r += (20 * Math.sin(6 * x * Math.PI) + 20 * Math.sin(2 * x * Math.PI)) * 2 / 3;
        r += (20 * Math.sin(y * Math.PI) + 40 * Math.sin(y / 3 * Math.PI)) * 2 / 3;
        r += (160 * Math.sin(y / 12 * Math.PI) + 320 * Math.sin(y * Math.PI / 30)) * 2 / 3;
        return r;
    }

    private static double transformLng(double x, double y) {
        double r = 300 + x + 2 * y + 0.1 * x * x + 0.1 * x * y
                + 0.1 * Math.sqrt(Math.abs(x));
        r += (20 * Math.sin(6 * x * Math.PI) + 20 * Math.sin(2 * x * Math.PI)) * 2 / 3;
        r += (20 * Math.sin(x * Math.PI) + 40 * Math.sin(x / 3 * Math.PI)) * 2 / 3;
        r += (150 * Math.sin(x / 12 * Math.PI) + 300 * Math.sin(x / 30 * Math.PI)) * 2 / 3;
        return r;
    }

    private static double[] wgsToGcj(double lat, double lng) {
        if (outOfChina(lat, lng)) return new double[]{lat, lng};
        double a = 6378245d;
        double ee = 0.00669342162296594323d;
        double dLat = transformLat(lng - 105, lat - 35);
        double dLng = transformLng(lng - 105, lat - 35);
        double rad = lat / 180 * Math.PI;
        double magic = Math.sin(rad);
        magic = 1 - ee * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180) / ((a * (1 - ee)) / (magic * sqrtMagic) * Math.PI);
        dLng = (dLng * 180) / (a / sqrtMagic * Math.cos(rad) * Math.PI);
        return new double[]{lat + dLat, lng + dLng};
    }

    private static double[] gcjToBd(double lat, double lng) {
        double z = Math.sqrt(lng * lng + lat * lat)
                + 0.00002 * Math.sin(lat * Math.PI * 3000 / 180);
        double theta = Math.atan2(lat, lng)
                + 0.000003 * Math.cos(lng * Math.PI * 3000 / 180);
        return new double[]{
                z * Math.sin(theta) + 0.006,
                z * Math.cos(theta) + 0.0065
        };
    }
}
