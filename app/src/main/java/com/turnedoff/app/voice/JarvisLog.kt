package com.turnedoff.app.voice

import android.util.Log

/**
 * Structured pipeline logger for JARVIS so `adb logcat -s JarvisPipeline:D` shows every stage:
 * mic start -> transcript -> intent classified -> action chosen -> action result -> UI dismiss.
 */
object JarvisLog {
    const val TAG = "JarvisPipeline"

    fun d(stage: String, message: String) {
        Log.d(TAG, "[$stage] $message")
    }

    fun w(stage: String, message: String, error: Throwable? = null) {
        if (error != null) {
            Log.w(TAG, "[$stage] $message", error)
        } else {
            Log.w(TAG, "[$stage] $message")
        }
    }

    fun e(stage: String, message: String, error: Throwable? = null) {
        if (error != null) {
            Log.e(TAG, "[$stage] $message", error)
        } else {
            Log.e(TAG, "[$stage] $message")
        }
    }
}
