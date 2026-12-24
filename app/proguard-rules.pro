# Keep ML Kit Translate classes
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# Keep WebView JavascriptInterface bridge
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
-keep class com.tarjamah.video.ui.BrowserActivity$CaptionBridge { *; }

# Keep EncryptedSharedPreferences / Tink
-keep class androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**

