package com.tejas.tvhome;

import android.content.Context;
import android.content.Intent;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HDMI and other pass-through inputs, when the TV lists them through the TV Input Framework.
 * Opening one asks the TV's own Live TV app to show it. Many TVs list none, and then the
 * switcher stays hidden.
 */
final class TvInputs {
    private TvInputs() { }

    static String list(Context c) {
        JSONArray arr = new JSONArray();
        if (Build.VERSION.SDK_INT < 21) return arr.toString();
        try {
            TvInputManager m = (TvInputManager) c.getSystemService(Context.TV_INPUT_SERVICE);
            if (m == null) return arr.toString();
            for (TvInputInfo i : m.getTvInputList()) {
                if (!i.isPassthroughInput()) continue;
                if (Build.VERSION.SDK_INT >= 24 && i.isHidden(c)) continue;
                int t = i.getType();
                String kind = t == TvInputInfo.TYPE_HDMI ? "hdmi" : t == TvInputInfo.TYPE_COMPONENT ? "component"
                        : t == TvInputInfo.TYPE_COMPOSITE ? "av" : "other";
                CharSequence label = Build.VERSION.SDK_INT >= 24 ? i.loadCustomLabel(c) : null;
                if (label == null || label.length() == 0) label = i.loadLabel(c);
                JSONObject o = new JSONObject();
                o.put("id", i.getId());
                o.put("label", String.valueOf(label));
                o.put("kind", kind);
                arr.put(o);
            }
        } catch (Exception e) {
            Diag.log("inputs", "list failed: " + e.getClass().getSimpleName());
        }
        return arr.toString();
    }

    /** Only ids the TV itself reports are opened. */
    static boolean open(Context c, String id) {
        if (id == null || id.length() > 300 || !list(c).contains(JSONObject.quote(id))) return false;
        try {
            Uri u = TvContract.buildChannelUriForPassthroughInput(id);
            Intent i = new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception e) {
            Diag.log("inputs", "open failed: " + e.getClass().getSimpleName());
            return false;
        }
    }
}
