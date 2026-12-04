package com.turnedoff.app

import android.app.Application
import com.turnedoff.app.ai.LocalRagSearchEngine
import com.turnedoff.app.ai.ModelManager
import com.turnedoff.app.ai.OnDeviceLlmEngine
import com.turnedoff.app.data.AppPreferences
import com.turnedoff.app.data.TurnedOffDatabase
import com.turnedoff.app.sync.ConnectivityObserver
import com.turnedoff.app.sync.NewsSyncRepository
import com.turnedoff.app.sync.NotificationHelper
import com.turnedoff.app.sync.SyncScheduler
import com.turnedoff.app.update.AppUpdateChecker

class TurnedOffApp : Application() {

    lateinit var database: TurnedOffDatabase
        private set
    lateinit var preferences: AppPreferences
        private set
    lateinit var ragEngine: LocalRagSearchEngine
        private set
    lateinit var llmEngine: OnDeviceLlmEngine
        private set
    lateinit var modelManager: ModelManager
        private set
    lateinit var syncRepository: NewsSyncRepository
        private set
    lateinit var connectivityObserver: ConnectivityObserver
        private set
    lateinit var updateChecker: AppUpdateChecker
        private set

    override fun onCreate() {
        super.onCreate()
        database = TurnedOffDatabase(this)
        preferences = AppPreferences(this)
        ragEngine = LocalRagSearchEngine(database)
        llmEngine = OnDeviceLlmEngine(this)
        modelManager = ModelManager(this)
        syncRepository = NewsSyncRepository(this, database, preferences, ragEngine, llmEngine)
        connectivityObserver = ConnectivityObserver(this)
        updateChecker = AppUpdateChecker()

        NotificationHelper.ensureChannel(this)
        val settings = preferences.settings.value
        SyncScheduler.schedulePeriodicSync(
            context = this,
            intervalHours = settings.autoSyncIntervalHours,
            wifiOnly = settings.wifiOnlySync
        )
    }
}
