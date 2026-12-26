package com.tejas.tvhome;

import android.content.Context;

/** Version name without depending on the generated BuildConfig class. */
final class BuildConfigShim {
    private BuildConfigShim() { }

    static String version(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }
}
