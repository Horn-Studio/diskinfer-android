# Preserve names used from JavaScript and the public enum names persisted in JSON.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep enum com.hornstudio.diskinfer.** { *; }
