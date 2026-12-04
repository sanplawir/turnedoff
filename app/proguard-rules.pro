# turnedoff R8 / ProGuard optimization rules

# Keep MediaPipe GenAI JNI bridge and native options classes
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# Keep OkHttp / Okio internal platform lookups cleanly
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Strip verbose debug logs in release APK
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
