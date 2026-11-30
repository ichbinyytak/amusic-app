# Add project specific ProGuard rules here.
-keepattributes JavascriptInterface
-keep class com.amusic.app.bridge.WebAppInterface { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
