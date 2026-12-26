package com.tejas.tvhome;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Set;

/**
 * Movie and show search inside TV Home (v1.21), from JustWatch's public GraphQL feed for India:
 * matching titles, the apps that stream each one, and an Android TV link that opens the title
 * in that app. JustWatch's feed is unofficial, so every failure is logged to Diagnostics and the
 * page keeps working without it.
 *
 * The page never hands a link back: it names a result by number, and the link is taken from the
 * last answer stored here, so the page can't make TV Home start an arbitrary intent.
 */
final class TitleSearch {
    private static final String API = "https://apis.justwatch.com/graphql";
    private static final String IMG = "https://images.justwatch.com";
    private static final String QUERY =
            "query S($f:TitleFilter!,$c:Country!,$l:Language!){popularTitles(country:$c,filter:$f,first:8,sortBy:POPULAR){edges{node{"
            + "objectType content(country:$c,language:$l){externalIds{imdbId tmdbId} title originalReleaseYear posterUrl(profile:S166,format:JPG)} "
            + "offers(country:$c,platform:WEB,filter:{bestOnly:true}){monetizationType standardWebURL "
            + "atv:deeplinkURL(platform:ANDROID_TV) package{clearName technicalName}}}}}}";

    private static final Object LOCK = new Object();
    private static JSONArray last = new JSONArray();
    private static int seq;

    private TitleSearch() {}

    /** Runs off the UI thread; answers window.onTitles({q, items|error}). */
    /** Nuvio (NuvioTV) package names. It opens titles from nuvio://imdb/{movie|series}/tt… or nuvio://tmdb/{movie|tv}/id. */
    static final String[] NUVIO = {"com.nuvio.tv", "com.nuvio.app"};

    static void search(final HomeActivity a, final String q, final boolean keepAll) {
        final int mine;
        synchronized (LOCK) { mine = ++seq; }
        HomeActivity.pool.execute(() -> {
            JSONObject out = new JSONObject();
            try {
                out.put("q", q);
                JSONArray items = fetch(q, keepAll);
                synchronized (LOCK) {
                    if (mine != seq) return; // a newer search has started
                    last = items;
                }
                out.put("items", strip(items));
            } catch (Exception e) {
                Diag.log("titles", "JustWatch search failed: " + e.getClass().getSimpleName() + " " + e.getMessage());
                try { out.put("error", "Couldn't reach the movie and show search."); } catch (Exception ignored) {}
            }
            a.callJs("onTitles", out.toString());
        });
    }

    private static JSONArray fetch(String q, boolean keepAll) throws Exception {
        JSONObject vars = new JSONObject()
                .put("f", new JSONObject().put("searchQuery", q))
                .put("c", "IN").put("l", "en");
        String body = new JSONObject().put("query", QUERY).put("variables", vars).toString();
        HttpURLConnection c = (HttpURLConnection) new URL(API).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 Chrome/120 Safari/537.36");
        StringBuilder sb = new StringBuilder();
        try {
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null && sb.length() < 2_000_000) sb.append(line);
            r.close();
        } finally {
            c.disconnect();
        }
        return parse(new JSONObject(sb.toString()), keepAll);
    }

    /** Keeps titles that can be watched somewhere, one offer per app, subscriptions and free first. */
    static JSONArray parse(JSONObject root, boolean keepAll) throws Exception {
        JSONArray edges = root.getJSONObject("data").getJSONObject("popularTitles").getJSONArray("edges");
        JSONArray items = new JSONArray();
        for (int i = 0; i < edges.length(); i++) {
            JSONObject n = edges.getJSONObject(i).getJSONObject("node");
            JSONObject ct = n.optJSONObject("content");
            if (ct == null) continue;
            JSONArray offers = n.optJSONArray("offers");
            JSONArray best = new JSONArray(), paid = new JSONArray();
            Set<String> seen = new HashSet<>();
            if (offers != null) for (int j = 0; j < offers.length(); j++) {
                JSONObject o = offers.getJSONObject(j);
                String kind = o.optString("monetizationType");
                if ("CINEMA".equals(kind)) continue;
                String link = o.isNull("atv") ? "" : o.optString("atv");
                if (!link.startsWith("intent://") && !link.startsWith("https://")) continue;
                JSONObject pkg = o.optJSONObject("package");
                if (pkg == null) continue;
                String tech = pkg.optString("technicalName");
                String key = tech.replace("withads", "");
                if (key.equals("amazon")) key = "amazonprimevideo"; // Prime rentals open the same app
                if (!seen.add(key + ("RENT".equals(kind) || "BUY".equals(kind) ? "$" : ""))) continue;
                boolean buy = "RENT".equals(kind) || "BUY".equals(kind);
                JSONObject off = new JSONObject()
                        .put("name", pkg.optString("clearName").replace(" with Ads", ""))
                        .put("kind", buy ? ("RENT".equals(kind) ? "Rent" : "Buy") : "FREE".equals(kind) || "ADS".equals(kind) ? "Free" : "")
                        .put("link", link)
                        .put("pkg", packageOf(link));
                (buy ? paid : best).put(off);
            }
            for (int j = 0; j < paid.length(); j++) {
                // Skip a rental from an app that already streams it on the plan.
                JSONObject p = paid.getJSONObject(j);
                boolean dup = false;
                for (int k = 0; k < best.length(); k++) {
                    JSONObject b = best.getJSONObject(k);
                    if (b.optString("name").equals(p.optString("name"))
                            || (!p.optString("pkg").isEmpty() && b.optString("pkg").equals(p.optString("pkg")))) dup = true;
                }
                if (!dup) best.put(p);
            }
            JSONObject ext = ct.optJSONObject("externalIds");
            String imdb = ext == null || ext.isNull("imdbId") ? "" : ext.optString("imdbId");
            String tmdb = ext == null || ext.isNull("tmdbId") ? "" : ext.optString("tmdbId");
            if (!imdb.matches("tt\\d{3,12}")) imdb = "";
            if (!tmdb.matches("\\d{1,10}")) tmdb = "";
            // With Nuvio, a title that no Indian app streams is still worth showing.
            if (best.length() == 0 && !(keepAll && (!imdb.isEmpty() || !tmdb.isEmpty()))) continue;
            String poster = ct.isNull("posterUrl") ? "" : ct.optString("posterUrl");
            items.put(new JSONObject()
                    .put("title", ct.optString("title"))
                    .put("year", ct.optInt("originalReleaseYear", 0))
                    .put("type", "SHOW".equals(n.optString("objectType")) ? "Show" : "Movie")
                    .put("poster", poster.startsWith("/poster/") ? IMG + poster : "")
                    .put("offers", best)
                    .put("imdb", imdb).put("tmdb", tmdb));
        }
        return items;
    }

    /** The page gets everything except the links. */
    private static JSONArray strip(JSONArray items) throws Exception {
        JSONArray out = new JSONArray(items.toString());
        for (int i = 0; i < out.length(); i++) {
            JSONArray offs = out.getJSONObject(i).getJSONArray("offers");
            for (int j = 0; j < offs.length(); j++) offs.getJSONObject(j).remove("link");
        }
        return out;
    }

    static String packageOf(String link) {
        int p = link.indexOf(";package=");
        if (p < 0) return "";
        int e = link.indexOf(';', p + 9);
        return e < 0 ? "" : link.substring(p + 9, e);
    }

    /** Opens result t, offer o. Falls back to opening the app itself. Returns false if nothing opened. */
    static boolean open(HomeActivity a, int t, int o) {
        String link, pkg, name;
        synchronized (LOCK) {
            JSONObject off = last.optJSONObject(t) == null ? null : last.optJSONObject(t).optJSONArray("offers").optJSONObject(o);
            if (off == null) return false;
            link = off.optString("link");
            pkg = off.optString("pkg");
            name = off.optString("name");
        }
        Intent i = toIntent(link);
        if (i != null) {
            try {
                a.startActivity(i);
                Diag.log("titles", "opened " + name + " link");
                return true;
            } catch (ActivityNotFoundException | SecurityException e) {
                Diag.log("titles", name + " link not handled: " + e.getClass().getSimpleName());
            }
        }
        if (!pkg.isEmpty() && a.launchPackage(pkg)) {
            Diag.log("titles", "opened " + name + " app (link failed)");
            return true;
        }
        Diag.log("titles", "couldn't open " + name);
        return false;
    }

    static boolean openNuvio(HomeActivity a, int t) {
        String imdb, tmdb, type, title;
        synchronized (LOCK) {
            JSONObject it = last.optJSONObject(t);
            if (it == null) return false;
            imdb = it.optString("imdb"); tmdb = it.optString("tmdb"); type = it.optString("type"); title = it.optString("title");
        }
        String pkg = Voice.installed(a.getPackageManager(), NUVIO);
        if (pkg == null || (imdb.isEmpty() && tmdb.isEmpty())) return false;
        boolean show = "Show".equals(type);
        String uri = !imdb.isEmpty() ? "nuvio://imdb/" + (show ? "series" : "movie") + "/" + imdb
                : "nuvio://tmdb/" + (show ? "tv" : "movie") + "/" + tmdb;
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Diag.log("titles", "opened " + title + " in Nuvio");
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Diag.log("titles", "Nuvio refused the link: " + e.getClass().getSimpleName());
            return false;
        }
    }

    /** A view intent built from JustWatch's link, with nothing in it that could reach a private component. */
    static Intent toIntent(String link) {
        try {
            Intent src = link.startsWith("intent://") ? Intent.parseUri(link, Intent.URI_INTENT_SCHEME) : new Intent(Intent.ACTION_VIEW, Uri.parse(link));
            Uri data = src.getData();
            if (data == null || data.getScheme() == null) return null;
            String s = data.getScheme().toLowerCase();
            if (s.equals("file") || s.equals("content") || s.equals("javascript") || s.equals("intent")) return null;
            Intent i = new Intent(Intent.ACTION_VIEW, data);
            if (src.getPackage() != null && src.getPackage().matches("[A-Za-z0-9_.]{3,100}")) i.setPackage(src.getPackage());
            String source = src.getStringExtra("source");
            if (source != null && source.length() < 20) i.putExtra("source", source); // Netflix's partner id
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return i;
        } catch (Exception e) {
            return null;
        }
    }
}
