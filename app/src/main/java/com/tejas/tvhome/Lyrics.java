package com.tejas.tvhome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Song lyrics from LRCLIB (https://lrclib.net), a free lyrics database with timed (LRC) lyrics.
 * No key needed. Not every song is there; the page shows "No lyrics found" then.
 */
final class Lyrics {
    private static final String UA = "TVHome/1.5 (Android TV launcher)";
    private static final int CACHE_SIZE = 30;
    private static final Map<String, String> cache = new LinkedHashMap<String, String>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> e) {
            return size() > CACHE_SIZE;
        }
    };

    private Lyrics() {
    }

    /** {"key":..., "synced":"[mm:ss.xx] line\n...", "plain":"..."} or {"key":..., "none":true}. */
    static String fetch(String title, String artist, String album, long durationMs) {
        String key = title + "|" + artist;
        synchronized (cache) {
            String hit = cache.get(key);
            if (hit != null) return hit;
        }
        JSONObject out = new JSONObject();
        try {
            out.put("key", key);
            JSONObject best = null;
            try {
                // Exact match first (title, artist, album, duration within ~2 s).
                StringBuilder q = new StringBuilder("https://lrclib.net/api/get?track_name=").append(enc(title))
                        .append("&artist_name=").append(enc(artist));
                if (album != null && !album.isEmpty()) q.append("&album_name=").append(enc(album));
                if (durationMs > 0) q.append("&duration=").append(Math.round(durationMs / 1000.0));
                best = new JSONObject(get(q.toString()));
            } catch (Exception notFound) {
                // Fall back to search and take the first result that has timed lyrics.
                JSONArray res = new JSONArray(get("https://lrclib.net/api/search?track_name=" + enc(title)
                        + "&artist_name=" + enc(artist)));
                for (int i = 0; i < res.length() && best == null; i++) {
                    JSONObject r = res.getJSONObject(i);
                    if (!r.optString("syncedLyrics").isEmpty()) best = r;
                }
                if (best == null && res.length() > 0) best = res.getJSONObject(0);
            }
            String synced = best == null ? "" : best.optString("syncedLyrics", "");
            String plain = best == null ? "" : best.optString("plainLyrics", "");
            if ("null".equals(synced)) synced = "";
            if ("null".equals(plain)) plain = "";
            if (synced.isEmpty() && plain.isEmpty()) out.put("none", true);
            else {
                out.put("synced", synced);
                out.put("plain", plain);
            }
            String s = out.toString();
            synchronized (cache) {
                cache.put(key, s);
            }
            return s;
        } catch (Exception e) {
            Diag.log("feed", "lyrics: " + e.getClass().getSimpleName());
            // Network error: don't cache, so the next track change retries.
            try {
                out.put("none", true);
                out.put("error", true);
            } catch (Exception ignored) {
            }
            return out.toString();
        }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
                return sb.toString();
            }
        } finally {
            c.disconnect();
        }
    }
}
