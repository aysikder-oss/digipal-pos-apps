# Keep @JavascriptInterface methods exposed to WebView
-keepclassmembers class com.digipal.pos.PosBridge {
    @android.webkit.JavascriptInterface <methods>;
}
