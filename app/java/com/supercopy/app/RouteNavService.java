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
            o.put("threshold", p.getInt("threshold", 200));
            if (p.contains("distance")) o.put("distance", p.getFloat("distance", -1f));
            if (p.contains("accuracy")) o.put("accuracy", p.getFloat("accuracy", -1f));
            try {
                String payloadJson = p.getString("payload", "");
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
    private int threshold = 200;
    private String appKey = "";
    private LocationManager locationManager;
    private int insideFixes = 0;
    private double minDistance = Double.MAX_VALUE;
    private long targetStartedAt = 0;
    private long lastAdvanceAt = 0;
    private boolean advancing = false;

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
                threshold = clampThreshold(payload.optInt("threshold", 200));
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
        if (payload != null && points.length() > 0) return true;
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (!p.getBoolean("running", false)) return false;
            String json = p.getString("payload", "");
            if (json == null || json.isEmpty()) return false;
            payload = new JSONObject(json);
            points = payload.optJSONArray("points");
            if (points == null) points = new JSONArray();
            index = p.getInt("index", payload.optInt("index", 0));
            threshold = clampThreshold(payload.optInt("threshold", 200));
            appKey = payload.optString("appKey", "");
            if (points.length() == 0 || index < 0 || index >= points.length()) return false;
            resetTargetWatch();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private int clampThreshold(int v) {
        if (v <= 500) return 500;
        if (v <= 1000) return 1000;
        if (v <= 1500) return 1500;
        return 2000;
    }

    private void resetTargetWatch() {
        insideFixes = 0;
        minDistance = Double.MAX_VALUE;
        targetStartedAt = System.currentTimeMillis();
        advancing = false;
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
                    if (locationManager.isProviderEnabled(provider)) {
                        locationManager.requestLocationUpdates(
                                provider, 2000L, 5f, this, Looper.getMainLooper());
                        any = true;
                    }
                } catch (Exception ignored) {}
            }
            return any;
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
        JSONObject point = points.optJSONObject(index);
        if (point == null) return;
        double[] gcj = wgsToGcj(loc.getLatitude(), loc.getLongitude());
        double distance = haversineMeters(gcj[0], gcj[1],
                point.optDouble("lat"), point.optDouble("lng"));
        float accuracy = loc.hasAccuracy() ? loc.getAccuracy() : 999f;
        minDistance = Math.min(minDistance, distance);
        saveStatus("running", currentStatusText(), (float) distance, accuracy);
        updateNotification(currentStatusText() + " · 距离约 " + Math.round(distance) + " 米");

        long now = System.currentTimeMillis();
        if (now - lastAdvanceAt < 8000L) return;

        boolean usableAccuracy = accuracy <= Math.max(120f, threshold);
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
        if (now - targetStartedAt > 30000L
                && minDistance <= threshold * 1.5
                && distance >= minDistance + 180
                && distance > threshold) {
            advance(false);
        }
    }

    @Override public void onProviderDisabled(String provider) {
        updateNotification("定位服务已关闭，打开 GPS 后继续自动切换");
    }

    @Override public void onProviderEnabled(String provider) {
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
        if (!launchCurrentNavigation()) {
            saveStatus("error", "自动切换时打开地图失败，点通知重试当前点位", -1, -1);
            updateNotification("打开地图失败，点通知重试第 " + (index + 1) + " 个点位");
        }
        advancing = false;
    }

    private void finishRoute(String status, String message, boolean notifyDone) {
        running = false;
        stopLocationUpdates();
        saveStatus(status, message, -1, -1);
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean("running", false).apply();
        } catch (Exception ignored) {}
        if (notifyDone) showDoneNotification(message);
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {}
        stopSelf();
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
            if (distance >= 0) e.putFloat("distance", distance);
            if (accuracy >= 0) e.putFloat("accuracy", accuracy);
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
