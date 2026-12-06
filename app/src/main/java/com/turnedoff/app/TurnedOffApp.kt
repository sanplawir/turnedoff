package com.turnedoff.app

import android.app.Application
import android.util.Log
import androidx.work.Configuration
import com.turnedoff.app.ai.LocalRagSearchEngine
import com.turnedoff.app.ai.ModelManager
import com.turnedoff.app.ai.OnDeviceLlmEngine
import com.turnedoff.app.data.AppPreferences
import com.turnedoff.app.data.TurnedOffDatabase
import com.turnedoff.app.sync.BroadKnowledgeFetcher
import com.turnedoff.app.sync.ConnectivityObserver
import com.turnedoff.app.sync.NewsSyncRepository
import com.turnedoff.app.sync.NotificationHelper
import com.turnedoff.app.sync.SyncScheduler
import com.turnedoff.app.update.AppSelfUpdater
import com.turnedoff.app.update.AppUpdateChecker
import com.turnedoff.app.voice.AppAutomationEngine
import com.turnedoff.app.voice.AppUiMemoryStore
import com.turnedoff.app.voice.EncryptedVoiceprintStore
import com.turnedoff.app.voice.JarvisDeviceCommandExecutor
import com.turnedoff.app.voice.JarvisIntentDispatcher
import com.turnedoff.app.voice.NeuralOfflineVoiceEngine
import com.turnedoff.app.voice.OfflineVoiceModelManager
import com.turnedoff.app.voice.SharedAudioInputManager
import com.turnedoff.app.voice.SpeakerVerificationEngine
import com.turnedoff.app.voice.VoiceprintEnrollmentRecorder
import com.turnedoff.app.voice.VoskOfflineVoiceEngine

class TurnedOffApp : Application(), Configuration.Provider {

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.WARN)
            .build()

    val database: TurnedOffDatabase by lazy { TurnedOffDatabase(this) }
    val preferences: AppPreferences by lazy { AppPreferences(this) }
    val ragEngine: LocalRagSearchEngine by lazy { LocalRagSearchEngine(database) }
    val llmEngine: OnDeviceLlmEngine by lazy { OnDeviceLlmEngine(this) }
    val modelManager: ModelManager by lazy { ModelManager(this) }
    val offlineVoiceModelManager: OfflineVoiceModelManager by lazy { OfflineVoiceModelManager(this) }
    val audioInputManager: SharedAudioInputManager by lazy { SharedAudioInputManager(this) }
    val encryptedVoiceprintStore: EncryptedVoiceprintStore by lazy { EncryptedVoiceprintStore(this) }
    val speakerVerificationEngine: SpeakerVerificationEngine by lazy {
        SpeakerVerificationEngine(this, encryptedVoiceprintStore)
    }
    val voiceprintEnrollmentRecorder: VoiceprintEnrollmentRecorder by lazy {
        VoiceprintEnrollmentRecorder(audioInputManager)
    }
    val neuralVoiceEngine: NeuralOfflineVoiceEngine by lazy { NeuralOfflineVoiceEngine(this) }
    val voskEngine: VoskOfflineVoiceEngine by lazy { VoskOfflineVoiceEngine(this) }
    val deviceCommandExecutor: JarvisDeviceCommandExecutor by lazy { JarvisDeviceCommandExecutor(this) }
    val appUiMemoryStore: AppUiMemoryStore by lazy { AppUiMemoryStore(this) }
    val appAutomationEngine: AppAutomationEngine by lazy {
        AppAutomationEngine(this, deviceCommandExecutor, appUiMemoryStore, llmEngine)
    }
    val intentDispatcher: JarvisIntentDispatcher by lazy {
        JarvisIntentDispatcher(
            preferences = preferences,
            database = database,
            ragEngine = ragEngine,
            llmEngine = llmEngine,
            broadKnowledgeFetcher = broadKnowledgeFetcher,
            connectivityObserver = connectivityObserver,
            deviceCommandExecutor = deviceCommandExecutor,
            appAutomationEngine = appAutomationEngine
        )
    }
    val broadKnowledgeFetcher: BroadKnowledgeFetcher by lazy { BroadKnowledgeFetcher() }
    val syncRepository: NewsSyncRepository by lazy {
        NewsSyncRepository(this, database, preferences, ragEngine, llmEngine, broadKnowledgeFetcher)
    }
    val connectivityObserver: ConnectivityObserver by lazy { ConnectivityObserver(this) }
    val updateChecker: AppUpdateChecker by lazy { AppUpdateChecker() }
    val selfUpdater: AppSelfUpdater by lazy { AppSelfUpdater(this) }

    override fun onCreate() {
        super.onCreate()
        // Auto-clean stale in-app update APKs & any desktop-sized lgraph voice model to prevent startup OOM crashes
        runCatching { java.io.File(cacheDir, "updates").deleteRecursively() }
        runCatching { offlineVoiceModelManager.purgeHeavyIncompatibleModels() }
        runCatching { NotificationHelper.ensureChannel(this) }
        runCatching {
            val settings = preferences.settings.value
            SyncScheduler.schedulePeriodicSync(
                context = this,
                intervalHours = settings.autoSyncIntervalHours,
                wifiOnly = settings.wifiOnlySync
            )
        }
    }
}
