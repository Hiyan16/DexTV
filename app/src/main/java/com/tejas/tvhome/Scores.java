package com.tejas.tvhome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;

/**
 * Cricket and football scores from ESPN's public JSON feeds (unofficial, no key).
 * list(): followed matches around today, compact. detail(): the score summary for one match.
 * All network work; call off the main thread.
 */
final class Scores {
    private static final String CRICKET_HEADER =
            "https://site.web.api.espn.com/apis/v2/scoreboard/header?sport=cricket&lang=en&region=in";
    private static final String CRICKET_SUMMARY =
            "https://site.web.api.espn.com/apis/site/v2/sports/cricket/%s/summary?event=%s";
    private static final String SOCCER_BOARD = "https://site.api.espn.com/apis/site/v2/sports/soccer/%s/scoreboard";
    private static final String SOCCER_SUMMARY = "https://site.api.espn.com/apis/site/v2/sports/soccer/%s/summary?event=%s";

    private Scores() { }

    private static boolean safe(String s) {
        return s != null && s.matches("[A-Za-z0-9._-]{1,40}");
    }

    /** opts: {intl: cricket internationals, soccer: league slugs such as "eng.1", "esp.1", "uefa.champions"}. */
    static String list(String optsJson) {
        JSONObject out = new JSONObject();
        JSONArray all = new JSONArray();
        try {
            JSONObject opts = new JSONObject(optsJson == null || optsJson.isEmpty() ? "{}" : optsJson);
            List<Future<JSONArray>> jobs = new ArrayList<>();
            boolean cricket = opts.optBoolean("intl");
            if (cricket) jobs.add(HomeActivity.QUOTE_POOL.submit(() -> cricketList(opts)));
            JSONArray soc = opts.optJSONArray("soccer");
            if (soc != null) for (int i = 0; i < soc.length(); i++) {
                final String lg = soc.optString(i);
                if (safe(lg)) jobs.add(HomeActivity.QUOTE_POOL.submit(() -> soccerList(lg)));
            }
            int failed = 0;
            for (Future<JSONArray> f : jobs) {
                try {
                    JSONArray a = f.get();
                    for (int i = 0; i < a.length(); i++) all.put(a.get(i));
                } catch (Exception e) {
                    failed++;
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    Diag.log("feed", "scores: " + c.getClass().getSimpleName() + " " + c.getMessage());
                }
            }
            out.put("matches", all);
            out.put("ok", jobs.isEmpty() || failed < jobs.size());
            out.put("at", System.currentTimeMillis());
        } catch (Exception e) {
            try { out.put("ok", false); } catch (Exception ignored) { }
        }
        return out.toString();
    }

    private static boolean isIndia(String name) {
        return name != null && (name.equals("India") || name.startsWith("India "));
    }

    private static JSONArray cricketList(JSONObject opts) throws Exception {
        JSONArray res = new JSONArray();
        JSONObject d = new JSONObject(HomeActivity.httpGet(CRICKET_HEADER));
        JSONArray sports = d.optJSONArray("sports");
        if (sports == null) return res;
        for (int s = 0; s < sports.length(); s++) {
            JSONArray leagues = sports.getJSONObject(s).optJSONArray("leagues");
            if (leagues == null) continue;
            for (int l = 0; l < leagues.length(); l++) {
                JSONObject lg = leagues.getJSONObject(l);
                String lgId = lg.optString("id");
                JSONArray evs = lg.optJSONArray("events");
                if (evs == null) continue;
                for (int i = 0; i < evs.length(); i++) {
                    JSONObject e = evs.getJSONObject(i);
                    JSONArray cs = e.optJSONArray("competitors");
                    if (cs == null || cs.length() < 2) continue;
                    String state = e.optString("status");
                    boolean india = isIndia(cs.getJSONObject(0).optString("displayName")) || isIndia(cs.getJSONObject(1).optString("displayName"));
                    // International matches only (ESPN class: T20I, ODI, Test, women's internationals).
                    JSONObject cls = e.optJSONObject("class");
                    String intl = cls == null ? "0" : cls.optString("internationalClassId", "0");
                    if (intl.isEmpty() || "0".equals(intl)) continue;
                    String tag = india ? "india" : "intl";
                    JSONObject m = new JSONObject();
                    m.put("sport", "cricket");
                    m.put("league", lgId);
                    m.put("leagueName", lg.optString("name"));
                    m.put("tag", tag);
                    m.put("id", e.optString("id"));
                    m.put("state", state);
                    m.put("status", e.optString("summary"));
                    m.put("date", e.optString("date"));
                    m.put("link", e.optString("link"));
                    JSONArray teams = new JSONArray();
                    for (int c = 0; c < cs.length(); c++) {
                        JSONObject t = cs.getJSONObject(c), o = new JSONObject();
                        o.put("n", t.optString("displayName"));
                        o.put("a", t.optString("abbreviation"));
                        o.put("score", t.optString("score"));
                        o.put("logo", t.optString("logo"));
                        o.put("win", t.optBoolean("winner"));
                        teams.put(o);
                    }
                    m.put("teams", teams);
                    res.put(m);
                }
            }
        }
        return res;
    }

    private static JSONArray soccerList(String lg) throws Exception {
        JSONArray res = new JSONArray();
        JSONObject d = new JSONObject(HomeActivity.httpGet(String.format(SOCCER_BOARD, lg)));
        String lgName = "";
        JSONArray leagues = d.optJSONArray("leagues");
        if (leagues != null && leagues.length() > 0) lgName = leagues.getJSONObject(0).optString("abbreviation");
        JSONArray evs = d.optJSONArray("events");
        if (evs == null) return res;
        for (int i = 0; i < evs.length(); i++) {
            JSONObject e = evs.getJSONObject(i);
            JSONObject comp = e.getJSONArray("competitions").getJSONObject(0);
            JSONObject st = e.optJSONObject("status");
            JSONObject type = st == null ? null : st.optJSONObject("type");
            JSONObject m = new JSONObject();
            m.put("sport", "soccer");
            m.put("league", lg);
            m.put("leagueName", lgName);
            m.put("tag", lg);
            m.put("id", e.optString("id"));
            m.put("state", type == null ? "pre" : type.optString("state"));
            m.put("status", type == null ? "" : type.optString("shortDetail"));
            m.put("clock", st == null ? "" : st.optString("displayClock"));
            m.put("date", e.optString("date"));
            JSONArray links = e.optJSONArray("links");
            if (links != null && links.length() > 0) m.put("link", links.getJSONObject(0).optString("href"));
            JSONArray cs = comp.getJSONArray("competitors");
            JSONArray teams = new JSONArray();
            // Home team first.
            for (int pass = 0; pass < 2; pass++) for (int c = 0; c < cs.length(); c++) {
                JSONObject t = cs.getJSONObject(c);
                boolean home = "home".equals(t.optString("homeAway"));
                if ((pass == 0) != home) continue;
                JSONObject team = t.optJSONObject("team"), o = new JSONObject();
                o.put("n", team == null ? "" : team.optString("shortDisplayName", team.optString("displayName")));
                o.put("a", team == null ? "" : team.optString("abbreviation"));
                o.put("score", t.optString("score"));
                o.put("logo", team == null ? "" : team.optString("logo"));
                o.put("win", t.optBoolean("winner"));
                teams.put(o);
            }
            m.put("teams", teams);
            res.put(m);
        }
        return res;
    }

    // ------------------------------------------------------------------ detail

    static String detail(String sport, String league, String id) {
        JSONObject out = new JSONObject();
        try {
            out.put("id", id);
            if (!safe(league) || !safe(id)) throw new Exception("bad id");
            if ("cricket".equals(sport)) cricketDetail(league, id, out);
            else soccerDetail(league, id, out);
            out.put("ok", true);
        } catch (Exception e) {
            Diag.log("feed", "score detail: " + e.getClass().getSimpleName() + " " + e.getMessage());
            try { out.put("ok", false); } catch (Exception ignored) { }
        }
        return out.toString();
    }

    private static JSONObject stats(JSONObject statsObj) {
        JSONObject m = new JSONObject();
        if (statsObj == null) return m;
        JSONArray cats = statsObj.optJSONArray("categories");
        if (cats == null) return m;
        for (int c = 0; c < cats.length(); c++) {
            JSONArray ss = cats.optJSONObject(c).optJSONArray("stats");
            if (ss == null) continue;
            for (int i = 0; i < ss.length(); i++) {
                JSONObject s = ss.optJSONObject(i);
                try { m.put(s.optString("name"), s.optString("displayValue")); } catch (Exception ignored) { }
            }
        }
        return m;
    }

    private static void cricketDetail(String league, String id, JSONObject out) throws Exception {
        JSONObject d = new JSONObject(HomeActivity.httpGet(String.format(CRICKET_SUMMARY, league, id)));
        JSONObject comp = d.getJSONObject("header").getJSONArray("competitions").getJSONObject(0);
        JSONObject status = comp.optJSONObject("status");
        out.put("status", status == null ? "" : status.optString("summary"));
        out.put("state", status == null ? "" : status.optJSONObject("type") == null ? "" : status.getJSONObject("type").optString("state"));
        out.put("title", d.getJSONObject("header").optString("description"));
        JSONArray notes = d.optJSONArray("notes");
        if (notes != null) for (int i = 0; i < notes.length(); i++) {
            JSONObject n = notes.optJSONObject(i);
            if ("toss".equals(n.optString("type"))) out.put("toss", n.optString("text").replace(" ,", ","));
        }
        // Innings totals, in batting order.
        JSONArray innings = new JSONArray();
        JSONArray cs = comp.getJSONArray("competitors");
        List<JSONObject> rows = new ArrayList<>();
        for (int c = 0; c < cs.length(); c++) {
            JSONObject t = cs.getJSONObject(c);
            JSONObject team = t.optJSONObject("team");
            JSONArray ls = t.optJSONArray("linescores");
            if (ls == null) continue;
            for (int i = 0; i < ls.length(); i++) {
                JSONObject l = ls.getJSONObject(i);
                JSONObject st = stats(l.optJSONObject("statistics"));
                if (st.length() == 0 && l.optInt("runs") == 0 && !l.optBoolean("isBatting")) continue;
                JSONObject o = new JSONObject();
                o.put("period", l.optInt("period"));
                o.put("team", team == null ? "" : team.optString("displayName"));
                o.put("a", team == null ? "" : team.optString("abbreviation"));
                o.put("runs", l.optInt("runs"));
                o.put("wkts", l.optInt("wickets"));
                o.put("overs", l.optString("overs"));
                o.put("target", l.optInt("target"));
                o.put("batting", l.optBoolean("isBatting"));
                o.put("rr", st.optString("runRate"));
                o.put("ballLimit", st.optInt("ballLimit", 0));
                o.put("balls", st.optInt("balls", 0));
                rows.add(o);
            }
        }
        java.util.Collections.sort(rows, (x, y) -> x.optInt("period") - y.optInt("period"));
        for (JSONObject r : rows) innings.put(r);
        out.put("innings", innings);

        // Players: batting and bowling per innings, plus who's on strike and bowling now.
        JSONArray bats = new JSONArray(), bowls = new JSONArray();
        JSONArray rosters = d.optJSONArray("rosters");
        if (rosters != null) for (int r = 0; r < rosters.length(); r++) {
            JSONObject ro = rosters.getJSONObject(r);
            JSONObject team = ro.optJSONObject("team");
            String ab = team == null ? "" : team.optString("abbreviation");
            JSONArray players = ro.optJSONArray("roster");
            if (players == null) continue;
            for (int p = 0; p < players.length(); p++) {
                JSONObject pl = players.getJSONObject(p);
                JSONObject ath = pl.optJSONObject("athlete");
                String name = ath == null ? "" : ath.optString("displayName");
                String active = pl.optString("activeName");
                JSONArray pls = pl.optJSONArray("linescores");
                if (pls == null) continue;
                for (int i = 0; i < pls.length(); i++) {
                    JSONObject per = pls.getJSONObject(i);
                    JSONArray inn = per.optJSONArray("linescores");
                    if (inn == null) continue;
                    for (int k = 0; k < inn.length(); k++) {
                        JSONObject st = stats(inn.getJSONObject(k).optJSONObject("statistics"));
                        if ("1".equals(st.optString("batted"))) {
                            JSONObject b = new JSONObject();
                            b.put("period", per.optInt("period"));
                            b.put("team", ab);
                            b.put("n", name);
                            b.put("r", st.optInt("runs"));
                            b.put("b", st.optInt("ballsFaced"));
                            b.put("f", st.optInt("fours"));
                            b.put("s", st.optInt("sixes"));
                            b.put("out", !"not out".equals(st.optString("dismissalCard")));
                            b.put("pos", st.optInt("battingPosition"));
                            b.put("now", "striker".equals(active) ? 2 : "non-striker".equals(active) ? 1 : 0);
                            bats.put(b);
                        }
                        if ("1".equals(st.optString("bowled"))) {
                            JSONObject b = new JSONObject();
                            b.put("period", per.optInt("period"));
                            b.put("team", ab);
                            b.put("n", name);
                            b.put("o", st.optString("overs"));
                            b.put("m", st.optInt("maidens"));
                            b.put("r", st.optInt("conceded"));
                            b.put("w", st.optInt("wickets"));
                            b.put("econ", st.optString("economyRate"));
                            b.put("now", "current bowler".equals(active) ? 1 : 0);
                            bowls.put(b);
                        }
                    }
                }
            }
        }
        out.put("bat", bats);
        out.put("bowl", bowls);
    }

    private static void soccerDetail(String league, String id, JSONObject out) throws Exception {
        JSONObject d = new JSONObject(HomeActivity.httpGet(String.format(SOCCER_SUMMARY, league, id)));
        JSONObject comp = d.getJSONObject("header").getJSONArray("competitions").getJSONObject(0);
        JSONObject st = comp.optJSONObject("status");
        JSONObject type = st == null ? null : st.optJSONObject("type");
        out.put("state", type == null ? "" : type.optString("state"));
        out.put("status", type == null ? "" : type.optString("shortDetail"));
        out.put("clock", st == null ? "" : st.optString("displayClock"));
        JSONArray cs = comp.getJSONArray("competitors");
        String homeId = "";
        JSONArray teams = new JSONArray();
        for (int pass = 0; pass < 2; pass++) for (int c = 0; c < cs.length(); c++) {
            JSONObject t = cs.getJSONObject(c);
            boolean home = "home".equals(t.optString("homeAway"));
            if ((pass == 0) != home) continue;
            JSONObject team = t.optJSONObject("team"), o = new JSONObject();
            if (home && team != null) homeId = team.optString("id");
            o.put("n", team == null ? "" : team.optString("displayName"));
            o.put("score", t.optString("score"));
            teams.put(o);
        }
        out.put("teams", teams);
        // Goals and red cards, with the minute.
        JSONArray events = new JSONArray();
        JSONArray det = comp.optJSONArray("details");
        if (det != null) for (int i = 0; i < det.length(); i++) {
            JSONObject e = det.getJSONObject(i);
            boolean goal = e.optBoolean("scoringPlay"), red = e.optBoolean("redCard");
            if (!goal && !red) continue;
            JSONObject o = new JSONObject();
            o.put("min", e.optJSONObject("clock") == null ? "" : e.getJSONObject("clock").optString("displayValue"));
            JSONObject team = e.optJSONObject("team");
            o.put("home", team != null && homeId.equals(team.optString("id")));
            String who = "";
            JSONArray parts = e.optJSONArray("participants");
            if (parts == null) parts = e.optJSONArray("athletesInvolved");
            if (parts != null && parts.length() > 0) {
                JSONObject p0 = parts.getJSONObject(0);
                JSONObject ath = p0.optJSONObject("athlete");
                who = ath != null ? ath.optString("displayName") : p0.optString("displayName");
            }
            o.put("who", who);
            o.put("kind", red ? "red" : e.optBoolean("ownGoal") ? "og" : e.optBoolean("penaltyKick") ? "pen" : "goal");
            events.put(o);
        }
        out.put("events", events);
        // A few match stats.
        JSONArray stats = new JSONArray();
        JSONObject box = d.optJSONObject("boxscore");
        JSONArray bt = box == null ? null : box.optJSONArray("teams");
        if (bt != null && bt.length() == 2) {
            String[] want = {"possessionPct", "totalShots", "shotsOnTarget", "wonCorners"};
            String[] label = {"Possession %", "Shots", "On target", "Corners"};
            JSONObject a = bt.getJSONObject(0), b = bt.getJSONObject(1);
            boolean aHome = a.optJSONObject("team") != null && homeId.equals(a.getJSONObject("team").optString("id"));
            for (int w = 0; w < want.length; w++) {
                String va = statOf(a, want[w]), vb = statOf(b, want[w]);
                if (va == null || vb == null) continue;
                JSONObject o = new JSONObject();
                o.put("t", label[w]);
                o.put("h", aHome ? va : vb);
                o.put("a", aHome ? vb : va);
                stats.put(o);
            }
        }
        out.put("stats", stats);
    }

    private static String statOf(JSONObject team, String name) {
        JSONArray s = team.optJSONArray("statistics");
        if (s == null) return null;
        for (int i = 0; i < s.length(); i++) {
            JSONObject o = s.optJSONObject(i);
            if (name.equals(o.optString("name"))) return o.optString("displayValue");
        }
        return null;
    }
}
