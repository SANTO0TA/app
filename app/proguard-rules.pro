# Keep WebView JS interface methods intact if minification is enabled later
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
