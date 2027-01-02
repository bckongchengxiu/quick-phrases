package com.supercopy.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * 高德/百度地图选点独立页（隐私隔离）。
 *
 * 地图脚本只在这个 WebView 里运行：不注入原生桥（没有 Android 对象）、
 * 不开 DOM 存储/数据库，碰不到主页面 localStorage 里的标题、便签、
 * 坐标、地图 Key 和备份数据。只通过 Intent 拿到地图种类、用户自己的
 * Key、中心坐标和搜索词；选点结果经 qppick:// 跳转拦截后以
 * Activity result 返回主页面，主页面再校验经纬度。
 */
public class MapPickerActivity extends Activity {
    public static final String EXTRA_KIND = "kind";
    public static final String EXTRA_KEY = "key";
    public static final String EXTRA_SEC = "sec";
    public static final String EXTRA_LAT = "lat";
    public static final String EXTRA_LNG = "lng";
    public static final String EXTRA_HAS_CENTER = "has_center";
    public static final String EXTRA_KW = "kw";
    public static final String EXTRA_RESULT = "result";

    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        String kind = in == null ? "amap" : in.getStringExtra(EXTRA_KIND);
        if (!"baidu".equals(kind)) kind = "amap";
        String key = in == null ? "" : in.getStringExtra(EXTRA_KEY);
        String sec = in == null ? "" : in.getStringExtra(EXTRA_SEC);
        boolean has = in != null && in.getBooleanExtra(EXTRA_HAS_CENTER, false);
        double lat = in == null ? 0 : in.getDoubleExtra(EXTRA_LAT, 0);
        double lng = in == null ? 0 : in.getDoubleExtra(EXTRA_LNG, 0);
        String kw = in == null ? "" : in.getStringExtra(EXTRA_KW);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        // 不开 DOM 存储/数据库：地图脚本读不到主页面 localStorage
        s.setDomStorageEnabled(false);
        s.setDatabaseEnabled(false);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        // 沙箱收紧：远程地图脚本只能在这一页里跑，不能开窗、不能定位、
        // 不能存表单、不能混排 http 内容；SSL 错误走默认取消（不 override 放行）
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setGeolocationEnabled(false);
        s.setSaveFormData(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSafeBrowsingEnabled(true);
        s.setTextZoom(100);
        // 不调用 addJavascriptInterface：这个页面没有原生桥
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

            private boolean handleNavigation(String url) {
                if (url == null) return true;
                Uri uri = Uri.parse(url);
                // 只放行选点页本身（精确路径，不认前缀伪装），其余一律拦
                if ("file".equals(uri.getScheme())
                        && "/android_asset/map_picker.html".equals(uri.getPath())) {
                    return false;
                }
                if ("qppick".equals(uri.getScheme())
                        && "result".equals(uri.getHost())) {
                    String d = uri.getQueryParameter("d");
                    if (d != null && d.length() > 10000) d = null; // 结果只含经纬度/名称，超长丢弃
                    if (d == null || d.isEmpty() || "null".equals(d)) {
                        setResult(RESULT_CANCELED);
                    } else {
                        Intent out = new Intent();
                        out.putExtra(EXTRA_RESULT, d);
                        setResult(RESULT_OK, out);
                    }
                    finish();
                    return true;
                }
                // 地图脚本的外链一律不跳出选点页
                return true;
            }
        });
        setContentView(web);
        String url = "file:///android_asset/map_picker.html?kind=" + Uri.encode(kind)
                + "&key=" + Uri.encode(key == null ? "" : key)
                + "&sec=" + Uri.encode(sec == null ? "" : sec)
                + "&has=" + (has ? "1" : "0")
                + "&lat=" + lat + "&lng=" + lng
                + "&kw=" + Uri.encode(kw == null ? "" : kw);
        web.loadUrl(url);
    }

    @Override
    public void onBackPressed() {
        setResult(RESULT_CANCELED);
        finish();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            try {
                web.stopLoading();
                web.clearHistory();
                web.clearCache(true);
                web.loadUrl("about:blank");
            } catch (Exception ignored) {}
            try { web.destroy(); } catch (Exception ignored) {}
            web = null;
        }
        super.onDestroy();
    }
}
