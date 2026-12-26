package com.tejas.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.util.HashSet;
import java.util.Set;

/**
 * Keeps TV Home as the home screen on Google TV, whose own launcher ignores set-home-activity.
 *
 * 1. The remote's Home button opens TV Home (where the firmware passes the key to accessibility services).
 * 2. Fallback: whenever the stock home screen comes to the front, TV Home is opened over it.
 *
 * The "Stock Home" tile starts a visit to the stock launcher: while it lasts, (2) is paused, so Google TV
 * stays on screen and its apps open normally. Pressing Home ends the visit.
 */
public class HomeRedirectService extends AccessibilityService {

    /** Set by the Stock Home tile; cleared when TV Home comes back or Home is pressed. */
    static volatile boolean stockVisit = false;

    private ScoreWatcher scores;

    /**
     * Set when TV Home hands a search to Google TV. Google TV shows its search results inside its own
     * launcher package, which (2) would otherwise treat as the stock home screen and close at once.
     * Ends when another app opens (a title was picked), when TV Home returns, or after 15 minutes.
     */
    static volatile long searchVisitUntil = 0;

    static void startSearchVisit() {
        searchVisitUntil = android.os.SystemClock.uptimeMillis() + 15 * 60_000;
        traceUntil = android.os.SystemClock.uptimeMillis() + 20_000;
    }

    /** For 20 s after a search hand-off, every screen change goes to Diagnostics, to see where search goes. */
    private static volatile long traceUntil = 0;

    private final Set<String> stockHomeClasses = new HashSet<>();
    private final Set<String> stockHomePackages = new HashSet<>();

    @Override
    protected void onServiceConnected() {
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            info.notificationTimeout = 0;
            setServiceInfo(info);
        }
        loadStockHomes();
        scores = new ScoreWatcher(this);
        scores.start();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (scores != null) scores.stop();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (scores != null) scores.stop();
        super.onDestroy();
    }

    private void loadStockHomes() {
        stockHomeClasses.clear();
        stockHomePackages.clear();
        try {
            Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            for (ResolveInfo ri : getPackageManager().queryIntentActivities(q, 0)) {
                ActivityInfo ai = ri.activityInfo;
                if (ai == null || getPackageName().equals(ai.packageName)) continue;
                if (ri.priority < 0 || ai.name.contains("FallbackHome")) continue;
                stockHomePackages.add(ai.packageName);
                stockHomeClasses.add(ai.name);
            }
        } catch (Exception ignored) { }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence p = event.getPackageName();
        CharSequence c = event.getClassName();
        if (p == null) return;
        String pkg = p.toString();
        String cls = c == null ? "" : c.toString();

        if (pkg.equals(getPackageName())) {
            if (android.os.SystemClock.uptimeMillis() < traceUntil) Diag.log("trace", "back in TV Home");
            stockVisit = false;
            searchVisitUntil = 0;
            return;
        }
        if (stockHomePackages.isEmpty()) loadStockHomes();
        if (android.os.SystemClock.uptimeMillis() < traceUntil) {
            Diag.log("trace", pkg + " / " + cls.substring(cls.lastIndexOf('.') + 1));
        }
        boolean searching = android.os.SystemClock.uptimeMillis() < searchVisitUntil;
        if (searching && !stockHomePackages.contains(pkg) && !isSystemWindow(pkg)) {
            searchVisitUntil = 0; // a title or app was opened from the search results
            searching = false;
        }
        boolean isStockHome = stockHomeClasses.contains(cls)
                || (stockHomePackages.contains(pkg) && cls.endsWith(".HomeActivity"));
        if (isStockHome && !stockVisit && !searching) {
            Diag.log("home", "stock home shown (" + cls.substring(cls.lastIndexOf('.') + 1) + "), back to TV Home");
            openTvHome();
        }
    }

    /** Overlays that pass over any app: the keyboard, the system bar, Google's voice and search panels. */
    private static boolean isSystemWindow(String pkg) {
        return pkg.equals("android") || pkg.startsWith("com.android.systemui") || pkg.contains("inputmethod")
                || pkg.equals("com.google.android.katniss") || pkg.equals("com.google.android.tvrecommendations")
                || pkg.contains(".leanbackkeyboard") || pkg.equals("com.google.android.gms");
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event.getKeyCode() != KeyEvent.KEYCODE_HOME) return false;
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
            stockVisit = false;
            searchVisitUntil = 0;
            openTvHome();
        }
        return true;
    }

    private void openTvHome() {
        try {
            Intent i = new Intent(this, HomeActivity.class)
                    .setAction(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(i);
        } catch (Exception ignored) { }
    }

    @Override
    public void onInterrupt() { }
}
