# A32/Q5: release shrinking. Our own code is kept whole (crypto, reflection-free but WebView/service entry points are many);
# R8 still removes unused library code and, below, every Log.v/d/i call.
-keep class org.webrtc.** { *; }
-keep class com.opencall.relay.** { *; }
-dontwarn org.webrtc.**

# crypto: BouncyCastle is loaded by name (provider registration, ChaCha20Poly1305 engine); Conscrypt is looked up through JCA.
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**

# WebView: no JS bridge exists today; if one is added its @JavascriptInterface methods must survive.
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }

# Firebase (messaging + crashlytics) ship consumer rules; keep stack-trace attributes for readable non-fatals.
-keepattributes SourceFile,LineNumberTable,*Annotation*
-keep class com.google.firebase.** { *; }
-dontwarn com.google.firebase.**

# OkHttp / Okio / zxing optional dependencies
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn javax.annotation.**
-dontwarn org.json.**

# Q5: no verbose/debug/info logging in release (OFFTRACE lines are Log.d/i). Warnings and errors stay (sanitised, see LogSanitizer).
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
