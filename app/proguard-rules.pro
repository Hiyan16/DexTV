# index.html calls these through the "TV" JavaScript bridge by name, so R8 must keep
# the class and its @JavascriptInterface methods exactly as written.
-keep class com.tejas.tvhome.HomeActivity$Bridge {
    @android.webkit.JavascriptInterface public <methods>;
}
