# DexTV — TV Home launcher

A fast, good-looking home screen for Android TV and Google TV, built as one Activity with a WebView UI.
The UI is `app/src/main/assets/index.html`. Open it in a desktop browser to preview it with mock data.
`HomeActivity` feeds the page its data through the `TV` JavaScript bridge.

## Features

**Home screen ("Stage" layout)**
- A large "hero" area for Now Playing. It shows the album art, song, artist, live lyric line, progress and controls, plus Open Spotify.
- The background is tinted from the album art. Glass panels, focus animations and light or dark themes, with time-of-day switching.
- 8 favourite apps, plus All apps, with full-colour or single-colour icons.
- Long-press OK on an app to move or hide it.
- Continue Watching drawer: Android TV "Watch Next" items, your watchlist and recently opened apps.
- Remote movement is designed around the layout. Up, Down, Left and Right go to the panel that is next to you on screen.
- A Classic grid layout is also available in settings.

**Search**
- Movie and show search across every streaming app in India, using JustWatch data.
- Each result shows its poster and year, and which app streams it: Netflix, Prime Video, JioHotstar, Zee5, SonyLIV and more.
- Press OK to open the title directly in that app.
- App search and per-app search for Netflix and YouTube.
- Optional: open movies and shows in **Nuvio** (by IMDb/TMDB id), and send YouTube searches to **SmartTube**, under TV Home settings › Search.

**Live info**
- Cricket from ESPN: India matches only, or all international teams. When India isn't playing, the card hides.
- Football: Premier League, La Liga and Champions League scores, with a Show/Hide switch.
- Hold OK on a score card for these options. Animated cricket and football badges appear on the score detail.
- Pressing OK on a score card opens a summary. It can switch between matches.
- Optional score banners that appear over other apps: wickets, goals and results.
- Weather and AQI, from Open-Meteo, for a city you pick in settings.
- Market strip: Nifty, USD/INR, and gold and silver in ₹, including the Indian import duty and optional GST. Crude is included too.

**Music**
- Now Playing for Spotify and other media apps, through the media session.
- Full-screen synced karaoke-style lyrics, from LRCLIB.
- Ambient screen, with a custom wallpaper you can upload from your phone.

**Phone companion (same Wi-Fi only, PIN-protected)**
- A remote with a D-pad, typing and search.
- Watchlist editing and wallpaper upload.
- A diagnostics page.

**Reliability**
- A built-in Diagnostics screen. It records recent errors, slow keys, UI stalls, memory use and crashes.
- The Home button always returns to TV Home, through an optional accessibility service.
- Locked-down WebView: no file access and no navigation. The page can't start arbitrary intents.

## Build

Needs JDK 17+ and the Android SDK (`ANDROID_HOME` or `local.properties` with `sdk.dir=`).

    ./gradlew assembleRelease        # app/build/outputs/apk/release/app-release.apk
    adb install -r app/build/outputs/apk/release/app-release.apk

Release signing: put your keystore somewhere outside git, and create `keystore.properties` in this
folder (it is git-ignored):

    storeFile=signing/tvhome.keystore
    storePassword=...
    keyAlias=tvhome
    keyPassword=...

Use the same keystore as earlier builds. Otherwise Android refuses the update, and uninstalling loses your
layout, watchlist and PIN.

After installing, grant notification access for Now Playing:

    adb shell cmd notification allow_listener com.tejas.tvhome/com.tejas.tvhome.MediaListener

## Data sources

ESPN, Open-Meteo, Yahoo Finance, LRCLIB and JustWatch. ESPN, Yahoo Finance and JustWatch are unofficial
public endpoints, not official APIs, and may change without notice. This project is not affiliated with any of these services.
