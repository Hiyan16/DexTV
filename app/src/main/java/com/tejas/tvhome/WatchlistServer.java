package com.tejas.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Android glue for the watchlist phone page: storage and PIN live in the app's private
 * storage; the HTTP handling is in {@link LanPage} (plain Java, tested off-device).
 */
final class WatchlistServer {
    static final int PORT = LanPage.PORT;

    /** What the phone page can ask the TV to do. Called on the server's threads. */
    interface Listener {
        void onChanged();

        String diag();

        void remote(String cmd);

        void typeSearch(String text);

        List<String[]> apps();

        boolean openApp(String pkg);

        String nowPlaying();

        String saveWallpaper(byte[] image);

        void clearWallpaper();
    }

    private final LanPage page;
    private final SharedPreferences prefs;

    WatchlistServer(Context ctx, Listener listener) {
        Context app = ctx.getApplicationContext();
        prefs = app.getSharedPreferences("watchlist_server", Context.MODE_PRIVATE);
        // 6-digit PIN (1.15+). An older 4-digit PIN is replaced, and phones paired with it pair again.
        if (prefs.getString("pin", "").length() != LanPage.PIN_LEN) {
            int pin = 100000 + new java.security.SecureRandom().nextInt(900000);
            prefs.edit().putString("pin", Integer.toString(pin)).remove("tokens").apply();
        }
        page = new LanPage(new PrefsStore(app, prefs, listener));
    }

    void start() {
        page.start();
    }

    void stop() {
        page.stop();
    }

    boolean isRunning() {
        return page.isRunning();
    }

    String pin() {
        return prefs.getString("pin", "");
    }

    static String localIp() {
        return LanPage.localIp();
    }

    /** Static nested on purpose: anonymous/inner classes trip d8 34 with javac 21 (see HomeActivity). */
    static final class PrefsStore implements LanPage.Store {
        private final Context app;
        private final SharedPreferences prefs;
        private final Listener listener;

        PrefsStore(Context app, SharedPreferences prefs, Listener listener) {
            this.app = app;
            this.prefs = prefs;
            this.listener = listener;
        }

        @Override
        public List<String[]> items() {
            JSONArray a = Watchlist.read(app);
            List<String[]> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null) out.add(new String[] {o.optString("id"), o.optString("title"), o.optString("service")});
            }
            return out;
        }

        @Override
        public boolean add(String title, String service, String poster) {
            boolean ok = Watchlist.add(app, title, service, poster);
            if (ok) listener.onChanged();
            return ok;
        }

        @Override
        public void remove(String id) {
            Watchlist.remove(app, id);
            listener.onChanged();
        }

        @Override
        public String pin() {
            return prefs.getString("pin", "");
        }

        @Override
        public synchronized Set<String> tokens() {
            return new HashSet<>(prefs.getStringSet("tokens", new HashSet<String>()));
        }

        @Override
        public synchronized void addToken(String t) {
            Set<String> s = tokens();
            if (s.size() >= 20) s.clear(); // bounded: re-pair after 20 devices
            s.add(t);
            prefs.edit().putStringSet("tokens", s).apply();
        }

        @Override
        public String diag() {
            return listener.diag();
        }

        @Override
        public void remote(String cmd) {
            listener.remote(cmd);
        }

        @Override
        public void typeSearch(String text) {
            listener.typeSearch(text);
        }

        @Override
        public List<String[]> apps() {
            return listener.apps();
        }

        @Override
        public boolean openApp(String pkg) {
            return listener.openApp(pkg);
        }

        @Override
        public String nowPlaying() {
            return listener.nowPlaying();
        }

        @Override
        public String saveWallpaper(byte[] image) {
            return listener.saveWallpaper(image);
        }

        @Override
        public void clearWallpaper() {
            listener.clearWallpaper();
        }
    }
}
