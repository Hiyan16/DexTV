package com.tejas.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wicket and goal banners over other apps (Netflix, YouTube...). Runs inside the accessibility
 * service, which may draw a TYPE_ACCESSIBILITY_OVERLAY window without the "display over other
 * apps" permission. It never takes focus or touches, so the remote keeps driving the app below.
 *
 * Polls only while TV Home is not on screen (the page does its own alerts then) and the screen is on:
 * every 30 s while a followed match is live, otherwise every 10 min.
 */
final class ScoreWatcher {
    static final String PREFS = "score_alerts";
    private static final long LIVE_MS = 30_000, IDLE_MS = 10 * 60_000;
    private volatile long showMs = 10_000;
    /** Per live cricket match: sixes per batter ("innings|name"), from the match summary. */
    private final java.util.HashMap<String, java.util.HashMap<String, Integer>> sixes = new java.util.HashMap<>();
    private int lastLiveCount = -1;
    private static final Pattern WK = Pattern.compile("(\\d+)/(\\d+)");
    private static final Pattern ALL_OUT = Pattern.compile("^\\s*\\d+\\s*($|\\()");

    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, JSONObject> last = new ConcurrentHashMap<>();
    private final Set<String> seen = Collections.synchronizedSet(new HashSet<>());
    private volatile boolean running;
    private View banner;
    private final Runnable tick = this::tick;
    private final Runnable hide = this::hideBanner;

    ScoreWatcher(Context ctx) {
        this.ctx = ctx;
    }

    void start() {
        if (running) return;
        running = true;
        ui.postDelayed(tick, 5_000);
    }

    void stop() {
        running = false;
        ui.removeCallbacks(tick);
        hideBanner();
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private void tick() {
        if (!running) return;
        SharedPreferences p = prefs();
        String mode = p.getString("mode", "india");
        boolean on = p.getBoolean("overlay", true) && !"off".equals(mode) && Build.VERSION.SDK_INT >= 22;
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        boolean screenOn = pm == null || pm.isInteractive();
        if (!on || !screenOn || HomeActivity.visible) {
            // TV Home itself is showing (or alerts are off): forget the baseline, so nothing old fires later.
            last.clear();
            sixes.clear();
            ui.postDelayed(tick, LIVE_MS);
            return;
        }
        showMs = Math.max(3, Math.min(60, p.getInt("secs", 10))) * 1000L;
        final boolean wantSixes = p.getBoolean("sixes", true);
        final String opts = p.getString("opts", "{\"intl\":true,\"soccer\":[\"eng.1\",\"esp.1\",\"uefa.champions\"]}");
        HomeActivity.pool.execute(() -> {
            long next = IDLE_MS;
            try {
                JSONObject d = new JSONObject(Scores.list(opts));
                if (d.optBoolean("ok", false)) {
                    JSONArray ms = d.optJSONArray("matches");
                    boolean live = false;
                    final StringBuilder[] msg = {null};
                    for (int i = 0; ms != null && i < ms.length(); i++) {
                        JSONObject m = ms.getJSONObject(i);
                        if ("in".equals(m.optString("state"))) live = true;
                        String a = diff(last.get(m.optString("id")), m, mode);
                        if (a != null) msg[0] = new StringBuilder(a);
                        last.put(m.optString("id"), m);
                    }
                    if (live) next = LIVE_MS;
                    // Sixes aren't in the scoreboard feed: read the batters' sixes from each followed live match.
                    int liveCricket = 0;
                    for (int i = 0; ms != null && i < ms.length(); i++) {
                        JSONObject m = ms.getJSONObject(i);
                        if (!"cricket".equals(m.optString("sport")) || !"in".equals(m.optString("state"))) continue;
                        if ("india".equals(mode) && !"india".equals(m.optString("tag"))) continue;
                        liveCricket++;
                        if (!wantSixes || msg[0] != null) continue;
                        String six = sixDiff(m);
                        if (six != null) msg[0] = new StringBuilder(six);
                    }
                    if (liveCricket != lastLiveCount) {
                        lastLiveCount = liveCricket;
                        Diag.log("alert", "watching " + liveCricket + " live cricket match" + (liveCricket == 1 ? "" : "es") + " for alerts");
                    }
                    if (msg[0] != null) {
                        final String text = msg[0].toString();
                        ui.post(() -> showBanner(text));
                    }
                } else next = LIVE_MS;
            } catch (Exception e) {
                Diag.log("feed", "background scores: " + e.getClass().getSimpleName());
            }
            final long n = next;
            ui.postDelayed(tick, n);
        });
    }

    /** A six since the last check in this match, or null. The first check only records the baseline. */
    private String sixDiff(JSONObject m) {
        try {
            JSONObject d = new JSONObject(Scores.detail("cricket", m.optString("league"), m.optString("id")));
            JSONArray bat = d.optJSONArray("bat");
            if (!d.optBoolean("ok") || bat == null) return null;
            java.util.HashMap<String, Integer> now = new java.util.HashMap<>();
            String msg = null;
            java.util.HashMap<String, Integer> before = sixes.get(m.optString("id"));
            for (int i = 0; i < bat.length(); i++) {
                JSONObject b = bat.getJSONObject(i);
                String k = b.optInt("period") + "|" + b.optString("n");
                int s = b.optInt("s");
                now.put(k, s);
                Integer was = before == null ? null : before.get(k);
                if (was != null && s > was) msg = "\uD83C\uDFCF SIX! " + b.optString("n") + " " + b.optInt("r") + " (" + b.optInt("b") + ")" + teamScore(m, b.optString("team"));
            }
            sixes.put(m.optString("id"), now);
            if (msg == null) return null;
            String key = m.optString("id") + "|" + msg;
            return seen.add(key) ? msg : null;
        } catch (Exception e) {
            Diag.log("feed", "six check: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static String teamScore(JSONObject m, String abbr) {
        JSONArray t = m.optJSONArray("teams");
        for (int i = 0; t != null && i < t.length(); i++) {
            JSONObject x = t.optJSONObject(i);
            if (x != null && abbr.equals(x.optString("a")))
                return "   " + abbr + " " + x.optString("score").replaceAll("\\s*\\(.*?ov\\)", "").trim();
        }
        return "";
    }

    static int wickets(String score) {
        if (score == null) return -1;
        Matcher m = WK.matcher(score);
        if (m.find()) return Integer.parseInt(m.group(2));
        return ALL_OUT.matcher(score).find() ? 10 : -1;
    }

    /** The banner text for what changed between two updates of one match, or null. */
    String diff(JSONObject o, JSONObject m, String mode) {
        if (o == null) return null;
        String sport = m.optString("sport");
        if ("cricket".equals(sport) && "india".equals(mode) && !"india".equals(m.optString("tag"))) return null;
        JSONArray t = m.optJSONArray("teams"), ot = o.optJSONArray("teams");
        if (t == null || ot == null || t.length() < 2 || ot.length() < 2) return null;
        String msg = null;
        if ("soccer".equals(sport)) {
            for (int i = 0; i < 2; i++) {
                int ns = num(t.optJSONObject(i).optString("score")), os = num(ot.optJSONObject(i).optString("score"));
                if (ns >= 0 && os >= 0 && ns > os) {
                    JSONObject a = t.optJSONObject(0), b = t.optJSONObject(1);
                    String clock = m.optString("clock");
                    msg = "\u26BD Goal! " + t.optJSONObject(i).optString("n") + "   " + a.optString("n") + " " + a.optString("score")
                            + " \u2013 " + b.optString("score") + " " + b.optString("n") + (clock.isEmpty() ? "" : " \u00B7 " + clock);
                }
            }
        } else {
            for (int i = 0; i < t.length(); i++) {
                JSONObject x = t.optJSONObject(i);
                int nw = wickets(x.optString("score")), ow = wickets(ot.optJSONObject(i) == null ? null : ot.optJSONObject(i).optString("score"));
                if (nw >= 0 && ow >= 0 && nw > ow) {
                    String name = x.optString("a");
                    if (name.isEmpty()) name = x.optString("n");
                    msg = "\uD83C\uDFCF Wicket! " + name + " " + x.optString("score").replaceAll("\\s*\\(.*?ov\\)", "").trim();
                }
            }
        }
        if (msg == null && "in".equals(o.optString("state")) && "post".equals(m.optString("state"))) {
            msg = ("cricket".equals(sport) ? "\uD83C\uDFCF " : "\u26BD ") + m.optString("status");
        }
        if (msg == null) return null;
        String key = m.optString("id") + "|" + msg;
        if (!seen.add(key)) return null;
        return msg;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private void showBanner(String text) {
        if (Build.VERSION.SDK_INT < 22 || HomeActivity.visible) return;
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;
        hideBanner();
        TextView v = new TextView(ctx);
        v.setText(text);
        v.setTextColor(0xFFFFFFFF);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, ctx.getResources().getDisplayMetrics().widthPixels * 0.0135f);
        int pad = (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.012f);
        v.setPadding(pad * 2, pad, pad * 2, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xEE121418);
        bg.setCornerRadius(pad * 3);
        v.setBackground(bg);
        v.setAlpha(0f);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.x = pad * 3;
        lp.y = pad * 3;
        try {
            wm.addView(v, lp);
            banner = v;
            v.animate().alpha(1f).setDuration(300).start();
            ui.removeCallbacks(hide);
            ui.postDelayed(hide, showMs);
            Diag.log("alert", "over other app: " + text);
        } catch (Exception e) {
            Diag.log("alert", "overlay failed: " + e.getClass().getSimpleName());
        }
    }

    private void hideBanner() {
        View v = banner;
        banner = null;
        if (v == null) return;
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        try {
            if (wm != null) wm.removeView(v);
        } catch (Exception ignored) { }
    }
}
