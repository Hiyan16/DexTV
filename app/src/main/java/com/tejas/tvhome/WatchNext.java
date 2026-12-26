package com.tejas.tvhome;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.tv.TvContract;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads the TV's "Watch Next" row (Android TV's Continue Watching) from the system TV provider.
 *
 * Needs android.permission.READ_TV_LISTINGS, a runtime ("dangerous") permission that isn't in the
 * public SDK constants. Grant it from the drawer's prompt, or once over adb:
 *   adb shell pm grant com.tejas.tvhome android.permission.READ_TV_LISTINGS
 *
 * Limits: only apps that publish to the TV provider show up. Google TV's own Continue Watching
 * (Engage SDK) is kept inside Google Play services and can't be read by other apps.
 */
final class WatchNext {
    static final String PERMISSION = "android.permission.READ_TV_LISTINGS";
    private static final String POSTER_BASE = "https://tvhome.assets/wn/";
    private static final int MAX_ITEMS = 20;

    /** id -> poster URI and id -> launch intent URI, from the last read. */
    private static final Map<String, String> posters = new ConcurrentHashMap<>();
    private static final Map<String, String> intents = new ConcurrentHashMap<>();
    private static final Map<String, String> packages = new ConcurrentHashMap<>();

    private WatchNext() {
    }

    static boolean supported() {
        return Build.VERSION.SDK_INT >= 26;
    }

    static boolean granted(Context c) {
        return Build.VERSION.SDK_INT < 23
                || c.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    /** {"supported":bool,"granted":bool,"items":[...]}, newest first. */
    static JSONObject read(Context c) {
        JSONObject out = new JSONObject();
        JSONArray items = new JSONArray();
        try {
            out.put("supported", supported());
            out.put("granted", granted(c));
            out.put("items", items);
            if (!supported() || !granted(c)) return out;

            List<JSONObject> rows = new ArrayList<>();
            // No selection: the provider refuses filters from apps without system access.
            try (Cursor cur = c.getContentResolver().query(
                    TvContract.WatchNextPrograms.CONTENT_URI, null, null, null, null)) {
                if (cur == null) return out;
                while (cur.moveToNext()) {
                    String id = str(cur, "_id");
                    String title = str(cur, TvContract.WatchNextPrograms.COLUMN_TITLE);
                    if (id == null || title == null || title.isEmpty()) continue;
                    String pkg = str(cur, TvContract.WatchNextPrograms.COLUMN_PACKAGE_NAME);
                    String poster = str(cur, TvContract.WatchNextPrograms.COLUMN_POSTER_ART_URI);
                    if (poster == null) poster = str(cur, TvContract.WatchNextPrograms.COLUMN_THUMBNAIL_URI);
                    String intent = str(cur, TvContract.WatchNextPrograms.COLUMN_INTENT_URI);

                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    o.put("title", title);
                    o.put("sub", subtitle(cur));
                    o.put("pkg", pkg == null ? "" : pkg);
                    long pos = num(cur, TvContract.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS);
                    long dur = num(cur, TvContract.WatchNextPrograms.COLUMN_DURATION_MILLIS);
                    if (pos > 0 && dur > 0) {
                        o.put("progress", Math.min(1.0, (double) pos / dur));
                        o.put("left", Math.max(0, dur - pos));
                    }
                    o.put("when", num(cur, TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS));
                    if (poster != null) {
                        posters.put(id, poster);
                        // Web images load directly; content:// images go through serve().
                        o.put("poster", poster.startsWith("https://") ? poster : POSTER_BASE + id);
                    }
                    if (intent != null) intents.put(id, intent);
                    if (pkg != null) packages.put(id, pkg);
                    rows.add(o);
                }
            }
            Collections.sort(rows, (x, y) -> Long.compare(y.optLong("when"), x.optLong("when")));
            for (int i = 0; i < rows.size() && i < MAX_ITEMS; i++) items.put(rows.get(i));
        } catch (SecurityException e) {
            Log.w(HomeActivity.TAG, "watch next: no access: " + e);
            try {
                out.put("granted", false);
            } catch (Exception ignored) {
            }
        } catch (Exception e) {
            Log.w(HomeActivity.TAG, "watch next: " + e);
        }
        return out;
    }

    /** Opens the title in its app, or the app itself if the title's link fails. */
    static void open(Context c, String id) {
        String uri = intents.get(id);
        if (uri != null) {
            try {
                Intent i = Intent.parseUri(uri, Intent.URI_INTENT_SCHEME);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
                return;
            } catch (Exception e) {
                Log.w(HomeActivity.TAG, "watch next open: " + e);
            }
        }
        String pkg = packages.get(id);
        if (pkg != null && c instanceof HomeActivity) ((HomeActivity) c).launchPackage(pkg);
    }

    /** For WebViewClient.shouldInterceptRequest: posters that live behind content:// URIs. */
    static WebResourceResponse serve(Context c, String url) {
        if (url == null || !url.startsWith(POSTER_BASE)) return null;
        String poster = posters.get(url.substring(POSTER_BASE.length()));
        if (poster == null) return null;
        try {
            InputStream in = c.getContentResolver().openInputStream(Uri.parse(poster));
            return in == null ? null : new WebResourceResponse("image/*", null, in);
        } catch (Exception e) {
            return null;
        }
    }

    private static String subtitle(Cursor cur) {
        String ep = str(cur, TvContract.WatchNextPrograms.COLUMN_EPISODE_TITLE);
        String s = str(cur, TvContract.WatchNextPrograms.COLUMN_SEASON_DISPLAY_NUMBER);
        String e = str(cur, TvContract.WatchNextPrograms.COLUMN_EPISODE_DISPLAY_NUMBER);
        StringBuilder sb = new StringBuilder();
        if (s != null && !s.isEmpty()) sb.append('S').append(s);
        if (e != null && !e.isEmpty()) sb.append(sb.length() > 0 ? " " : "").append('E').append(e);
        if (ep != null && !ep.isEmpty()) sb.append(sb.length() > 0 ? " · " : "").append(ep);
        return sb.toString();
    }

    private static String str(Cursor c, String col) {
        int i = c.getColumnIndex(col);
        return i < 0 || c.isNull(i) ? null : c.getString(i);
    }

    private static long num(Cursor c, String col) {
        int i = c.getColumnIndex(col);
        return i < 0 || c.isNull(i) ? 0 : c.getLong(i);
    }
}
