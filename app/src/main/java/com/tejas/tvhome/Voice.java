package com.tejas.tvhome;

import android.Manifest;
import android.app.SearchManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import org.json.JSONObject;

import java.util.ArrayList;

/**
 * Voice input and search hand-off for the search screen.
 * Voice: the system speech prompt (RecognizerIntent) when the TV has one, otherwise the
 * SpeechRecognizer service inside TV Home (needs the microphone permission).
 * Results go to the page as window.onVoice({state, text}).
 */
final class Voice {
    static final int REQ_SPEECH = 21;
    static final int REQ_MIC = 22;
    static final String YT_TV = "com.google.android.youtube.tv";

    private final HomeActivity a;
    private SpeechRecognizer recognizer;

    Voice(HomeActivity a) {
        this.a = a;
    }

    /** What this TV supports, so the page shows only working buttons. Safe on any thread. */
    String capabilities() {
        JSONObject o = new JSONObject();
        try {
            PackageManager pm = a.getPackageManager();
            o.put("voice", hasSpeechActivity() || SpeechRecognizer.isRecognitionAvailable(a));
            o.put("global", globalSearchIntent("x").resolveActivity(pm) != null
                    || katnissIntent("x").resolveActivity(pm) != null
                    || assistIntent().resolveActivity(pm) != null);
        } catch (Exception e) { Diag.log("search", "capability check: " + e.getClass().getSimpleName()); }
        // v1.27: rows are offered when the app is installed. Resolving a search intent said "no" on the TCL TV
        // even though YouTube and Netflix are there, which hid both rows.
        try {
            PackageManager pm = a.getPackageManager();
            o.put("smarttube", installed(pm, SMARTTUBE) != null);
            o.put("youtube", installed(pm, new String[]{YT_TV, "com.google.android.youtube"}) != null || o.optBoolean("smarttube"));
            o.put("netflix", installed(pm, new String[]{"com.netflix.ninja"}) != null);
            o.put("nuvio", installed(pm, TitleSearch.NUVIO) != null);
        } catch (Exception e) { Diag.log("search", "app check: " + e.getClass().getSimpleName()); }
        return o.toString();
    }

    private boolean hasSpeechActivity() {
        return speechIntent().resolveActivity(a.getPackageManager()) != null;
    }

    private Intent speechIntent() {
        return new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Search apps and shows")
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
    }

    /** Main thread. */
    void start() {
        if (hasSpeechActivity()) {
            try {
                a.startActivityForResult(speechIntent(), REQ_SPEECH);
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) { }
        }
        if (!SpeechRecognizer.isRecognitionAvailable(a)) {
            send("error", "Voice input isn't available on this TV. Use the keyboard's mic key instead.");
            return;
        }
        if (Build.VERSION.SDK_INT >= 23
                && a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        listen();
    }

    void onPermission(boolean granted) {
        if (granted) listen();
        else send("error", "Microphone permission is off. Allow it in Settings › Apps › TV Home.");
    }

    void onSpeechResult(int resultCode, Intent data) {
        ArrayList<String> r = data == null ? null : data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (resultCode == HomeActivity.RESULT_OK && r != null && !r.isEmpty()) send("result", r.get(0));
        else send("cancel", "");
    }

    private void listen() {
        stop();
        try {
            recognizer = SpeechRecognizer.createSpeechRecognizer(a);
        } catch (Exception e) {
            send("error", "Voice input isn't available on this TV.");
            return;
        }
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle b) { send("listening", ""); }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float v) { }
            @Override public void onBufferReceived(byte[] b) { }
            @Override public void onEndOfSpeech() { send("thinking", ""); }
            @Override public void onEvent(int t, Bundle b) { }

            @Override public void onError(int error) {
                send(error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        ? "cancel" : "error", "Didn't catch that. Try again.");
                stop();
            }

            @Override public void onPartialResults(Bundle b) {
                ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (r != null && !r.isEmpty()) send("partial", r.get(0));
            }

            @Override public void onResults(Bundle b) {
                ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (r != null && !r.isEmpty()) send("result", r.get(0));
                else send("cancel", "");
                stop();
            }
        });
        Intent i = speechIntent().putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        try {
            recognizer.startListening(i);
        } catch (Exception e) {
            send("error", "Voice input isn't available on this TV.");
            stop();
        }
    }

    /** Main thread. */
    void stop() {
        if (recognizer != null) {
            try {
                recognizer.destroy();
            } catch (Exception ignored) { }
            recognizer = null;
        }
    }

    private void send(String state, String text) {
        JSONObject o = new JSONObject();
        try {
            o.put("state", state);
            o.put("text", text);
        } catch (Exception ignored) { }
        a.callJs("window.onVoice", o.toString());
    }

    // ------------------------------------------------------------------ hand-off

    private static Intent globalSearchIntent(String q) {
        return new Intent(SearchManager.INTENT_ACTION_GLOBAL_SEARCH)
                .putExtra(SearchManager.QUERY, q)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static Intent katnissIntent(String q) {
        return new Intent(Intent.ACTION_SEARCH).setPackage(KATNISS)
                .putExtra(SearchManager.QUERY, q).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static final String KATNISS = "com.google.android.katniss";

    /** Google TV's own search (katniss) asked directly, with the text in both extras it is known to read. */
    private static Intent katnissGlobal(String q) {
        return new Intent(SearchManager.INTENT_ACTION_GLOBAL_SEARCH).setPackage(KATNISS)
                .putExtra(SearchManager.QUERY, q).putExtra("query", q).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static Intent webSearchIntent(String q) {
        return new Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static Intent netflixIntent(String q) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.netflix.com/search?q=" + Uri.encode(q)))
                .setPackage("com.netflix.ninja").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    boolean searchNetflix(String q) {
        try {
            a.startActivity(netflixIntent(q));
            Diag.log("search", "Netflix search opened");
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Diag.log("search", "Netflix search failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static Intent assistIntent() {
        return new Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static Intent youtubeIntent(String q) {
        return new Intent(Intent.ACTION_SEARCH).setPackage(YT_TV)
                .putExtra(SearchManager.QUERY, q).putExtra("query", q)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    /** Google TV search with the text filled in; falls back to the Assistant screen. Main thread. */
    boolean searchEverywhere(String q) {
        // Most specific first. Which one opened is logged, so Diagnostics shows what this TV accepts.
        Intent[] tries = q.isEmpty()
                ? new Intent[]{katnissGlobal(q), globalSearchIntent(q), assistIntent()}
                : new Intent[]{katnissGlobal(q), globalSearchIntent(q), webSearchIntent(q), katnissIntent(q),
                        assistIntent().putExtra(SearchManager.QUERY, q)};
        String[] names = q.isEmpty() ? new String[]{"katniss global", "global", "assist"}
                : new String[]{"katniss global", "global", "web search", "katniss search", "assist"};
        HomeRedirectService.startSearchVisit();
        for (int i = 0; i < tries.length; i++) {
            try {
                a.startActivity(tries[i]);
                Diag.log("search", "Google TV search via " + names[i]);
                return true;
            } catch (ActivityNotFoundException | SecurityException ignored) { }
        }
        HomeRedirectService.searchVisitUntil = 0;
        Diag.log("search", "no Google TV search screen found");
        return false;
    }

    /** Google's own voice search, as the remote's mic button opens it. */
    boolean googleVoice() {
        HomeRedirectService.startSearchVisit();
        Intent[] tries = {
                new Intent("android.intent.action.VOICE_ASSIST").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                new Intent("android.speech.action.VOICE_SEARCH_HANDS_FREE").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                assistIntent(),
                new Intent(RecognizerIntent.ACTION_WEB_SEARCH).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)};
        String[] names = {"voice assist", "voice search", "assist", "recognizer web search"};
        for (int i = 0; i < tries.length; i++) {
            try {
                a.startActivity(tries[i]);
                Diag.log("search", "Google voice via " + names[i]);
                return true;
            } catch (ActivityNotFoundException | SecurityException ignored) { }
        }
        HomeRedirectService.searchVisitUntil = 0;
        Diag.log("search", "no Google voice screen found");
        return false;
    }

    /** SmartTube's package names: current stable/beta builds, then the older liskovsoft ones. */
    static final String[] SMARTTUBE = {"org.smarttube.stable", "org.smarttube.beta", "app.smarttube", "app.smarttube.fdroid",
            "com.liskovsoft.smarttubetv", "com.liskovsoft.smarttubetv.beta"};

    static String installed(PackageManager pm, String[] pkgs) {
        for (String p : pkgs) {
            try { pm.getPackageInfo(p, 0); return p; } catch (Exception ignored) { }
        }
        return null;
    }

    /** SmartTube reads YouTube search links (results?search_query=). */
    boolean searchSmartTube(String q) {
        String pkg = installed(a.getPackageManager(), SMARTTUBE);
        if (pkg == null) return false;
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q)))
                    .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Diag.log("search", "SmartTube search");
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Diag.log("search", "SmartTube refused the search: " + e.getClass().getSimpleName());
            return false;
        }
    }

    boolean searchYouTube(String q) {
        // YouTube for TV opens search links; then its search action; then whatever handles the link.
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q)))
                    .setPackage(YT_TV).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) { }
        try {
            a.startActivity(youtubeIntent(q));
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) { }
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) { }
        return false;
    }
}
