package com.tejas.tvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.webkit.WebResourceResponse;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * A wallpaper photo uploaded from the phone page: decoded with subsampling (so a 12 MP photo
 * never sits in memory at full size), cropped to fill 1920x1080, saved as a JPEG and served
 * to the WebView at https://tvhome.assets/wall.jpg.
 */
final class Wallpaper {
    static final String URL = "https://tvhome.assets/wall.jpg";
    private static final int W = 1920, H = 1080;

    private Wallpaper() { }

    static File file(Context c) {
        return new File(c.getFilesDir(), "wallpaper.jpg");
    }

    /** URL with a version so the page reloads it after a change, or "" when none is set. */
    static String currentUrl(Context c) {
        File f = file(c);
        return f.exists() ? URL + "?v=" + f.lastModified() : "";
    }

    /** Returns null on success, or a short error. */
    static String save(Context c, byte[] data) {
        if (data == null || data.length < 100) return "empty";
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return "not an image";
        if ((long) o.outWidth * o.outHeight > 80_000_000L) return "too large";
        int sample = 1;
        while (o.outWidth / (sample * 2) >= W && o.outHeight / (sample * 2) >= H) sample *= 2;
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        d.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap src = BitmapFactory.decodeByteArray(data, 0, data.length, d);
        if (src == null) return "decode failed";
        Bitmap out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        float scale = Math.max((float) W / src.getWidth(), (float) H / src.getHeight());
        Matrix m = new Matrix();
        m.setScale(scale, scale);
        m.postTranslate((W - src.getWidth() * scale) / 2f, (H - src.getHeight() * scale) / 2f);
        new Canvas(out).drawBitmap(src, m, new Paint(Paint.FILTER_BITMAP_FLAG));
        src.recycle();
        File tmp = new File(c.getFilesDir(), "wallpaper.tmp");
        try (FileOutputStream fo = new FileOutputStream(tmp)) {
            out.compress(Bitmap.CompressFormat.JPEG, 86, fo);
        } catch (Exception e) {
            return "save failed";
        } finally {
            out.recycle();
        }
        if (!tmp.renameTo(file(c))) return "save failed";
        return null;
    }

    static void clear(Context c) {
        //noinspection ResultOfMethodCallIgnored
        file(c).delete();
        //noinspection ResultOfMethodCallIgnored
        new File(c.getFilesDir(), "wallpaper.tmp").delete();
    }

    static WebResourceResponse serve(Context c, String url) {
        if (url == null || !url.startsWith(URL)) return null;
        File f = file(c);
        if (!f.exists()) return null;
        try {
            WebResourceResponse r = new WebResourceResponse("image/jpeg", null, new FileInputStream(f));
            Map<String, String> h = new HashMap<>();
            h.put("Cache-Control", "public, max-age=31536000, immutable");
            h.put("Access-Control-Allow-Origin", "*");
            r.setResponseHeaders(h);
            return r;
        } catch (Exception e) {
            return null;
        }
    }
}
