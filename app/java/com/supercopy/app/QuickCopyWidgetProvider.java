package com.supercopy.app;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.RemoteViews;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 桌面小部件：显示收藏短语（没有收藏时显示最近复制），点一条直接复制内容。
 * 数据由 WebView 通过 JS 桥 syncWidget() 写入 SharedPreferences。
 * 含 {变量} 占位符的短语点按时打开 App 填空，不直接复制占位符原文。
 */
public class QuickCopyWidgetProvider extends AppWidgetProvider {
    public static final String PREFS = "quick_phrases_widget";
    public static final String KEY_ITEMS = "widget_items";
    private static final String ACTION_COPY = "com.supercopy.app.WIDGET_COPY";
    private static final int MAX_ITEMS = 4;

    @Override
    public void onUpdate(Context context, AppWidgetManager mgr, int[] appWidgetIds) {
        for (int id : appWidgetIds) {
            mgr.updateAppWidget(id, buildViews(context));
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (ACTION_COPY.equals(intent.getAction())) {
            String text = intent.getStringExtra("text");
            String title = intent.getStringExtra("title");
            if (text == null) text = "";
            try {
                ClipboardManager cm = (ClipboardManager)
                        context.getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("快捷短语", text));
                Toast.makeText(context,
                        "已复制" + (title == null || title.isEmpty() ? "" : "：" + title),
                        Toast.LENGTH_SHORT).show();
            } catch (Exception ignored) {}
        }
    }

    private RemoteViews buildViews(Context context) {
        String pkg = context.getPackageName();
        int layoutId = context.getResources().getIdentifier("widget_quick", "layout", pkg);
        RemoteViews views = new RemoteViews(pkg, layoutId);

        // 点标题打开 App
        int titleId = context.getResources().getIdentifier("widget_title", "id", pkg);
        Intent open = new Intent(context, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        views.setOnClickPendingIntent(titleId, PendingIntent.getActivity(
                context, 100, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));

        JSONArray items = readItems(context);
        int emptyId = context.getResources().getIdentifier("widget_empty", "id", pkg);
        views.setViewVisibility(emptyId, items.length() == 0 ? View.VISIBLE : View.GONE);

        for (int i = 0; i < MAX_ITEMS; i++) {
            int btnId = context.getResources().getIdentifier("widget_item_" + i, "id", pkg);
            if (i >= items.length()) {
                views.setViewVisibility(btnId, View.GONE);
                continue;
            }
            JSONObject item = items.optJSONObject(i);
            String title = item == null ? "" : item.optString("title", "");
            String text = item == null ? "" : item.optString("text", "");
            views.setViewVisibility(btnId, View.VISIBLE);
            views.setTextViewText(btnId, title.isEmpty() ? text : title);
            PendingIntent pi;
            if (text.contains("{") && text.contains("}")) {
                // 变量短语需要填空，打开 App 处理
                Intent openApp = new Intent(context, MainActivity.class);
                openApp.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                pi = PendingIntent.getActivity(context, 200 + i, openApp,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            } else {
                Intent copy = new Intent(context, QuickCopyWidgetProvider.class);
                copy.setAction(ACTION_COPY);
                copy.putExtra("text", text);
                copy.putExtra("title", title);
                pi = PendingIntent.getBroadcast(context, 300 + i, copy,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            }
            views.setOnClickPendingIntent(btnId, pi);
        }
        return views;
    }

    private JSONArray readItems(Context context) {
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String json = sp.getString(KEY_ITEMS, "[]");
            JSONArray arr = new JSONArray(json == null ? "[]" : json);
            if (arr.length() > MAX_ITEMS) {
                JSONArray trimmed = new JSONArray();
                for (int i = 0; i < MAX_ITEMS; i++) trimmed.put(arr.get(i));
                return trimmed;
            }
            return arr;
        } catch (Exception e) {
            return new JSONArray();
        }
    }
}
