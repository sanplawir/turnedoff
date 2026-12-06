# turnedoff R8 / ProGuard optimization rules

# Keep application entrypoints, WorkManager workers, voice service, and ViewModel explicitly
-keep class com.turnedoff.app.TurnedOffApp { *; }
-keep class com.turnedoff.app.MainActivity { *; }
-keep class com.turnedoff.app.ui.MainViewModel { *; }
-keep class com.turnedoff.app.voice.** { *; }
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.startup.Initializer {
    public <init>();
}
-keep class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}

# Keep MediaPipe GenAI JNI bridge and native options classes
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# Keep Vosk offline STT & JNA native bindings intact
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * implements com.sun.jna.Structure$ByReference { *; }
-keep class * implements com.sun.jna.Structure$ByValue { *; }
-keep class * extends com.sun.jna.Structure { *; }
-dontwarn org.vosk.**
-dontwarn com.sun.jna.**

# Keep Sherpa-ONNX neural streaming ASR native JNI classes & constructors
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# Keep Kotlin Coroutines Main dispatcher service cleanly
-keep class kotlinx.coroutines.android.AndroidDispatcherFactory { *; }
-keep class kotlinx.coroutines.android.AndroidExceptionPreHandler { *; }

# Keep OkHttp / Okio internal platform lookups cleanly
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep Log.d / Log.e / Log.w intact in release builds so adb logcat diagnostics always work
-assumenosideeffects class android.util.Log {
    public static int v(...);
}
