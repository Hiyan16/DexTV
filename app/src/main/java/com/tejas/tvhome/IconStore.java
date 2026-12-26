package com.tejas.tvhome;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.webkit.WebResourceResponse;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.regex.Pattern;

/**
 * App banners and icons as PNG files on disk, served to the WebView from a virtual URL.
 *
 * 1.2 sent every image to the page as a base64 data URI inside the app-list JSON. That meant
 * encoding every icon at each start and pushing a large string through the JS bridge. Now each
 * image is drawn once per app version, and the page loads it like a normal image, which the
 * WebView also caches.
 */
final class IconStore {
    /** Virtual origin; intercepted in shouldInterceptRequest, never hits the network. */
    static final String BASE = "https://tvhome.assets/img/";
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9._-]{1,200}\\.png");

    private final File dir;
    private final PackageManager pm;

    IconStore(Context context) {
        dir = new File(context.getCacheDir(), "icons");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        pm = context.getPackageManager();
    }

    /** Result for one app: the URL and whether it is a 16:9 banner (true) or a square icon. */
    static final class Art {
        final String url;
        final boolean banner;

        Art(String url, boolean banner) {
            this.url = url;
            this.banner = banner;
        }
    }

    /** Returns the cached image for this app, drawing it first if this app version has none yet. */
    Art get(ResolveInfo ri) {
        ActivityInfo ai = ri.activityInfo;
        String stem = ai.packageName + "_" + versionStamp(ai.packageName);
        File b = new File(dir, stem + "_b.png");
        if (b.exists()) return new Art(BASE + b.getName(), true);
        File i = new File(dir, stem + "_i.png");
        if (i.exists()) return new Art(BASE + i.getName(), false);

        deleteOldVersions(ai.packageName, stem);
        Drawable banner = null;
        try {
            banner = pm.getActivityBanner(new ComponentName(ai.packageName, ai.name));
            if (banner == null) banner = pm.getApplicationBanner(ai.packageName);
        } catch (Exception ignored) {
            // No banner: use the icon.
        }
        if (banner != null && write(banner, 320, 180, b)) return new Art(BASE + b.getName(), true);
        if (write(ri.loadIcon(pm), 192, 192, i)) return new Art(BASE + i.getName(), false);
        return null;
    }

    /**
     * A single-colour version of the app icon for the Minimal layout, or null.
     * kind "mono": Android 13+ themed-icon layer (a clean glyph; the page fills it with one colour).
     * kind "fg": the adaptive icon's foreground layer (logo without its background square).
     * kind "full": an old-style icon; the page shows it in greyscale.
     */
    static final class Mono {
        final String url;
        final String kind;

        Mono(String url, String kind) {
            this.url = url;
            this.kind = kind;
        }
    }

    Mono mono(ResolveInfo ri) {
        ActivityInfo ai = ri.activityInfo;
        String stem = ai.packageName + "_" + versionStamp(ai.packageName);
        for (String kind : new String[]{"mono", "fg", "full"}) {
            File f = new File(dir, stem + "_m" + kind + ".png");
            if (f.exists()) return new Mono(BASE + f.getName(), kind);
        }
        Drawable icon;
        try {
            icon = ri.loadIcon(pm);
        } catch (Exception e) {
            return null;
        }
        if (icon == null) return null;
        String kind = "full";
        Drawable layer = icon;
        if (Build.VERSION.SDK_INT >= 26 && icon instanceof AdaptiveIconDrawable) {
            AdaptiveIconDrawable a = (AdaptiveIconDrawable) icon;
            Drawable m = Build.VERSION.SDK_INT >= 33 ? a.getMonochrome() : null;
            if (m != null) {
                layer = m;
                kind = "mono";
            } else if (a.getForeground() != null) {
                layer = a.getForeground();
                kind = "fg";
            }
        }
        File out = new File(dir, stem + "_m" + kind + ".png");
        boolean ok = "full".equals(kind) ? write(layer, 192, 192, out) : writeAdaptiveLayer(layer, 192, out);
        return ok ? new Mono(BASE + out.getName(), kind) : null;
    }

    /** Adaptive-icon layers are 108 units with the visible part in the middle 72: draw that middle. */
    private static boolean writeAdaptiveLayer(Drawable d, int size, File out) {
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        int pad = Math.round(size * 0.25f);
        d.setBounds(-pad, -pad, size + pad, size + pad);
        d.draw(c);
        File tmp = new File(out.getPath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        return tmp.renameTo(out);
    }

    /** For WebViewClient.shouldInterceptRequest. Returns null for any URL that isn't ours. */
    WebResourceResponse serve(String url) {
        if (url == null || !url.startsWith(BASE)) return null;
        String name = url.substring(BASE.length());
        int q = name.indexOf('?');
        if (q >= 0) name = name.substring(0, q);
        if (!SAFE_NAME.matcher(name).matches()) return null;
        File f = new File(dir, name);
        try {
            // File names carry the app's version, so the WebView may keep them for good.
            java.util.Map<String, String> h = new java.util.HashMap<>();
            h.put("Cache-Control", "public, max-age=31536000, immutable");
            return new WebResourceResponse("image/png", null, 200, "OK", h, new FileInputStream(f));
        } catch (Exception e) {
            return null;
        }
    }

    private String versionStamp(String pkg) {
        try {
            return Long.toString(pm.getPackageInfo(pkg, 0).lastUpdateTime, 36);
        } catch (Exception e) {
            return "0";
        }
    }

    /** Removes this app's images from older app versions. Names are pkg_version_kind.png. */
    private void deleteOldVersions(String pkg, String currentStem) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            int kindAt = n.lastIndexOf('_');
            int verAt = kindAt > 0 ? n.lastIndexOf('_', kindAt - 1) : -1;
            if (verAt <= 0 || !n.substring(0, verAt).equals(pkg)) continue;
            if (n.startsWith(currentStem + "_")) continue;
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static boolean write(Drawable d, int maxW, int maxH, File out) {
        if (d == null) return false;
        float w = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : maxW;
        float h = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : maxH;
        float scale = Math.min(1f, Math.min(maxW / w, maxH / h));
        int outW = Math.max(1, Math.round(w * scale));
        int outH = Math.max(1, Math.round(h * scale));
        Bitmap bmp;
        if (d instanceof BitmapDrawable && ((BitmapDrawable) d).getBitmap() != null && scale == 1f) {
            bmp = ((BitmapDrawable) d).getBitmap();
        } else {
            bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, outW, outH);
            d.draw(c);
        }
        File tmp = new File(out.getPath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        return tmp.renameTo(out);
    }
}
