package com.tejas.tvhome;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** The watchlist: a JSON array in the app's private storage, shared by the TV page and the phone page. */
final class Watchlist {
    static final int MAX_ITEMS = 100;
    static final int MAX_TITLE = 120;
    static final int MAX_POSTER = 500;
    static final String[] SERVICES = {"Netflix", "JioHotstar", "Prime Video", "YouTube", "Zee5", "SonyLIV", "Other"};

    private static final Object LOCK = new Object();

    private Watchlist() { }

    private static File file(Context c) {
        return new File(c.getFilesDir(), "watchlist.json");
    }

    static JSONArray read(Context c) {
        synchronized (LOCK) {
            File f = file(c);
            if (!f.exists()) return new JSONArray();
            try (FileInputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return new JSONArray(new String(out.toByteArray(), StandardCharsets.UTF_8));
            } catch (Exception e) {
                return new JSONArray();
            }
        }
    }

    /** Writes a cleaned copy: only known fields, bounded lengths, at most MAX_ITEMS. */
    static void write(Context c, JSONArray items) {
        JSONArray clean = new JSONArray();
        for (int i = 0; i < items.length() && clean.length() < MAX_ITEMS; i++) {
            JSONObject o = items.optJSONObject(i);
            if (o == null) continue;
            JSONObject s = sanitize(o.optString("id"), o.optString("title"), o.optString("service"),
                    o.optString("poster"), o.optLong("added", System.currentTimeMillis()));
            if (s != null) clean.put(s);
        }
        synchronized (LOCK) {
            File f = file(c);
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(clean.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            } catch (Exception e) {
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(f);
        }
    }

    static JSONObject sanitize(String id, String title, String service, String poster, long added) {
        title = title == null ? "" : title.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (title.isEmpty()) return null;
        if (title.length() > MAX_TITLE) title = title.substring(0, MAX_TITLE);
        boolean known = false;
        for (String s : SERVICES) if (s.equals(service)) known = true;
        if (!known) service = "Other";
        poster = poster == null ? "" : poster.trim();
        if (!poster.startsWith("https://") || poster.length() > MAX_POSTER || poster.matches(".*[\\s\"'<>\\\\].*")) poster = "";
        if (id == null || !id.matches("[a-z0-9]{6,32}")) id = Long.toString(System.nanoTime(), 36);
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("title", title);
            o.put("service", service);
            o.put("poster", poster);
            o.put("added", added);
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    static boolean add(Context c, String title, String service, String poster) {
        JSONArray cur = read(c);
        if (cur.length() >= MAX_ITEMS) return false;
        JSONObject o = sanitize(null, title, service, poster, System.currentTimeMillis());
        if (o == null) return false;
        cur.put(o);
        write(c, cur);
        return true;
    }

    static void remove(Context c, String id) {
        JSONArray cur = read(c), out = new JSONArray();
        for (int i = 0; i < cur.length(); i++) {
            JSONObject o = cur.optJSONObject(i);
            if (o != null && !o.optString("id").equals(id)) out.put(o);
        }
        write(c, out);
    }
}
