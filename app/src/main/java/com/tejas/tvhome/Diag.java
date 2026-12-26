package com.tejas.tvhome;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Small on-device diagnostics: a ring buffer of recent problems (JS errors, feed failures,
 * main-thread stalls), the last crash (kept in a file so it survives the restart), and
 * startup timing. Read by the hidden Diagnostics page in TV Home Settings.
 */
final class Diag {
    private static final int MAX = 60;
    private static final ArrayDeque<String[]> events = new ArrayDeque<>();
    private static File dir;
    static final long processStart = SystemClock.elapsedRealtime();
    static volatile long firstPaintMs = -1;
    static volatile long worstStallMs = 0;
    private static volatile boolean watching = false;

    private Diag() { }

    static void init(Context c) {
        if (dir != null) return;
        dir = c.getFilesDir();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                String s = stamp() + " on " + t.getName() + "\n" + sw;
                if (s.length() > 6000) s = s.substring(0, 6000);
                try (FileOutputStream o = new FileOutputStream(new File(dir, "last_crash.txt"))) {
                    o.write(s.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) { }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    static String stamp() {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    static void log(String kind, String msg) {
        if (msg == null) msg = "";
        if (msg.length() > 300) msg = msg.substring(0, 300);
        synchronized (events) {
            // Collapse repeats of the same message so one broken feed can't fill the buffer.
            String[] last = events.peekLast();
            if (last != null && last[1].equals(kind) && last[2].equals(msg)) {
                last[3] = Integer.toString(Integer.parseInt(last[3]) + 1);
                last[0] = stamp();
                return;
            }
            events.addLast(new String[]{stamp(), kind, msg, "1"});
            while (events.size() > MAX) events.removeFirst();
        }
    }

    /** Posts a tick to the main thread every second; a late tick means the UI was blocked. */
    static void startWatchdog() {
        if (watching) return;
        watching = true;
        final Handler h = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            while (watching) {
                final long sent = SystemClock.uptimeMillis();
                final long[] ran = {0};
                h.post(() -> ran[0] = SystemClock.uptimeMillis());
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                long lag = ran[0] == 0 ? -1 : ran[0] - sent;
                if (lag < 0) {
                    // Not run within 1 s: wait for it to measure the full stall.
                    long until = SystemClock.uptimeMillis() + 10000;
                    while (ran[0] == 0 && SystemClock.uptimeMillis() < until) {
                        try { Thread.sleep(100); } catch (InterruptedException e) { return; }
                    }
                    lag = (ran[0] == 0 ? SystemClock.uptimeMillis() : ran[0]) - sent;
                }
                if (lag > 700) {
                    if (lag > worstStallMs) worstStallMs = lag;
                    log("stall", "UI blocked for " + lag + " ms");
                }
            }
        }, "tvhome-watchdog");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    static void stopWatchdog() {
        watching = false;
    }

    static String json(Context c, String version) {
        JSONObject o = new JSONObject();
        try {
            o.put("version", version);
            o.put("device", Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE
                    + " (API " + Build.VERSION.SDK_INT + ")");
            o.put("uptimeMin", (SystemClock.elapsedRealtime() - processStart) / 60000);
            o.put("firstPaintMs", firstPaintMs);
            o.put("worstStallMs", worstStallMs);
            Runtime r = Runtime.getRuntime();
            o.put("javaHeapMb", (r.totalMemory() - r.freeMemory()) / (1024 * 1024));
            android.os.Debug.MemoryInfo mi = new android.os.Debug.MemoryInfo();
            android.os.Debug.getMemoryInfo(mi);
            o.put("pssMb", mi.getTotalPss() / 1024);
            o.put("notifAccess", HomeActivity.hasNotifAccess(c));
            JSONArray ev = new JSONArray();
            synchronized (events) {
                for (String[] e : events) {
                    JSONObject j = new JSONObject();
                    j.put("t", e[0]);
                    j.put("kind", e[1]);
                    j.put("msg", e[2]);
                    j.put("n", Integer.parseInt(e[3]));
                    ev.put(j);
                }
            }
            o.put("events", ev);
            File f = new File(dir, "last_crash.txt");
            if (f.exists()) {
                byte[] b = new byte[(int) Math.min(f.length(), 6000)];
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                    int n = in.read(b);
                    o.put("lastCrash", new String(b, 0, Math.max(n, 0), StandardCharsets.UTF_8));
                }
            }
        } catch (Exception ignored) { }
        return o.toString();
    }

    static void clear() {
        synchronized (events) { events.clear(); }
        worstStallMs = 0;
        if (dir != null) //noinspection ResultOfMethodCallIgnored
            new File(dir, "last_crash.txt").delete();
    }
}
