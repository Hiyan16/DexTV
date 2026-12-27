package com.tejas.tvhome;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.SearchManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Apple TV-style home screen. The UI is a local HTML page (assets/index.html);
 * this activity gives it the installed apps, launching, market quotes, weather,
 * the now-playing media session and the watchlist.
 *
 * Note for the build: no anonymous or inner (non-static) classes here. javac 21 marks their
 * constructors' outer-instance parameter in a way d8 34 crashes on; lambdas and static nested
 * classes avoid it.
 */
public class HomeActivity extends Activity {

    static final String TAG = "TVHome";

    /** True while TV Home is on screen; the background score banners stay quiet then. */
    static volatile boolean visible = false;

    private WebView web;
    final Handler ui = new Handler(Looper.getMainLooper());
    private IconStore icons;
    /** Shared worker threads for bridge requests (1.2 started a new Thread per request). */
    static final ExecutorService pool = Executors.newFixedThreadPool(4);
    /** Separate pool for quote fetches, so waiting on them never blocks the shared pool. */
    static final ExecutorService QUOTE_POOL = Executors.newFixedThreadPool(5);
    /** App list JSON, rebuilt only when an app is installed, removed or updated. */
    private volatile String appsJson = null;
    private PackageReceiver packageReceiver;

    // Yahoo Finance symbols (unofficial endpoint, ~15 min delayed for futures)
    private static final String[][] SYMBOLS = {
            {"NIFTY", "%5ENSEI"},
            {"USDINR", "INR%3DX"},
            {"GOLD", "GC%3DF"},
            {"SILVER", "SI%3DF"},
            {"CRUDE", "CL%3DF"},
    };

    // Weather place comes from the page's "Weather city" setting; Vadodara city centre until it says otherwise.
    static volatile String LAT = "22.3072", LON = "73.1812";

    // ---- OK button: short press vs hold (handled here so the WebView cannot swallow the hold) ----
    private static final long LONG_PRESS_MS = 600;
    private boolean okDown = false, okLongSent = false;
    private final Runnable okLong = () -> {
        if (okDown && !okLongSent) {
            okLongSent = true;
            js("window.onOkLong && window.onOkLong()");
        }
    };

    // ---- Media session (Now Playing) ----
    private MediaSessionManager msm;
    private ComponentName listenerCn;
    private MediaController current;
    private MediaCb mediaCb;
    private boolean mediaGranted = false, mediaListening = false;
    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener = this::onSessions;
    private String artKey = null, artData = null;

    // ---- Watchlist phone page ----
    private WatchlistServer server;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Diag.init(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);

        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.setLongClickable(false);
        web.setHapticFeedbackEnabled(false);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // The page itself loads from file:///android_asset, which these switches don't affect.
        // Nothing else on the device's file system or content providers is reachable from the page.
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setGeolocationEnabled(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        // Lets the page play its short Continue Watching chime (Web Audio) from remote key presses.
        s.setMediaPlaybackRequiresUserGesture(false);
        icons = new IconStore(this);
        web.setWebViewClient(new Client(getApplicationContext(), icons));
        web.setWebChromeClient(new Chrome());
        web.addJavascriptInterface(new Bridge(this), "TV");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        web.requestFocus();
        hideSystemUi();
        registerBackCallback();
        registerPackageReceiver();

        server = new WatchlistServer(this, new LanHost(this));
        if (phonePageOn()) server.start();
    }

    private Object backCallback; // OnBackInvokedCallback on API 33+

    /**
     * Android 13+: Back goes to OnBackInvokedCallback (enableOnBackInvokedCallback in the manifest,
     * and the default for targetSdk 36 on Android 16), not to onBackPressed or the Back key event.
     * Back on the home screen behaves like Home: jump back to the top.
     */
    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT >= 33) {
            OnBackInvokedCallback cb = () -> js("window.onHomePressed && window.onHomePressed()");
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
            backCallback = cb;
        }
    }

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            web.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        HomeRedirectService.stockVisit = false;
        visible = true;
        web.onResume();
        web.resumeTimers();
        hideSystemUi();
        if (!mediaListening) initMedia();
        Diag.startWatchdog();
        js("window.onHomeResume && window.onHomeResume()");
    }

    static final int REQ_TV_LISTINGS = 7;
    final Voice voice = new Voice(this);

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == Voice.REQ_SPEECH) voice.onSpeechResult(resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == Voice.REQ_MIC) {
            voice.onPermission(results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED);
        }
        if (requestCode == REQ_TV_LISTINGS) {
            pool.execute(() -> callJs("window.onWatchNext", WatchNext.read(this).toString()));
        }
    }

    @Override
    protected void onPause() {
        // Stop the clock, progress bar and refresh timers while another app is on screen.
        visible = false;
        web.onPause();
        web.pauseTimers();
        Diag.stopWatchdog();
        super.onPause();
    }

    /** Frees cached art and tells the page to drop what it can rebuild, when Android runs short of memory. */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            if (level >= TRIM_MEMORY_BACKGROUND) artData = null;
            Diag.log("memory", "trim level " + level);
            js("window.onTrim && window.onTrim(" + level + ")");
        }
    }

    boolean phonePageOn() {
        return getSharedPreferences("watchlist_server", MODE_PRIVATE).getBoolean("enabled", true);
    }

    void setPhonePage(boolean on) {
        getSharedPreferences("watchlist_server", MODE_PRIVATE).edit().putBoolean("enabled", on).apply();
        if (server == null) return;
        if (on) server.start(); else server.stop();
        pushServerInfo();
    }

    static boolean hasNotifAccess(Context c) {
        String s = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return s != null && s.contains(c.getPackageName() + "/");
    }

    /** Page errors go to Diagnostics. */
    static final class Chrome extends WebChromeClient {
        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            if (m != null && m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                String src = m.sourceId() == null ? "" : m.sourceId().substring(m.sourceId().lastIndexOf('/') + 1);
                Diag.log("js", m.message() + " (" + src + ":" + m.lineNumber() + ")");
            }
            return true;
        }
    }

    @Override
    protected void onDestroy() {
        if (packageReceiver != null) unregisterReceiver(packageReceiver);
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCallback);
        }
        stopMedia();
        voice.stop();
        if (server != null) server.stop();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        js("window.onHomePressed && window.onHomePressed()");
    }

    // Back is only intercepted here before Android 13; from 13 on it goes to registerBackCallback.
    @SuppressLint("GestureBackNavigation")
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int k = event.getKeyCode();
        int action = event.getAction();
        if (k == KeyEvent.KEYCODE_BACK && Build.VERSION.SDK_INT < 33) {
            if (action == KeyEvent.ACTION_UP) js("window.onHomePressed && window.onHomePressed()");
            return true;
        }
        boolean ok = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
                || k == KeyEvent.KEYCODE_NUMPAD_ENTER || k == KeyEvent.KEYCODE_BUTTON_A;
        if (ok) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    okDown = true;
                    okLongSent = false;
                    ui.removeCallbacks(okLong);
                    ui.postDelayed(okLong, LONG_PRESS_MS);
                } else if (event.isLongPress()) {
                    okLong.run();
                }
            } else if (action == KeyEvent.ACTION_UP) {
                ui.removeCallbacks(okLong);
                boolean wasLong = okLongSent;
                okDown = false;
                okLongSent = false;
                if (!wasLong && !event.isCanceled()) js("window.onOk && window.onOk()");
            }
            return true;
        }
        if (k == KeyEvent.KEYCODE_MENU) {
            if (action == KeyEvent.ACTION_UP) js("window.onOkLong && window.onOkLong()");
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    void js(final String code) {
        ui.post(() -> {
            if (web != null) web.evaluateJavascript(code, null);
        });
    }

    void callJs(final String fn, final String jsonArg) {
        // The page may still be loading (cold start): skip quietly instead of throwing; it asks again once ready.
        js("typeof " + fn + "==='function'&&" + fn + "(" + JSONObject.quote(jsonArg) + ")");
    }

    // ------------------------------------------------------------------ images

    private static String bitmapToDataUri(Bitmap bmp, Bitmap.CompressFormat fmt, int quality) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(fmt, quality, out);
        String mime = fmt == Bitmap.CompressFormat.JPEG ? "image/jpeg" : "image/png";
        return "data:" + mime + ";base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    // ------------------------------------------------------------------ network

    static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(10000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 Chrome/120 Safari/537.36");
        c.setRequestProperty("Accept", "application/json");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    private static JSONObject fetchQuote(String sym) throws Exception {
        String[] hosts = {"query1.finance.yahoo.com", "query2.finance.yahoo.com"};
        Exception last = null;
        for (String host : hosts) {
            try {
                String body = httpGet("https://" + host + "/v8/finance/chart/" + sym + "?range=1d&interval=15m");
                JSONObject res = new JSONObject(body).getJSONObject("chart").getJSONArray("result").getJSONObject(0);
                JSONObject meta = res.getJSONObject("meta");
                JSONObject q = new JSONObject();
                JSONArray spark = new JSONArray();
                try {
                    JSONArray closes = res.getJSONObject("indicators").getJSONArray("quote")
                            .getJSONObject(0).getJSONArray("close");
                    for (int i = 0; i < closes.length(); i++) {
                        if (!closes.isNull(i)) spark.put(closes.getDouble(i));
                    }
                } catch (Exception ignored) { }
                q.put("spark", spark);
                q.put("price", meta.getDouble("regularMarketPrice"));
                double prev = meta.has("chartPreviousClose") ? meta.getDouble("chartPreviousClose")
                        : meta.optDouble("previousClose", Double.NaN);
                q.put("prev", Double.isNaN(prev) ? JSONObject.NULL : prev);
                q.put("time", meta.optLong("regularMarketTime", 0));
                return q;
            } catch (Exception e) {
                last = e;
            }
        }
        throw last;
    }

    private static JSONObject fetchWeather() throws Exception {
        JSONObject out = new JSONObject();
        String f = httpGet("https://api.open-meteo.com/v1/forecast?latitude=" + LAT + "&longitude=" + LON
                + "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,is_day"
                + "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max"
                + "&timezone=Asia%2FKolkata&forecast_days=1");
        JSONObject fj = new JSONObject(f);
        JSONObject cur = fj.getJSONObject("current");
        JSONObject daily = fj.getJSONObject("daily");
        out.put("temp", cur.getDouble("temperature_2m"));
        out.put("feels", cur.optDouble("apparent_temperature", Double.NaN));
        out.put("humidity", cur.optDouble("relative_humidity_2m", Double.NaN));
        out.put("code", cur.getInt("weather_code"));
        out.put("day", cur.optInt("is_day", 1));
        out.put("max", daily.getJSONArray("temperature_2m_max").getDouble(0));
        out.put("min", daily.getJSONArray("temperature_2m_min").getDouble(0));
        out.put("rain", daily.getJSONArray("precipitation_probability_max").optDouble(0, Double.NaN));
        try {
            String a = httpGet("https://air-quality-api.open-meteo.com/v1/air-quality?latitude=" + LAT
                    + "&longitude=" + LON + "&current=us_aqi&timezone=Asia%2FKolkata");
            out.put("aqi", new JSONObject(a).getJSONObject("current").getDouble("us_aqi"));
        } catch (Exception e) {
            Log.w(TAG, "AQI fetch failed: " + e);
        }
        return out;
    }

    // ------------------------------------------------------------------ apps

    /** TV apps first, then phone-style apps whose package has no TV entry. One tile per package. */
    private JSONArray buildAppList() throws Exception {
        PackageManager pm = getPackageManager();
        JSONArray arr = new JSONArray();
        Set<String> seen = new HashSet<>();
        seen.add(getPackageName());
        String[] cats = {Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER};
        for (String cat : cats) {
            Intent q = new Intent(Intent.ACTION_MAIN).addCategory(cat);
            List<ResolveInfo> list = pm.queryIntentActivities(q, 0);
            for (ResolveInfo ri : list) {
                ActivityInfo ai = ri.activityInfo;
                if (ai == null || seen.contains(ai.packageName)) continue;
                seen.add(ai.packageName);
                JSONObject o = new JSONObject();
                o.put("pkg", ai.packageName);
                o.put("label", String.valueOf(ri.loadLabel(pm)));
                IconStore.Art art = icons.get(ri);
                if (art != null) o.put(art.banner ? "banner" : "icon", art.url);
                IconStore.Mono mono = icons.mono(ri);
                if (mono != null) {
                    o.put("mono", mono.url);
                    o.put("monoKind", mono.kind);
                }
                arr.put(o);
            }
        }
        return arr;
    }

    /** Sends the app list, building it only if it's missing or an app changed since last time. */
    void pushApps() {
        pool.execute(() -> {
            String json = appsJson;
            if (json == null) {
                try {
                    json = buildAppList().toString();
                    appsJson = json;
                } catch (Exception e) {
                    Log.w(TAG, "buildAppList: " + e);
                    json = "[]";
                }
            }
            callJs("window.onApps", json);
        });
    }

    private void registerPackageReceiver() {
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addAction(Intent.ACTION_PACKAGE_REPLACED);
        f.addDataScheme("package");
        packageReceiver = new PackageReceiver(this);
        if (Build.VERSION.SDK_INT >= 33) {
            // Package broadcasts come from the system, which still reaches a non-exported receiver.
            registerReceiver(packageReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(packageReceiver, f);
        }
    }

    static final class PackageReceiver extends BroadcastReceiver {
        private final HomeActivity a;

        PackageReceiver(HomeActivity a) {
            this.a = a;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            a.appsJson = null;
            a.pushApps();
        }
    }

    /** Serves cached app images; everything else loads normally. */
    static final class Client extends WebViewClient {
        private final Context app;
        private final IconStore icons;

        Client(Context app, IconStore icons) {
            this.app = app;
            this.icons = icons;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            String url = request.getUrl().toString();
            WebResourceResponse r = icons.serve(url);
            if (r == null) r = WatchNext.serve(app, url);
            if (r == null) r = Wallpaper.serve(app, url);
            return r != null ? r : super.shouldInterceptRequest(view, request);
        }

        /** The page never navigates; anything that tries (a stray link, injected content) is dropped. */
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Diag.log("nav", "blocked " + request.getUrl().getScheme() + "://" + request.getUrl().getHost());
            return true;
        }

        /** If the WebView's renderer dies, rebuild the screen instead of letting Android kill TV Home. */
        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            Diag.log("crash", "WebView renderer gone" + (Build.VERSION.SDK_INT >= 26 && detail.didCrash() ? " (crash)" : " (killed for memory)"));
            if (view.getContext() instanceof Activity) {
                Activity a = (Activity) view.getContext();
                ((android.view.ViewGroup) view.getParent()).removeView(view);
                view.destroy();
                a.recreate();
            }
            return true;
        }
    }

    boolean launchPackage(String pkg) {
        PackageManager pm = getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = pm.getLaunchIntentForPackage(pkg);
        if (i == null) return false;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
            return true;
        } catch (ActivityNotFoundException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ media

    private void initMedia() {
        try {
            msm = (MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
            listenerCn = new ComponentName(this, MediaListener.class);
            List<MediaController> sessions = msm.getActiveSessions(listenerCn);
            msm.addOnActiveSessionsChangedListener(sessionsListener, listenerCn, ui);
            mediaGranted = true;
            mediaListening = true;
            onSessions(sessions);
        } catch (SecurityException e) {
            mediaGranted = false;
            mediaListening = false;
            pushMedia();
        } catch (Exception e) {
            Log.w(TAG, "media init failed: " + e);
            mediaGranted = false;
            pushMedia();
        }
    }

    private void stopMedia() {
        try {
            if (msm != null && mediaListening) msm.removeOnActiveSessionsChangedListener(sessionsListener);
        } catch (Exception ignored) { }
        if (current != null && mediaCb != null) current.unregisterCallback(mediaCb);
        current = null;
        mediaListening = false;
    }

    private static boolean isSpotify(String pkg) {
        return pkg != null && pkg.startsWith("com.spotify");
    }

    private static boolean isPlaying(MediaController c) {
        PlaybackState s = c.getPlaybackState();
        return s != null && (s.getState() == PlaybackState.STATE_PLAYING || s.getState() == PlaybackState.STATE_BUFFERING);
    }

    /** Last session list, to tell whether something besides the shown session is playing. */
    private List<MediaController> lastSessions = null;

    private void onSessions(List<MediaController> list) {
        lastSessions = list;
        MediaController pick = null;
        if (list != null) {
            // Spotify first (playing, then paused), then any playing session, then any session.
            for (MediaController c : list) if (isSpotify(c.getPackageName()) && isPlaying(c)) { pick = c; break; }
            if (pick == null) for (MediaController c : list) if (isPlaying(c)) { pick = c; break; }
            if (pick == null) for (MediaController c : list) if (isSpotify(c.getPackageName())) { pick = c; break; }
            if (pick == null && !list.isEmpty()) pick = list.get(0);
        }
        boolean same = pick != null && current != null && pick.getSessionToken().equals(current.getSessionToken());
        if (!same) {
            if (current != null && mediaCb != null) current.unregisterCallback(mediaCb);
            current = pick;
            if (current != null) {
                mediaCb = new MediaCb(this);
                current.registerCallback(mediaCb, ui);
            }
        }
        pushMedia();
    }

    /** Static nested on purpose (see class note). */
    static class MediaCb extends MediaController.Callback {
        private final HomeActivity a;

        MediaCb(HomeActivity a) {
            this.a = a;
        }

        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            a.pushMedia();
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            a.pushMedia();
        }

        @Override
        public void onSessionDestroyed() {
            a.ui.post(() -> {
                if (a.msm != null && a.mediaListening) {
                    try {
                        a.onSessions(a.msm.getActiveSessions(a.listenerCn));
                    } catch (Exception ignored) { }
                }
            });
        }
    }

    void pushMedia() {
        JSONObject o = new JSONObject();
        try {
            o.put("granted", mediaGranted);
            MediaController c = current;
            if (c != null) {
                o.put("has", true);
                o.put("pkg", c.getPackageName());
                // True if another app (e.g. a video app) is also playing. Lyrics only auto-open when not.
                boolean other = false;
                if (lastSessions != null) {
                    for (MediaController x : lastSessions) {
                        if (!x.getSessionToken().equals(c.getSessionToken()) && isPlaying(x)) other = true;
                    }
                }
                o.put("otherPlaying", other);
                MediaMetadata m = c.getMetadata();
                if (m != null) {
                    String title = m.getString(MediaMetadata.METADATA_KEY_TITLE);
                    if (title == null) title = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                    String artist = m.getString(MediaMetadata.METADATA_KEY_ARTIST);
                    if (artist == null) artist = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
                    if (artist == null) artist = m.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                    o.put("title", title == null ? "" : title);
                    o.put("artist", artist == null ? "" : artist);
                    o.put("dur", m.getLong(MediaMetadata.METADATA_KEY_DURATION));
                    String album = m.getString(MediaMetadata.METADATA_KEY_ALBUM);
                    o.put("album", album == null ? "" : album);
                    String key = c.getPackageName() + "|" + title + "|" + artist;
                    // Apps often send the title first and the artwork in a later update, so keep
                    // looking until this track has art (bitmap, or a URI loaded off the main thread).
                    if (!key.equals(artKey)) {
                        artKey = key;
                        artData = null;
                        artPending = false;
                    }
                    if (artData == null && !artPending) {
                        Bitmap art = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                        if (art == null) art = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
                        if (art == null) art = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                        if (art != null) {
                            artPending = true;
                            encodeArtAsync(key, art);
                        } else {
                            String uri = m.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI);
                            if (uri == null) uri = m.getString(MediaMetadata.METADATA_KEY_ART_URI);
                            if (uri == null) uri = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI);
                            if (uri != null && !uri.isEmpty()) {
                                artPending = true;
                                loadArtUriAsync(key, uri);
                            }
                        }
                    }
                    if (artData != null) o.put("art", artData);
                }
                PlaybackState s = c.getPlaybackState();
                if (s != null) {
                    boolean playing = s.getState() == PlaybackState.STATE_PLAYING;
                    o.put("playing", playing);
                    long pos = s.getPosition();
                    if (playing && s.getLastPositionUpdateTime() > 0) {
                        pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
                    }
                    o.put("pos", Math.max(0, pos));
                    o.put("speed", s.getPlaybackSpeed());
                }
            } else {
                o.put("has", false);
            }
        } catch (Exception e) {
            Log.w(TAG, "pushMedia: " + e);
        }
        callJs("window.onMedia", o.toString());
    }

    private boolean artPending = false;

    /** Artwork given as a URI (content:// or https://): load it off the main thread. */
    private void loadArtUriAsync(String key, String uri) {
        pool.execute(() -> {
            Bitmap bmp = null;
            try (java.io.InputStream in = uri.startsWith("https://")
                    ? new URL(uri).openStream()
                    : getContentResolver().openInputStream(android.net.Uri.parse(uri))) {
                android.graphics.BitmapFactory.Options op = new android.graphics.BitmapFactory.Options();
                bmp = in == null ? null : android.graphics.BitmapFactory.decodeStream(in, null, op);
            } catch (Exception e) {
                Log.w(TAG, "art uri: " + e);
            }
            final Bitmap got = bmp;
            if (got != null) encodeArtAsync(key, got);
            else ui.post(() -> { if (key.equals(artKey)) artPending = false; });
        });
    }

    /** Scales and JPEG-encodes artwork off the main thread, then refreshes the panel. */
    private void encodeArtAsync(String key, Bitmap art) {
        pool.execute(() -> {
            float sc = Math.min(1f, 256f / Math.max(art.getWidth(), art.getHeight()));
            Bitmap small = sc < 1f ? Bitmap.createScaledBitmap(art,
                    Math.max(1, Math.round(art.getWidth() * sc)),
                    Math.max(1, Math.round(art.getHeight() * sc)), true) : art;
            String data = bitmapToDataUri(small, Bitmap.CompressFormat.JPEG, 85);
            ui.post(() -> {
                if (key.equals(artKey)) { // Track hasn't changed meanwhile.
                    artData = data;
                    artPending = false;
                    pushMedia();
                }
            });
        });
    }

    void mediaCommand(String cmd) {
        MediaController c = current;
        if (c == null || cmd == null) return;
        MediaController.TransportControls t = c.getTransportControls();
        switch (cmd) {
            case "prev": t.skipToPrevious(); break;
            case "next": t.skipToNext(); break;
            case "toggle": if (isPlaying(c)) t.pause(); else t.play(); break;
            default: break;
        }
    }

    // ------------------------------------------------------------------ watchlist

    void pushWatchlist() {
        callJs("window.onWatchlist", Watchlist.read(this).toString());
    }

    void pushServerInfo() {
        JSONObject o = new JSONObject();
        try {
            o.put("ip", WatchlistServer.localIp());
            o.put("port", WatchlistServer.PORT);
            o.put("pin", server == null ? "" : server.pin());
            o.put("running", server != null && server.isRunning());
        } catch (Exception ignored) { }
        callJs("window.onServerInfo", o.toString());
    }

    /** Google TV search for a title; falls back to opening the service's app. */
    void openTitle(String title, String fallbackPkg) {
        Intent[] tries = {
                new Intent("android.search.action.GLOBAL_SEARCH").putExtra(SearchManager.QUERY, title),
                new Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.katniss").putExtra(SearchManager.QUERY, title),
                new Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, title),
        };
        for (Intent i : tries) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(i);
                return;
            } catch (Exception e) {
                Log.w(TAG, "search intent failed: " + i.getAction() + " " + e);
            }
        }
        if (fallbackPkg != null && !fallbackPkg.isEmpty()) launchPackage(fallbackPkg);
    }

    // ------------------------------------------------------------------ JS bridge

    /** Static nested on purpose (see class note). Methods run on a WebView binder thread. */
    public static class Bridge {
        private final HomeActivity a;

        Bridge(HomeActivity a) {
            this.a = a;
        }

        @JavascriptInterface
        public boolean isNative() {
            return true;
        }

        // ---- diagnostics (Phase 0)

        @JavascriptInterface
        public void logError(String msg) {
            Diag.log("js", msg);
        }

        @JavascriptInterface
        public void firstPaint(double ms) {
            if (Diag.firstPaintMs < 0) Diag.firstPaintMs = (long) ms;
        }

        @JavascriptInterface
        public void logPerf(String kind, String msg) {
            if (kind != null && kind.matches("[a-z]{1,12}")) Diag.log(kind, msg);
        }

        @JavascriptInterface
        public String getDiagnostics() {
            return Diag.json(a, BuildConfigShim.version(a));
        }

        @JavascriptInterface
        public void clearDiagnostics() {
            Diag.clear();
        }

        // ---- phone page, wallpaper, inputs

        /** Score alert settings for the banners shown over other apps (see ScoreWatcher). */
        @JavascriptInterface
        public void setAlertConfig(String json) {
            try {
                JSONObject o = new JSONObject(json == null || json.length() > 2000 ? "{}" : json);
                String mode = o.optString("mode", "india");
                if (!mode.equals("india") && !mode.equals("all") && !mode.equals("off")) mode = "india";
                a.getSharedPreferences(ScoreWatcher.PREFS, MODE_PRIVATE).edit()
                        .putString("mode", mode)
                        .putBoolean("overlay", o.optBoolean("overlay", true))
                        .putString("opts", o.optJSONObject("opts") == null ? "{}" : o.optJSONObject("opts").toString())
                        .putInt("secs", Math.max(3, Math.min(60, o.optInt("secs", 10))))
                        .putBoolean("sixes", o.optBoolean("sixes", true))
                        .apply();
            } catch (Exception e) {
                Diag.log("js", "setAlertConfig: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void setPhonePage(final boolean on) {
            a.ui.post(() -> a.setPhonePage(on));
        }

        @JavascriptInterface
        public String wallpaperUrl() {
            return Wallpaper.currentUrl(a);
        }

        @JavascriptInterface
        public String tvInputs() {
            return TvInputs.list(a);
        }

        @JavascriptInterface
        public void openTvInput(final String id) {
            a.ui.post(() -> TvInputs.open(a, id));
        }

        @JavascriptInterface
        public void requestApps() {
            a.pushApps();
        }

        @JavascriptInterface
        public void requestQuotes() {
            pool.execute(() -> {
                // Fetch all symbols at once instead of one after another.
                List<Future<JSONObject>> jobs = new java.util.ArrayList<>();
                for (String[] s : SYMBOLS) jobs.add(QUOTE_POOL.submit(() -> fetchQuote(s[1])));
                JSONObject all = new JSONObject();
                for (int i = 0; i < SYMBOLS.length; i++) {
                    try {
                        all.put(SYMBOLS[i][0], jobs.get(i).get());
                    } catch (Exception e) {
                        Throwable cause = e.getCause() != null ? e.getCause() : e;
                        Diag.log("feed", "quote " + SYMBOLS[i][0] + ": " + cause.getClass().getSimpleName());
                        try {
                            all.put(SYMBOLS[i][0], new JSONObject().put("error", String.valueOf(cause.getMessage())));
                        } catch (Exception ignored) { }
                    }
                }
                a.callJs("window.onQuotes", all.toString());
            });
        }

        @JavascriptInterface
        public void requestWeather(final String place) {
            try {
                String[] ll = place.split(",");
                double la = Double.parseDouble(ll[0]), lo = Double.parseDouble(ll[1]);
                if (la >= -90 && la <= 90 && lo >= -180 && lo <= 180) {
                    LAT = String.format(java.util.Locale.US, "%.4f", la);
                    LON = String.format(java.util.Locale.US, "%.4f", lo);
                }
            } catch (Exception ignored) {}
            pool.execute(() -> {
                try {
                    a.callJs("window.onWeather", fetchWeather().toString());
                } catch (Exception e) {
                    Log.w(TAG, "weather failed: " + e);
                    Diag.log("feed", "weather: " + e.getClass().getSimpleName());
                    a.callJs("window.onWeather", "{\"error\":true}");
                }
            });
        }

        @JavascriptInterface
        public void requestMedia() {
            a.ui.post(() -> {
                if (!a.mediaListening) a.initMedia(); else a.pushMedia();
            });
        }

        @JavascriptInterface
        public void mediaCommand(final String cmd) {
            a.ui.post(() -> a.mediaCommand(cmd));
        }

        /**
         * Opens the screen where notification access (needed for Now Playing) is turned on.
         * Answers window.onNotifAccess(false) when the TV has no such screen.
         */
        @JavascriptInterface
        public void openNotificationAccess() {
            a.ui.post(() -> {
                ComponentName cn = new ComponentName(a, MediaListener.class);
                Intent[] tries = Build.VERSION.SDK_INT >= 30 ? new Intent[]{
                        new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, cn.flattenToString()),
                        new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)}
                        : new Intent[]{new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)};
                for (Intent i : tries) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    if (i.resolveActivity(a.getPackageManager()) == null) continue;
                    try {
                        a.startActivity(i);
                        return;
                    } catch (Exception ignored) { }
                }
                a.js("window.onNotifAccess && window.onNotifAccess(false)");
            });
        }

        @JavascriptInterface
        public void openMusicApp() {
            a.ui.post(() -> {
                String pkg = a.current != null ? a.current.getPackageName() : null;
                if (pkg != null && a.launchPackage(pkg)) return;
                if (!a.launchPackage("com.spotify.tv.android")) a.launchPackage("com.spotify.music");
            });
        }

        @JavascriptInterface
        public void requestWatchNext() {
            pool.execute(() -> a.callJs("window.onWatchNext", WatchNext.read(a).toString()));
        }

        @JavascriptInterface
        public void openWatchNext(final String id) {
            a.ui.post(() -> WatchNext.open(a, id));
        }

        /** Shows the system permission prompt for reading the TV's Watch Next row. */
        @JavascriptInterface
        public void requestTvListingsPermission() {
            a.ui.post(() -> {
                if (Build.VERSION.SDK_INT >= 23) a.requestPermissions(new String[]{WatchNext.PERMISSION}, REQ_TV_LISTINGS);
            });
        }

        @JavascriptInterface
        public void requestLyrics(final String title, final String artist, final String album, final double durMs) {
            final String t = clip(title, 300), ar = clip(artist, 300), al = clip(album, 300);
            pool.execute(() -> a.callJs("window.onLyrics", Lyrics.fetch(t, ar, al, (long) durMs)));
        }

        @JavascriptInterface
        public void requestWatchlist() {
            a.ui.post(() -> {
                a.pushWatchlist();
                a.pushServerInfo();
            });
        }

        @JavascriptInterface
        public void watchSave(String json) {
            if (json == null || json.length() > 200_000) return;
            try {
                Watchlist.write(a, new JSONArray(json));
            } catch (Exception e) {
                Log.w(TAG, "watchSave: " + e);
            }
        }

        @JavascriptInterface
        public void openTitle(final String title, final String fallbackPkg) {
            if (title == null || title.length() > 200 || (fallbackPkg != null && !fallbackPkg.isEmpty() && !validPkg(fallbackPkg))) return;
            a.ui.post(() -> a.openTitle(title, fallbackPkg));
        }

        @JavascriptInterface
        public void launch(final String pkg) {
            if (!validPkg(pkg)) return;
            a.ui.post(() -> a.launchPackage(pkg));
        }

        /** Cricket and football scores (ESPN). Answers window.onScores. */
        @JavascriptInterface
        public void requestScores(final String optsJson) {
            pool.execute(() -> a.callJs("window.onScores", Scores.list(optsJson)));
        }

        /** Score summary for one match. Answers window.onScoreDetail. */
        @JavascriptInterface
        public void requestScoreDetail(final String sport, final String league, final String id) {
            pool.execute(() -> a.callJs("window.onScoreDetail", Scores.detail(sport, league, id)));
        }

        @JavascriptInterface
        public boolean hasBrowser() {
            return new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.espn.in/"))
                    .resolveActivity(a.getPackageManager()) != null;
        }

        /** Opens an ESPN match page in the TV's browser, if it has one. Only https links. */
        @JavascriptInterface
        public void openUrl(final String url) {
            if (url == null || url.length() > 500 || !url.startsWith("https://")) return;
            String host = android.net.Uri.parse(url).getHost();
            if (host == null || !(host.equals("espn.in") || host.endsWith(".espn.in") || host.equals("espn.com")
                    || host.endsWith(".espn.com") || host.endsWith(".espncricinfo.com"))) return;
            a.ui.post(() -> {
                try {
                    a.startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface
        public String searchCapabilities() {
            return a.voice.capabilities();
        }

        /** Opens the TV keyboard for the focused search box (it has its own mic key on Google TV). */
        @JavascriptInterface
        public void showKeyboard() {
            a.ui.post(() -> {
                InputMethodManager imm = (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null && a.web != null) {
                    a.web.requestFocus();
                    imm.showSoftInput(a.web, InputMethodManager.SHOW_IMPLICIT);
                }
            });
        }

        @JavascriptInterface
        public void hideKeyboard() {
            a.ui.post(() -> {
                InputMethodManager imm = (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null && a.web != null) imm.hideSoftInputFromWindow(a.web.getWindowToken(), 0);
            });
        }

        @JavascriptInterface
        public void voiceSearch() {
            a.ui.post(a.voice::start);
        }

        @JavascriptInterface
        public void searchEverywhere(final String q) {
            a.ui.post(() -> a.voice.searchEverywhere(clip(q, 200)));
        }

        /** The same Google voice search the remote's mic button opens. */
        @JavascriptInterface
        public void googleVoice() {
            a.ui.post(a.voice::googleVoice);
        }

        /** Movie and show search inside TV Home: answers window.onTitles. */
        @JavascriptInterface
        public void searchTitles(final String q, final boolean keepAll) {
            String v = clip(q, 120).trim();
            if (v.length() >= 2) TitleSearch.search(a, v, keepAll);
        }

        /** Opens offer o of title t from the last search (the page never passes a link). */
        @JavascriptInterface
        public boolean openTitle(final int t, final int o) {
            if (t < 0 || o < 0 || t > 50 || o > 50) return false;
            final boolean[] ok = {false};
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            a.ui.post(() -> { ok[0] = TitleSearch.open(a, t, o); done.countDown(); });
            try { done.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            return ok[0];
        }

        @JavascriptInterface
        public void searchNetflix(final String q) {
            a.ui.post(() -> a.voice.searchNetflix(clip(q, 200)));
        }

        @JavascriptInterface
        public void searchYouTube(final String q) {
            a.ui.post(() -> a.voice.searchYouTube(clip(q, 200)));
        }

        /** Returns false if SmartTube isn't installed; the page then falls back to YouTube. */
        @JavascriptInterface
        public boolean searchSmartTube(final String q) {
            final boolean[] ok = {false};
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            a.ui.post(() -> { ok[0] = a.voice.searchSmartTube(clip(q, 200)); done.countDown(); });
            try { done.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            return ok[0];
        }

        /** Opens title t of the last search in Nuvio, by its IMDb or TMDB id. */
        @JavascriptInterface
        public boolean openInNuvio(final int t) {
            if (t < 0 || t > 50) return false;
            final boolean[] ok = {false};
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            a.ui.post(() -> { ok[0] = TitleSearch.openNuvio(a, t); done.countDown(); });
            try { done.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            return ok[0];
        }

        @JavascriptInterface
        public void openSettings() {
            a.ui.post(() -> {
                try {
                    a.startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException ignored) { }
            });
        }

        /** Other home screens on the TV (the stock launcher), excluding this one and system fallbacks. */
        @JavascriptInterface
        public String getOtherHomes() {
            JSONArray arr = new JSONArray();
            try {
                PackageManager pm = a.getPackageManager();
                Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
                    ActivityInfo ai = ri.activityInfo;
                    if (ai == null || a.getPackageName().equals(ai.packageName)) continue;
                    if (ri.priority < 0 || ai.name.contains("FallbackHome")) continue;
                    JSONObject o = new JSONObject();
                    o.put("pkg", ai.packageName);
                    o.put("cls", ai.name);
                    o.put("label", String.valueOf(ri.loadLabel(pm)));
                    arr.put(o);
                }
            } catch (Exception ignored) { }
            return arr.toString();
        }

        /** Opens another home screen once; Home brings TV Home back. */
        @JavascriptInterface
        public void launchHome(final String pkg, final String cls) {
            // Only a home screen the system itself lists.
            try {
                boolean known = false;
                JSONArray homes = new JSONArray(getOtherHomes());
                for (int i = 0; i < homes.length(); i++) {
                    JSONObject o = homes.getJSONObject(i);
                    if (o.optString("pkg").equals(pkg) && o.optString("cls").equals(cls)) known = true;
                }
                if (!known) return;
            } catch (Exception e) {
                return;
            }
            HomeRedirectService.stockVisit = true;
            a.ui.post(() -> {
                Intent i = new Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_HOME)
                        .setComponent(new ComponentName(pkg, cls))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    a.startActivity(i);
                } catch (Exception e) {
                    a.launchPackage(pkg);
                }
            });
        }

        static boolean validPkg(String p) {
            return p != null && p.length() <= 255 && p.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+");
        }

        static String clip(String v, int max) {
            if (v == null) return "";
            return v.length() > max ? v.substring(0, max) : v;
        }
    }

    // ------------------------------------------------------------------ phone page host

    /** What the phone page may do on the TV. Called on the server's threads. */
    static final class LanHost implements WatchlistServer.Listener {
        private final HomeActivity a;

        LanHost(HomeActivity a) {
            this.a = a;
        }

        @Override
        public void onChanged() {
            a.ui.post(a::pushWatchlist);
        }

        @Override
        public String diag() {
            try {
                JSONObject o = new JSONObject(Diag.json(a, BuildConfigShim.version(a)));
                StringBuilder b = new StringBuilder();
                String[] keys = {"version", "device", "uptimeMin", "firstPaintMs", "worstStallMs", "javaHeapMb", "pssMb", "notifAccess"};
                for (String k : keys) b.append(k).append(": ").append(o.opt(k)).append('\n');
                JSONArray ev = o.optJSONArray("events");
                b.append("\nRecent problems (").append(ev == null ? 0 : ev.length()).append("):\n");
                if (ev != null) {
                    for (int i = ev.length() - 1; i >= 0; i--) {
                        JSONObject e = ev.getJSONObject(i);
                        b.append(e.optString("t")).append("  ").append(e.optString("kind")).append("  ")
                                .append(e.optString("msg"));
                        if (e.optInt("n") > 1) b.append("  x").append(e.optInt("n"));
                        b.append('\n');
                    }
                }
                if (o.has("lastCrash")) b.append("\nLast crash:\n").append(o.optString("lastCrash"));
                return b.toString();
            } catch (Exception e) {
                return "unavailable";
            }
        }

        @Override
        public void remote(String cmd) {
            if ("home".equals(cmd)) {
                a.ui.post(() -> {
                    Intent i = new Intent(a, HomeActivity.class).setAction(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { a.startActivity(i); } catch (Exception ignored) { }
                });
            } else {
                a.ui.post(() -> a.mediaCommand(cmd));
            }
        }

        @Override
        public void typeSearch(String text) {
            a.ui.post(() -> {
                Intent i = new Intent(a, HomeActivity.class).setAction(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { a.startActivity(i); } catch (Exception ignored) { }
                a.callJs("window.onRemoteSearch", text);
            });
        }

        @Override
        public List<String[]> apps() {
            List<String[]> out = new java.util.ArrayList<>();
            try {
                String json = a.appsJson;
                if (json == null) return out;
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    out.add(new String[]{o.optString("pkg"), o.optString("label")});
                }
                Collections.sort(out, (x, y) -> x[1].compareToIgnoreCase(y[1]));
            } catch (Exception ignored) { }
            return out;
        }

        @Override
        public boolean openApp(String pkg) {
            // Only apps in TV Home's own list.
            for (String[] x : apps()) {
                if (x[0].equals(pkg)) {
                    a.ui.post(() -> a.launchPackage(pkg));
                    return true;
                }
            }
            return false;
        }

        @Override
        public String nowPlaying() {
            MediaController c = a.current;
            if (c == null || c.getMetadata() == null) return "";
            MediaMetadata m = c.getMetadata();
            String t = m.getString(MediaMetadata.METADATA_KEY_TITLE), ar = m.getString(MediaMetadata.METADATA_KEY_ARTIST);
            if (t == null) return "";
            return ar == null ? t : t + " \u2014 " + ar;
        }

        @Override
        public String saveWallpaper(byte[] image) {
            String err = Wallpaper.save(a, image);
            if (err == null) a.callJs("window.onWallpaper", Wallpaper.currentUrl(a));
            else Diag.log("wallpaper", err);
            return err;
        }

        @Override
        public void clearWallpaper() {
            boolean had = Wallpaper.file(a).exists();
            Wallpaper.clear(a);
            Diag.log("wallpaper", "cleared from phone (" + (had ? "photo removed" : "no photo was set") + ")"
                    + (Wallpaper.file(a).exists() ? ", DELETE FAILED" : ""));
            a.callJs("window.onWallpaper", "");
        }
    }
}
