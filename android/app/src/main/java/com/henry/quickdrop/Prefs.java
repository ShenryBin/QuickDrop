package com.henry.quickdrop;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 本地轻量配置、已签收 ID 幂等缓存与最近传输记录存储。
 */
public final class Prefs {
    private static final String NAME = "quickdrop_prefs";
    private static final String KEY_SERVER_URL = "server_url";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_BG_ENABLED = "bg_enabled";
    private static final String KEY_ACKED_IDS = "acked_ids";
    private static final String KEY_HISTORY = "history";

    public static final class HistoryItem {
        public final String direction; // "收到" / "发出"
        public final String filename;
        public final String time;
        public final String uri;
        public final String mime;
        public final long sizeBytes;

        public HistoryItem(String direction, String filename, String time, String uri, String mime, long sizeBytes) {
            this.direction = direction;
            this.filename = filename;
            this.time = time;
            this.uri = uri;
            this.mime = mime;
            this.sizeBytes = sizeBytes;
        }
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static String getServerUrl(Context ctx) {
        String saved = sp(ctx).getString(KEY_SERVER_URL, "").trim();
        return saved.isEmpty() ? BuildConfig.DEFAULT_SERVER_URL : saved;
    }

    public static String getToken(Context ctx) {
        String saved = sp(ctx).getString(KEY_TOKEN, "").trim();
        return saved.isEmpty() ? BuildConfig.DEFAULT_TOKEN : saved;
    }

    public static void saveConnection(Context ctx, String serverUrl, String token) {
        sp(ctx).edit()
                .putString(KEY_SERVER_URL, serverUrl.trim())
                .putString(KEY_TOKEN, token.trim())
                .apply();
    }

    public static boolean isBackgroundEnabled(Context ctx) {
        return sp(ctx).getBoolean(KEY_BG_ENABLED, true);
    }

    public static void setBackgroundEnabled(Context ctx, boolean enabled) {
        sp(ctx).edit().putBoolean(KEY_BG_ENABLED, enabled).apply();
    }

    public static synchronized boolean isAcked(Context ctx, String id) {
        Set<String> set = sp(ctx).getStringSet(KEY_ACKED_IDS, null);
        return set != null && set.contains(id);
    }

    public static synchronized void markAcked(Context ctx, String id) {
        Set<String> existing = sp(ctx).getStringSet(KEY_ACKED_IDS, null);
        LinkedHashSet<String> next = new LinkedHashSet<>();
        if (existing != null) {
            next.addAll(existing);
        }
        next.add(id);
        while (next.size() > 300) {
            String first = next.iterator().next();
            next.remove(first);
        }
        sp(ctx).edit().putStringSet(KEY_ACKED_IDS, next).apply();
    }

    public static synchronized void addHistory(Context ctx, String direction, String filename, String uri, String mime, long sizeBytes) {
        String now = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date());
        List<HistoryItem> list = getHistory(ctx);
        list.add(0, new HistoryItem(direction, filename, now, uri == null ? "" : uri, mime == null ? "" : mime, sizeBytes));
        if (list.size() > 20) {
            list = list.subList(0, 20);
        }
        JSONArray arr = new JSONArray();
        try {
            for (HistoryItem it : list) {
                JSONObject o = new JSONObject();
                o.put("d", it.direction);
                o.put("f", it.filename);
                o.put("t", it.time);
                o.put("u", it.uri);
                o.put("m", it.mime);
                o.put("s", it.sizeBytes);
                arr.put(o);
            }
        } catch (Exception ignored) {
        }
        sp(ctx).edit().putString(KEY_HISTORY, arr.toString()).apply();
    }

    public static synchronized void clearHistory(Context ctx) {
        sp(ctx).edit().putString(KEY_HISTORY, "[]").apply();
    }

    public static synchronized List<HistoryItem> getHistory(Context ctx) {
        List<HistoryItem> result = new ArrayList<>();
        String raw = sp(ctx).getString(KEY_HISTORY, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                result.add(new HistoryItem(
                        o.optString("d", ""),
                        o.optString("f", ""),
                        o.optString("t", ""),
                        o.optString("u", ""),
                        o.optString("m", ""),
                        o.optLong("s", 0L)
                ));
            }
        } catch (Exception ignored) {
        }
        return result;
    }
}
