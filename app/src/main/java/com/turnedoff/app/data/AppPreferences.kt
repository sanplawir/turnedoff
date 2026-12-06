package com.turnedoff.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun loadSettings(): AppSettings = AppSettings(
        wifiOnlySync = prefs.getBoolean(KEY_WIFI_ONLY, false),
        autoSyncIntervalHours = prefs.getInt(KEY_SYNC_INTERVAL_HOURS, 6),
        retentionDays = prefs.getInt(KEY_RETENTION_DAYS, 14),
        lastSyncTimestamp = prefs.getLong(KEY_LAST_SYNC, 0L),
        activeModelPath = prefs.getString(KEY_ACTIVE_MODEL_PATH, null),
        activeModelName = prefs.getString(KEY_ACTIVE_MODEL_NAME, null),
        userChoseInstantRag = prefs.getBoolean(KEY_USER_CHOSE_INSTANT_RAG, false),
        maxTokens = prefs.getInt(KEY_MAX_TOKENS, 1024),
        jarvisBackgroundEnabled = prefs.getBoolean(KEY_JARVIS_BG_ENABLED, false),
        jarvisAutoSpeak = prefs.getBoolean(KEY_JARVIS_AUTO_SPEAK, true),
        jarvisDeviceControlEnabled = prefs.getBoolean(KEY_JARVIS_DEVICE_CONTROL, false),
        jarvisPreferNeuralVoice = prefs.getBoolean(KEY_JARVIS_PREFER_NEURAL_VOICE, false),
        voiceprintEnabled = prefs.getBoolean(KEY_VOICEPRINT_ENABLED, false),
        voiceprintSensitivity = prefs.getString(KEY_VOICEPRINT_SENSITIVITY, "BALANCED") ?: "BALANCED"
    )

    fun setWifiOnlySync(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_WIFI_ONLY, enabled) }
        _settings.value = loadSettings()
    }

    fun setAutoSyncIntervalHours(hours: Int) {
        prefs.edit { putInt(KEY_SYNC_INTERVAL_HOURS, hours.coerceIn(0, 24)) }
        _settings.value = loadSettings()
    }

    fun setRetentionDays(days: Int) {
        prefs.edit { putInt(KEY_RETENTION_DAYS, days.coerceIn(1, 90)) }
        _settings.value = loadSettings()
    }

    fun setLastSyncTimestamp(timestamp: Long) {
        prefs.edit { putLong(KEY_LAST_SYNC, timestamp) }
        _settings.value = loadSettings()
    }

    fun setActiveModel(path: String?, name: String?, explicitInstantRag: Boolean? = null) {
        prefs.edit {
            if (path.isNullOrBlank()) {
                remove(KEY_ACTIVE_MODEL_PATH)
                remove(KEY_ACTIVE_MODEL_NAME)
                if (explicitInstantRag != null) {
                    putBoolean(KEY_USER_CHOSE_INSTANT_RAG, explicitInstantRag)
                }
            } else {
                putString(KEY_ACTIVE_MODEL_PATH, path)
                putString(KEY_ACTIVE_MODEL_NAME, name ?: "Local LLM")
                putBoolean(KEY_USER_CHOSE_INSTANT_RAG, false)
            }
        }
        _settings.value = loadSettings()
    }

    fun getLastNotifiedUpdateVersionCode(): Int = prefs.getInt(KEY_LAST_NOTIFIED_UPDATE, 0)

    fun setLastNotifiedUpdateVersionCode(versionCode: Int) {
        prefs.edit { putInt(KEY_LAST_NOTIFIED_UPDATE, versionCode) }
    }

    fun getLastDismissedUpdateVersionCode(): Int = prefs.getInt(KEY_LAST_DISMISSED_UPDATE, 0)

    fun setLastDismissedUpdateVersionCode(versionCode: Int) {
        prefs.edit { putInt(KEY_LAST_DISMISSED_UPDATE, versionCode) }
    }

    fun getLastUpdateCheckTimestamp(): Long = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)

    fun setLastUpdateCheckTimestamp(timestamp: Long) {
        prefs.edit { putLong(KEY_LAST_UPDATE_CHECK, timestamp) }
    }

    fun setJarvisBackgroundEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_JARVIS_BG_ENABLED, enabled) }
        _settings.value = loadSettings()
    }

    fun setJarvisAutoSpeak(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_JARVIS_AUTO_SPEAK, enabled) }
        _settings.value = loadSettings()
    }

    fun setJarvisDeviceControlEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_JARVIS_DEVICE_CONTROL, enabled) }
        _settings.value = loadSettings()
    }

    fun setJarvisPreferNeuralVoice(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_JARVIS_PREFER_NEURAL_VOICE, enabled) }
        _settings.value = loadSettings()
    }

    fun setVoiceprintEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_VOICEPRINT_ENABLED, enabled) }
        _settings.value = loadSettings()
    }

    fun setVoiceprintSensitivity(sensitivityName: String) {
        prefs.edit { putString(KEY_VOICEPRINT_SENSITIVITY, sensitivityName) }
        _settings.value = loadSettings()
    }

    companion object {
        private const val PREFS_NAME = "turnedoff_prefs"
        private const val KEY_WIFI_ONLY = "wifi_only_sync"
        private const val KEY_SYNC_INTERVAL_HOURS = "sync_interval_hours"
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val KEY_LAST_SYNC = "last_sync_ts"
        private const val KEY_ACTIVE_MODEL_PATH = "active_model_path"
        private const val KEY_ACTIVE_MODEL_NAME = "active_model_name"
        private const val KEY_USER_CHOSE_INSTANT_RAG = "user_chose_instant_rag"
        private const val KEY_MAX_TOKENS = "max_tokens"
        private const val KEY_LAST_NOTIFIED_UPDATE = "last_notified_update_vc"
        private const val KEY_LAST_DISMISSED_UPDATE = "last_dismissed_update_vc"
        private const val KEY_LAST_UPDATE_CHECK = "last_update_check_ts"
        private const val KEY_JARVIS_BG_ENABLED = "jarvis_bg_enabled"
        private const val KEY_JARVIS_AUTO_SPEAK = "jarvis_auto_speak"
        private const val KEY_JARVIS_DEVICE_CONTROL = "jarvis_device_control_enabled"
        private const val KEY_JARVIS_PREFER_NEURAL_VOICE = "jarvis_prefer_neural_voice"
        private const val KEY_VOICEPRINT_ENABLED = "jarvis_voiceprint_enabled"
        private const val KEY_VOICEPRINT_SENSITIVITY = "jarvis_voiceprint_sensitivity"
    }
}
