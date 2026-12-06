package com.turnedoff.app.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.turnedoff.app.TurnedOffApp
import com.turnedoff.app.ai.LocalRagSearchEngine
import com.turnedoff.app.data.AppSettings
import com.turnedoff.app.data.Article
import com.turnedoff.app.data.ChatMessage
import com.turnedoff.app.data.FeedCategory
import com.turnedoff.app.data.FeedSource
import com.turnedoff.app.data.InstalledModel
import com.turnedoff.app.data.MessageRole
import com.turnedoff.app.data.ModelCatalogItem
import com.turnedoff.app.data.NetworkStatus
import com.turnedoff.app.data.QueuedQuery
import com.turnedoff.app.sync.NotificationHelper
import com.turnedoff.app.sync.SyncScheduler
import com.turnedoff.app.update.AppUpdateChecker
import com.turnedoff.app.update.AppUpdateInfo
import com.turnedoff.app.voice.AudioInputOwner
import com.turnedoff.app.voice.AudioInputSnapshot
import com.turnedoff.app.voice.JarvisDeviceCommandExecutor
import com.turnedoff.app.voice.JarvisInAppVoiceController
import com.turnedoff.app.voice.JarvisLog
import com.turnedoff.app.voice.JarvisMode
import com.turnedoff.app.voice.JarvisStateBus
import com.turnedoff.app.voice.JarvisVoiceService
import com.turnedoff.app.voice.JarvisVoiceState
import com.turnedoff.app.voice.SpeakerVerificationEngine
import com.turnedoff.app.voice.VoiceprintDebugState
import com.turnedoff.app.voice.VoiceprintSensitivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MainUiState(
    val messages: List<ChatMessage> = emptyList(),
    val feeds: List<FeedSource> = emptyList(),
    val articles: List<Article> = emptyList(),
    val totalArticleCount: Int = 0,
    val dbSizeBytes: Long = 0L,
    val queuedQueries: List<QueuedQuery> = emptyList(),
    val installedModels: List<InstalledModel> = emptyList(),
    val catalogModels: List<ModelCatalogItem> = emptyList(),
    val modelsSizeBytes: Long = 0L,
    val settings: AppSettings = AppSettings(),
    val networkStatus: NetworkStatus = NetworkStatus(),
    val isSyncing: Boolean = false,
    val syncProgressText: String = "",
    val isThinking: Boolean = false,
    val activeDownloadId: String? = null,
    val downloadProgress: Float = 0f,
    val downloadStatusText: String = "",
    val readerArticle: Article? = null,
    val selectedFeedCategory: FeedCategory? = null,
    val articleSearchQuery: String = "",
    val statusBanner: String? = null,
    val availableUpdate: AppUpdateInfo? = null,
    val isCheckingUpdate: Boolean = false,
    val isDownloadingUpdate: Boolean = false,
    val updateDownloadProgress: Float = 0f,
    val updateStatusText: String = "",
    val downloadedUpdateApkPath: String? = null,
    val isScanningModels: Boolean = false,
    val jarvisVoiceState: JarvisVoiceState = JarvisVoiceState(),
    val isOfflineVoicePackInstalled: Boolean = false,
    val isNeuralVoicePackInstalled: Boolean = false,
    val offlineVoicePackBytes: Long = 0L,
    val isDownloadingVoicePack: Boolean = false,
    val voicePackProgress: Float = 0f,
    val voicePackStatusText: String = "",
    val learnedAppCount: Int = 0,
    val audioInputSnapshot: AudioInputSnapshot = AudioInputSnapshot(),
    val voiceprintDebug: VoiceprintDebugState = VoiceprintDebugState(),
    val isDownloadingSpeakerModel: Boolean = false,
    val speakerModelProgress: Float = 0f,
    val speakerModelStatusText: String = "",
    val isEnrollingVoiceprint: Boolean = false,
    val enrollmentStepIndex: Int = 0,
    val isRecordingEnrollmentPhrase: Boolean = false,
    val enrollmentMicLevel: Float = 0f,
    val enrollmentFeedback: String = ""
)

class MainViewModel(private val app: TurnedOffApp) : ViewModel() {

    private val db = app.database
    private val prefs = app.preferences
    private val llmEngine = app.llmEngine
    private val modelManager = app.modelManager
    private val offlineVoiceModelManager = app.offlineVoiceModelManager
    private val syncRepository = app.syncRepository
    private val updateChecker = app.updateChecker
    private val selfUpdater = app.selfUpdater

    private val inAppVoice: JarvisInAppVoiceController by lazy {
        JarvisInAppVoiceController(app) { spokenQuestion ->
            askQuestion(spokenQuestion, fromVoice = true)
        }
    }

    private val _uiState = MutableStateFlow(MainUiState(catalogModels = modelManager.catalog))
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var downloadJob: Job? = null
    private var voicePackJob: Job? = null
    private var speakerModelJob: Job? = null
    private var enrollmentJob: Job? = null
    private var appUpdateJob: Job? = null
    private val enrollmentEmbeddings = mutableListOf<FloatArray>()
    private var hasCheckedUpdateThisSession: Boolean = false
    private var lastAutoDetectedPath: String? = null

    init {
        viewModelScope.launch {
            prefs.settings.collect { settings ->
                _uiState.update { it.copy(settings = settings) }
            }
        }
        viewModelScope.launch {
            app.connectivityObserver.status.collect { net ->
                _uiState.update { it.copy(networkStatus = net) }
                if (net.isOnline) {
                    maybeCheckForUpdateAutomatically()
                }
            }
        }
        viewModelScope.launch {
            JarvisStateBus.state.collect { voiceState ->
                _uiState.update { it.copy(jarvisVoiceState = voiceState) }
                if (!voiceState.statusNote.isNullOrBlank()) {
                    showBanner(voiceState.statusNote)
                    JarvisStateBus.update { it.copy(statusNote = null) }
                }
            }
        }
        viewModelScope.launch {
            app.audioInputManager.snapshot.collect { snap ->
                _uiState.update { it.copy(audioInputSnapshot = snap) }
            }
        }
        viewModelScope.launch {
            app.speakerVerificationEngine.debugState.collect { vp ->
                _uiState.update { it.copy(voiceprintDebug = vp) }
            }
        }
        refreshAllState()
    }

    override fun onCleared() {
        runCatching { inAppVoice.release() }
        super.onCleared()
    }

    private fun maybeCheckForUpdateAutomatically() {
        if (hasCheckedUpdateThisSession) return
        hasCheckedUpdateThisSession = true
        checkForUpdates(manual = false)
    }

    fun checkForUpdates(manual: Boolean = true) {
        if (_uiState.value.isCheckingUpdate || _uiState.value.isDownloadingUpdate) return
        if (!_uiState.value.networkStatus.isOnline) {
            if (manual) showBanner("Connect to the internet to check for app updates.")
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isCheckingUpdate = true) }
            val result = updateChecker.checkForUpdate()
            prefs.setLastUpdateCheckTimestamp(System.currentTimeMillis())
            _uiState.update { it.copy(isCheckingUpdate = false) }

            if (result.isSuccess) {
                val update = result.getOrNull()
                if (update != null) {
                    if (AppUpdateChecker.shouldNotifyForVersion(
                            update.versionCode,
                            prefs.getLastNotifiedUpdateVersionCode()
                        )
                    ) {
                        NotificationHelper.notifyAppUpdateAvailable(app, update)
                        prefs.setLastNotifiedUpdateVersionCode(update.versionCode)
                    }
                    // Always show the startup update popup when a newer version is available
                    _uiState.update {
                        it.copy(
                            availableUpdate = update,
                            downloadedUpdateApkPath = null,
                            updateStatusText = ""
                        )
                    }
                } else if (manual) {
                    showBanner("You're on the latest version of turnedoff (v${com.turnedoff.app.BuildConfig.VERSION_NAME}).")
                }
            } else if (manual) {
                showBanner("Unable to check for updates right now.")
            }
        }
    }

    fun startInAppUpdate(update: AppUpdateInfo) {
        if (_uiState.value.isDownloadingUpdate) return
        if (!_uiState.value.networkStatus.isOnline) {
            showBanner("Connect to the internet to download the v${update.versionName} update.")
            return
        }
        appUpdateJob?.cancel()
        appUpdateJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDownloadingUpdate = true,
                    updateDownloadProgress = 0f,
                    updateStatusText = "Starting secure download of v${update.versionName}...",
                    downloadedUpdateApkPath = null
                )
            }
            val result = selfUpdater.downloadAndVerifyUpdate(update) { read, total, statusText ->
                val pct = if (total > 0L) (read.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                _uiState.update {
                    it.copy(
                        updateDownloadProgress = pct,
                        updateStatusText = statusText
                    )
                }
            }
            if (result.isSuccess) {
                val apkFile = result.getOrThrow()
                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = false,
                        updateDownloadProgress = 1f,
                        updateStatusText = "Verified! Tap Install, then restart turnedoff to apply v${update.versionName}.",
                        downloadedUpdateApkPath = apkFile.absolutePath
                    )
                }
            } else {
                val errMsg = result.exceptionOrNull()?.message ?: "Download failed"
                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = false,
                        updateDownloadProgress = 0f,
                        updateStatusText = "Update failed: $errMsg",
                        downloadedUpdateApkPath = null
                    )
                }
            }
        }
    }

    fun cancelInAppUpdate() {
        appUpdateJob?.cancel()
        appUpdateJob = null
        _uiState.update {
            it.copy(
                isDownloadingUpdate = false,
                updateDownloadProgress = 0f,
                updateStatusText = "",
                downloadedUpdateApkPath = null
            )
        }
    }

    fun dismissUpdateDialog(rememberDismissal: Boolean = true) {
        if (_uiState.value.isDownloadingUpdate) {
            cancelInAppUpdate()
        }
        val current = _uiState.value.availableUpdate
        if (rememberDismissal && current != null) {
            prefs.setLastDismissedUpdateVersionCode(current.versionCode)
        }
        _uiState.update {
            it.copy(
                availableUpdate = null,
                downloadedUpdateApkPath = null,
                updateStatusText = ""
            )
        }
    }

    fun refreshAllState() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val currentSearch = _uiState.value.articleSearchQuery
                val currentCategory = _uiState.value.selectedFeedCategory
                val messages = db.getChatMessages().filterNot {
                    it.role == MessageRole.ASSISTANT &&
                        JarvisDeviceCommandExecutor.containsOnlyActionGarbage(it.content)
                }
                val feeds = db.getAllFeeds()
                val articles = loadArticlesFiltered(currentSearch, currentCategory)
                val totalCount = db.getArticleCount()
                val dbSize = db.getDatabaseSizeBytes()
                val queue = db.getAllQueuedQueries()
                val installedModels = modelManager.listInstalledModels()
                val modelsSize = installedModels.sumOf { it.sizeBytes }
                val neuralPackReady = offlineVoiceModelManager.isNeuralModelInstalled()
                val voicePackReady = offlineVoiceModelManager.isVoiceModelInstalled()
                val voicePackBytes = offlineVoiceModelManager.getInstalledSizeBytes()
                val learnedApps = app.appUiMemoryStore.getLearnedAppCount()
                app.speakerVerificationEngine.refreshState(
                    VoiceprintSensitivity.fromName(prefs.settings.value.voiceprintSensitivity)
                )

                // Clear stale activeModelPath if model file was removed externally
                var currentSettings = prefs.settings.value
                val activePath = currentSettings.activeModelPath
                if (activePath != null && installedModels.none { it.filePath == activePath && it.contentUri == null }) {
                    prefs.setActiveModel(null, null, explicitInstantRag = null)
                    currentSettings = prefs.settings.value
                }

                // Auto-detect & auto-activate existing on-device model unless user explicitly chose Instant RAG
                var autoDetectedBanner: String? = null
                if (currentSettings.activeModelPath.isNullOrBlank() && !currentSettings.userChoseInstantRag) {
                    val best = com.turnedoff.app.ai.ModelManager.pickBestModelForAutoActivation(installedModels)
                    if (best != null) {
                        prefs.setActiveModel(best.filePath, best.name)
                        if (lastAutoDetectedPath != best.filePath) {
                            lastAutoDetectedPath = best.filePath
                            autoDetectedBanner = "Auto-detected on-device model: ${best.name} (${best.sourceLabel})"
                        }
                    }
                }

                _uiState.update {
                    it.copy(
                        messages = messages,
                        feeds = feeds,
                        articles = articles,
                        totalArticleCount = totalCount,
                        dbSizeBytes = dbSize,
                        queuedQueries = queue,
                        installedModels = installedModels,
                        modelsSizeBytes = modelsSize,
                        isOfflineVoicePackInstalled = voicePackReady,
                        isNeuralVoicePackInstalled = neuralPackReady,
                        offlineVoicePackBytes = voicePackBytes,
                        learnedAppCount = learnedApps,
                        statusBanner = autoDetectedBanner ?: it.statusBanner
                    )
                }
            }
        }
    }

    private fun loadArticlesFiltered(searchQuery: String, category: FeedCategory?): List<Article> {
        return if (searchQuery.isBlank()) {
            db.getRecentArticles(limit = 50, category = category)
        } else {
            val terms = LocalRagSearchEngine.extractSearchTerms(searchQuery)
            val fts = LocalRagSearchEngine.buildFtsQuery(terms.ifEmpty { listOf(searchQuery.trim()) })
            db.searchArticlesFts(fts, category = category, limit = 40).map { it.first }
        }
    }

    fun askQuestion(rawQuestion: String, fromVoice: Boolean = false) {
        val question = rawQuestion.trim()
        if (question.isEmpty()) return
        if (_uiState.value.isThinking) {
            val busyMsg = "JARVIS is still finishing the previous answer. Please try again in a moment."
            JarvisLog.w("ASK_MIC_UI", "Ignored question while isThinking=true (fromVoice=$fromVoice): \"$question\"")
            if (fromVoice) {
                JarvisVoiceService.inAppMicOwnsEngine.set(false)
                JarvisVoiceService.resumeAfterInApp(app)
                app.audioInputManager.reportError(AudioInputOwner.CONVERSATION_MIC, busyMsg)
                JarvisStateBus.update {
                    it.copy(
                        mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                        liveSubtitle = busyMsg,
                        statusNote = busyMsg
                    )
                }
            } else {
                showBanner(busyMsg)
            }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isThinking = true) }
            try {
                val outcome = app.intentDispatcher.dispatch(
                    rawInput = question,
                    allowDeviceControlRouting = true,
                    onUserMessagePersisted = { refreshMessagesOnly() }
                )

                if (outcome.learnedNewOnline) {
                    refreshAllState()
                } else {
                    refreshMessagesOnly()
                }

                if (fromVoice && prefs.settings.value.jarvisAutoSpeak) {
                    val toSpeak = outcome.spokenText.ifBlank {
                        com.turnedoff.app.ai.OnDeviceLlmEngine.cleanForSpeech(outcome.displayAnswer)
                    }
                    inAppVoice.speak(toSpeak)
                } else if (fromVoice) {
                    JarvisVoiceService.inAppMicOwnsEngine.set(false)
                    JarvisVoiceService.resumeAfterInApp(app)
                    JarvisStateBus.update {
                        it.copy(
                            mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                            liveSubtitle = ""
                        )
                    }
                }
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                val errMsg = "I heard \"$question\" but couldn't finish because $reason."
                JarvisLog.e("ACTION_RESULT", "MainViewModel.askQuestion threw exception: $errMsg", t)
                if (fromVoice) {
                    JarvisVoiceService.inAppMicOwnsEngine.set(false)
                    JarvisVoiceService.resumeAfterInApp(app)
                    app.audioInputManager.reportError(AudioInputOwner.CONVERSATION_MIC, errMsg)
                    JarvisStateBus.update {
                        it.copy(
                            mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                            liveSubtitle = errMsg
                        )
                    }
                } else {
                    showBanner(errMsg)
                }
            } finally {
                _uiState.update { it.copy(isThinking = false) }
            }
        }
    }

    fun startInAppVoice() {
        val current = _uiState.value
        JarvisLog.d(
            "ASK_MIC_UI",
            "startInAppVoice called isThinking=${current.isThinking} downloadingVoice=${current.isDownloadingVoicePack} " +
                "neuralReady=${current.isNeuralVoicePackInstalled} voskReady=${current.isOfflineVoicePackInstalled}"
        )
        if (current.isThinking) {
            val busyMsg = "JARVIS is still answering the previous message. Wait a moment and tap the mic again."
            app.audioInputManager.reportError(AudioInputOwner.CONVERSATION_MIC, busyMsg)
            JarvisStateBus.update { it.copy(liveSubtitle = busyMsg, statusNote = busyMsg) }
            showBanner(busyMsg)
            return
        }
        inAppVoice.startListening(isVoicePackDownloading = current.isDownloadingVoicePack)
    }

    fun reportMicPermissionDenied() {
        val msg = "Microphone permission denied. Allow RECORD_AUDIO in Android Settings to use voice."
        app.audioInputManager.reportError(AudioInputOwner.CONVERSATION_MIC, msg)
        JarvisStateBus.update {
            it.copy(
                mode = if (it.isBackgroundRunning) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE,
                liveSubtitle = msg,
                statusNote = msg
            )
        }
        showBanner(msg)
    }

    fun finishInAppDictationNow() {
        inAppVoice.finishDictationNow()
    }

    fun stopInAppVoice() {
        inAppVoice.stopAll()
    }

    fun setJarvisBackgroundEnabled(enabled: Boolean) {
        prefs.setJarvisBackgroundEnabled(enabled)
        if (enabled) {
            if (!offlineVoiceModelManager.isVoiceModelInstalled() && _uiState.value.networkStatus.isOnline && !_uiState.value.isDownloadingVoicePack) {
                downloadNeuralVoicePack(autoRestartBackground = true)
            }
            runCatching { JarvisVoiceService.startBackground(app) }
                .onFailure { showBanner("Enable Microphone permission to run JARVIS in the background.") }
        } else {
            JarvisVoiceService.stopBackground(app)
            showBanner("Background JARVIS listening turned off.")
        }
    }

    fun downloadNeuralVoicePack(autoRestartBackground: Boolean = false) {
        if (_uiState.value.isDownloadingVoicePack) return
        if (!_uiState.value.networkStatus.isOnline) {
            showBanner("Connect to Wi-Fi or data once to download the ~68 MB Neural Zipformer2 Voice Pack.")
            return
        }
        voicePackJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDownloadingVoicePack = true,
                    voicePackProgress = 0f,
                    voicePackStatusText = "Starting Neural Zipformer2 download (~68 MB)..."
                )
            }
            val result = offlineVoiceModelManager.downloadAndInstallNeuralModel { _, pct, detail ->
                _uiState.update {
                    it.copy(voicePackProgress = pct, voicePackStatusText = detail)
                }
            }
            _uiState.update {
                it.copy(isDownloadingVoicePack = false, voicePackProgress = 0f, voicePackStatusText = "")
            }
            if (result.isSuccess) {
                app.neuralVoiceEngine.shutdown()
                app.voskEngine.shutdown()
                showBanner("Modern Neural Zipformer2 Voice Pack installed! Ultra-accurate offline voice is active.")
                refreshAllState()
                if (autoRestartBackground || prefs.settings.value.jarvisBackgroundEnabled) {
                    runCatching { JarvisVoiceService.startBackground(app) }
                }
            } else {
                showBanner("Neural voice install failed: ${result.exceptionOrNull()?.message ?: "Network error"}")
            }
        }
    }

    fun downloadOfflineVoicePack(autoRestartBackground: Boolean = false) {
        if (_uiState.value.isDownloadingVoicePack) return
        if (!_uiState.value.networkStatus.isOnline) {
            showBanner("Connect to Wi-Fi or data once to download the 41 MB Offline Voice Pack.")
            return
        }
        voicePackJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDownloadingVoicePack = true,
                    voicePackProgress = 0f,
                    voicePackStatusText = "Starting offline voice pack download (~41 MB)..."
                )
            }
            val result = offlineVoiceModelManager.downloadAndInstallVoiceModel { _, pct, detail ->
                _uiState.update {
                    it.copy(voicePackProgress = pct, voicePackStatusText = detail)
                }
            }
            _uiState.update {
                it.copy(isDownloadingVoicePack = false, voicePackProgress = 0f, voicePackStatusText = "")
            }
            if (result.isSuccess) {
                app.voskEngine.shutdown()
                showBanner("Compact Offline Voice Pack installed! Fast real-time voice ready offline & online.")
                refreshAllState()
                if (autoRestartBackground || prefs.settings.value.jarvisBackgroundEnabled) {
                    runCatching { JarvisVoiceService.startBackground(app) }
                }
            } else {
                showBanner("Voice pack install failed: ${result.exceptionOrNull()?.message ?: "Network error"}")
            }
        }
    }

    fun cancelVoicePackDownload() {
        voicePackJob?.cancel()
        voicePackJob = null
        _uiState.update {
            it.copy(
                isDownloadingVoicePack = false,
                voicePackProgress = 0f,
                voicePackStatusText = "",
                statusBanner = "Offline voice pack download cancelled."
            )
        }
    }

    fun deleteOfflineVoicePack() {
        viewModelScope.launch(Dispatchers.IO) {
            app.neuralVoiceEngine.shutdown()
            app.voskEngine.shutdown()
            offlineVoiceModelManager.deleteVoiceModel()
            refreshAllState()
            showBanner("Offline voice pack removed.")
        }
    }

    fun setJarvisAutoSpeak(enabled: Boolean) {
        prefs.setJarvisAutoSpeak(enabled)
    }

    fun setJarvisDeviceControlEnabled(enabled: Boolean) {
        prefs.setJarvisDeviceControlEnabled(enabled)
        showBanner(
            if (enabled) "JARVIS Device Control enabled (requires saying \"Jarvis Assemble\" first)."
            else "JARVIS Device Control turned off."
        )
    }

    fun summonFloatingJarvisNow() {
        runCatching { JarvisVoiceService.summonNow(app) }
            .onFailure { showBanner("Grant Microphone & Floating Overlay permissions first.") }
    }

    fun clearLearnedAppLayouts() {
        viewModelScope.launch(Dispatchers.IO) {
            app.appUiMemoryStore.clearAll()
            _uiState.update { it.copy(learnedAppCount = 0) }
            showBanner("Cleared learned app UI layouts.")
        }
    }

    // --- Neural Speaker Verification (Owner Voiceprint) ---

    fun downloadSpeakerModel() {
        if (_uiState.value.isDownloadingSpeakerModel) return
        if (!_uiState.value.networkStatus.isOnline) {
            showBanner("Connect to Wi-Fi or data once to download the ~25.3 MB Speaker Verification model.")
            return
        }
        speakerModelJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDownloadingSpeakerModel = true,
                    speakerModelProgress = 0.02f,
                    speakerModelStatusText = "Starting WeSpeaker ResNet34-LM download (~25.3 MB)..."
                )
            }
            val result = app.speakerVerificationEngine.downloadSpeakerModel { pct, text ->
                _uiState.update {
                    it.copy(speakerModelProgress = pct, speakerModelStatusText = text)
                }
            }
            _uiState.update {
                it.copy(
                    isDownloadingSpeakerModel = false,
                    speakerModelProgress = 0f,
                    speakerModelStatusText = ""
                )
            }
            if (result.isSuccess) {
                app.speakerVerificationEngine.refreshState(
                    VoiceprintSensitivity.fromName(prefs.settings.value.voiceprintSensitivity)
                )
                showBanner("Neural Speaker Model installed! You can now enroll your 8-phrase Owner Voiceprint.")
            } else {
                showBanner("Speaker model download failed: ${result.exceptionOrNull()?.message ?: "Network error"}")
            }
        }
    }

    fun setVoiceprintEnabled(enabled: Boolean) {
        if (enabled && !app.speakerVerificationEngine.isOwnerEnrolled()) {
            showBanner("Enroll your 8-phrase Owner Voiceprint first before enabling speaker lock.")
            return
        }
        prefs.setVoiceprintEnabled(enabled)
        showBanner(
            if (enabled) "Owner Voiceprint active: JARVIS silently ignores non-owner voices."
            else "Owner Voiceprint paused."
        )
    }

    fun setVoiceprintSensitivity(sensitivity: VoiceprintSensitivity) {
        prefs.setVoiceprintSensitivity(sensitivity.name)
        app.speakerVerificationEngine.refreshState(sensitivity)
        showBanner("Voiceprint sensitivity set to ${sensitivity.displayName} (threshold ${sensitivity.threshold}).")
    }

    fun startVoiceprintEnrollment() {
        if (!app.speakerVerificationEngine.isSpeakerModelInstalled()) {
            showBanner("Install the ~25.3 MB Neural Speaker Model first.")
            return
        }
        enrollmentJob?.cancel()
        enrollmentEmbeddings.clear()
        _uiState.update {
            it.copy(
                isEnrollingVoiceprint = true,
                enrollmentStepIndex = 0,
                isRecordingEnrollmentPhrase = false,
                enrollmentMicLevel = 0f,
                enrollmentFeedback = "Tap Record and read phrase 1 aloud at your normal voice."
            )
        }
    }

    fun recordNextEnrollmentPhrase() {
        if (!_uiState.value.isEnrollingVoiceprint || _uiState.value.isRecordingEnrollmentPhrase) return
        val step = _uiState.value.enrollmentStepIndex
        if (step >= SpeakerVerificationEngine.REQUIRED_ENROLLMENT_PHRASES) return

        enrollmentJob?.cancel()
        enrollmentJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isRecordingEnrollmentPhrase = true,
                    enrollmentMicLevel = 0f,
                    enrollmentFeedback = "Listening... speak the phrase clearly (~2–4 seconds)."
                )
            }
            val recResult = app.voiceprintEnrollmentRecorder.recordPhrase(
                maxDurationMs = 4200L,
                onMicLevel = { level ->
                    _uiState.update { it.copy(enrollmentMicLevel = level) }
                }
            )
            _uiState.update { it.copy(isRecordingEnrollmentPhrase = false, enrollmentMicLevel = 0f) }

            if (recResult.isFailure) {
                val err = recResult.exceptionOrNull()?.message ?: "Recording failed."
                _uiState.update { it.copy(enrollmentFeedback = err) }
                return@launch
            }

            val samples = recResult.getOrThrow()
            val quality = SpeakerVerificationEngine.validateEnrollmentClip(samples)
            if (!quality.valid) {
                _uiState.update { it.copy(enrollmentFeedback = quality.reason) }
                return@launch
            }

            _uiState.update { it.copy(enrollmentFeedback = "Computing neural speaker embedding...") }
            val embedding = withContext(Dispatchers.Default) {
                app.speakerVerificationEngine.computeEmbedding(samples)
            }
            if (embedding == null) {
                _uiState.update {
                    it.copy(enrollmentFeedback = "Could not extract neural voice embedding. Try speaking clearly for at least 1.5s.")
                }
                return@launch
            }

            enrollmentEmbeddings.add(embedding)
            val nextStep = enrollmentEmbeddings.size
            if (nextStep >= SpeakerVerificationEngine.REQUIRED_ENROLLMENT_PHRASES) {
                val sens = VoiceprintSensitivity.fromName(prefs.settings.value.voiceprintSensitivity)
                val saveRes = withContext(Dispatchers.IO) {
                    app.speakerVerificationEngine.saveEnrolledProfile(enrollmentEmbeddings.toList(), sens)
                }
                if (saveRes.isSuccess) {
                    prefs.setVoiceprintEnabled(true)
                    enrollmentEmbeddings.clear()
                    _uiState.update {
                        it.copy(
                            isEnrollingVoiceprint = false,
                            enrollmentStepIndex = 0,
                            enrollmentFeedback = ""
                        )
                    }
                    showBanner("Owner Voiceprint enrolled & encrypted with Android Keystore! JARVIS now obeys your voice.")
                } else {
                    _uiState.update {
                        it.copy(enrollmentFeedback = "Failed to save encrypted voiceprint: ${saveRes.exceptionOrNull()?.message}")
                    }
                }
            } else {
                _uiState.update {
                    it.copy(
                        enrollmentStepIndex = nextStep,
                        enrollmentFeedback = "Phrase $nextStep captured! Tap Record for phrase ${nextStep + 1} of ${SpeakerVerificationEngine.REQUIRED_ENROLLMENT_PHRASES}."
                    )
                }
            }
        }
    }

    fun stopEnrollmentRecordingEarly() {
        app.voiceprintEnrollmentRecorder.requestStopEarly()
    }

    fun cancelVoiceprintEnrollment() {
        enrollmentJob?.cancel()
        app.voiceprintEnrollmentRecorder.requestStopEarly()
        enrollmentEmbeddings.clear()
        _uiState.update {
            it.copy(
                isEnrollingVoiceprint = false,
                enrollmentStepIndex = 0,
                isRecordingEnrollmentPhrase = false,
                enrollmentMicLevel = 0f,
                enrollmentFeedback = ""
            )
        }
    }

    fun deleteVoiceprint() {
        cancelVoiceprintEnrollment()
        viewModelScope.launch(Dispatchers.IO) {
            prefs.setVoiceprintEnabled(false)
            app.speakerVerificationEngine.deleteOwnerProfile(
                VoiceprintSensitivity.fromName(prefs.settings.value.voiceprintSensitivity)
            )
            showBanner("Owner Voiceprint deleted from device.")
        }
    }

    private suspend fun refreshMessagesOnly() {
        val msgs = withContext(Dispatchers.IO) {
            db.getChatMessages().filterNot {
                it.role == MessageRole.ASSISTANT &&
                    JarvisDeviceCommandExecutor.containsOnlyActionGarbage(it.content)
            }
        }
        _uiState.update { it.copy(messages = msgs) }
    }

    fun queueQuestionForNextSync(query: String) {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            db.insertQueuedQuery(cleaned)
            SyncScheduler.enqueueQueueFlushWhenOnline(app, prefs.settings.value.wifiOnlySync)
            val updatedQueue = db.getAllQueuedQueries()
            _uiState.update {
                it.copy(
                    queuedQueries = updatedQueue,
                    statusBanner = "Queued \"$cleaned\" — will fetch automatically when online."
                )
            }
        }
    }

    fun flushQueueNow() {
        if (!_uiState.value.networkStatus.isOnline) {
            showBanner("You are offline. Queued questions will sync automatically when you reconnect.")
            return
        }
        if (_uiState.value.isSyncing) return

        viewModelScope.launch {
            _uiState.update { it.copy(isSyncing = true, syncProgressText = "Answering queued questions...") }
            val answered = syncRepository.flushQueuedQueries()
            _uiState.update {
                it.copy(
                    isSyncing = false,
                    syncProgressText = "",
                    statusBanner = if (answered > 0) "Answered $answered queued question(s)." else "No pending queued questions."
                )
            }
            refreshAllState()
        }
    }

    fun deleteQueuedQuery(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            db.deleteQueuedQuery(id)
            _uiState.update { it.copy(queuedQueries = db.getAllQueuedQueries()) }
        }
    }

    fun syncNow() {
        if (_uiState.value.isSyncing) return
        val net = _uiState.value.networkStatus
        if (!net.isOnline) {
            showBanner("Offline mode active. Connect to Wi-Fi or data to refresh recent news.")
            return
        }
        if (_uiState.value.settings.wifiOnlySync && !net.isWifi) {
            showBanner("Wi-Fi-only sync is enabled. Connect to Wi-Fi or turn off the toggle in Settings.")
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSyncing = true, syncProgressText = "Starting secure HTTPS sync...") }
            val stats = syncRepository.syncAllEnabledFeedsAndQueue { done, total, feedName ->
                _uiState.update { it.copy(syncProgressText = "Syncing $done/$total: $feedName") }
            }
            val banner = when {
                stats.errorSummary != null -> "Sync failed: ${stats.errorSummary}"
                else -> buildString {
                    append("Synced ${stats.feedsSucceeded}/${stats.feedsAttempted} feeds (+${stats.newArticlesSaved} new)")
                    if (stats.queuedAnswered > 0) append(" · ${stats.queuedAnswered} queued answered")
                }
            }
            _uiState.update {
                it.copy(
                    isSyncing = false,
                    syncProgressText = "",
                    statusBanner = banner
                )
            }
            refreshAllState()
        }
    }

    fun toggleFeed(feedId: Long, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            db.setFeedEnabled(feedId, enabled)
            _uiState.update { it.copy(feeds = db.getAllFeeds()) }
        }
    }

    fun addCustomFeed(name: String, url: String, category: FeedCategory, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncing = true, syncProgressText = "Validating HTTPS feed or webpage...") }
            try {
                val result = syncRepository.testAndAddCustomFeed(name, url, category)
                if (result.isSuccess) {
                    val added = result.getOrThrow()
                    val msg = if (added.savedAsWebpage) {
                        "Saved webpage \"${added.displayName}\" into your Offline Knowledge Vault!"
                    } else {
                        "Added feed \"${added.displayName}\" (+${added.articlesSaved} articles cached)."
                    }
                    showBanner(msg)
                    refreshAllState()
                    onResult(null)
                } else {
                    onResult(result.exceptionOrNull()?.message ?: "Could not add URL.")
                }
            } catch (t: Throwable) {
                onResult(t.message ?: "Could not load that URL.")
            } finally {
                _uiState.update { it.copy(isSyncing = false, syncProgressText = "") }
            }
        }
    }

    fun deleteCustomFeed(feedId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            db.deleteCustomFeed(feedId)
            _uiState.update { it.copy(feeds = db.getAllFeeds(), statusBanner = "Removed custom feed.") }
        }
    }

    fun updateFeedCategoryFilter(category: FeedCategory?) {
        _uiState.update { it.copy(selectedFeedCategory = category) }
        refreshArticlesOnly()
    }

    fun updateArticleSearchQuery(query: String) {
        _uiState.update { it.copy(articleSearchQuery = query) }
        refreshArticlesOnly()
    }

    private fun refreshArticlesOnly() {
        viewModelScope.launch(Dispatchers.IO) {
            val state = _uiState.value
            val articles = loadArticlesFiltered(state.articleSearchQuery, state.selectedFeedCategory)
            _uiState.update { it.copy(articles = articles) }
        }
    }

    fun openArticleById(articleId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val article = db.getArticleById(articleId)
            if (article != null) {
                _uiState.update { it.copy(readerArticle = article) }
            } else {
                showBanner("Article was pruned from local cache.")
            }
        }
    }

    fun openArticle(article: Article) {
        _uiState.update { it.copy(readerArticle = article) }
    }

    fun closeReader() {
        _uiState.update { it.copy(readerArticle = null) }
    }

    // --- Model Manager ---

    fun downloadCatalogModel(item: ModelCatalogItem) {
        if (!_uiState.value.networkStatus.isOnline) {
            showBanner("Connect to Wi-Fi to download an on-device LLM model.")
            return
        }
        if (_uiState.value.activeDownloadId != null) return

        downloadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    activeDownloadId = item.id,
                    downloadProgress = 0f,
                    downloadStatusText = "Starting ${item.name}..."
                )
            }
            val result = modelManager.downloadCatalogModel(item) { read, total ->
                val pct = if (total > 0L) (read.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                val progressLabel = if (total > 0L) {
                    "${com.turnedoff.app.ai.ModelManager.formatBytes(read)} / ${com.turnedoff.app.ai.ModelManager.formatBytes(total)}"
                } else {
                    com.turnedoff.app.ai.ModelManager.formatBytes(read)
                }
                _uiState.update {
                    it.copy(downloadProgress = pct, downloadStatusText = "Downloading ${item.name}: $progressLabel")
                }
            }

            _uiState.update { it.copy(activeDownloadId = null, downloadProgress = 0f, downloadStatusText = "") }
            if (result.isSuccess) {
                val installed = result.getOrThrow()
                prefs.setActiveModel(installed.filePath, installed.name)
                showBanner("${installed.name} ready for 100% offline inference!")
                refreshAllState()
            } else {
                showBanner("Model download failed: ${result.exceptionOrNull()?.message ?: "Error"}")
            }
        }
    }

    fun cancelModelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _uiState.update {
            it.copy(
                activeDownloadId = null,
                downloadProgress = 0f,
                downloadStatusText = "",
                statusBanner = "Model download cancelled."
            )
        }
    }

    fun importLocalModel(uri: Uri) {
        if (_uiState.value.activeDownloadId != null) return
        downloadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    activeDownloadId = "import",
                    downloadProgress = 0f,
                    downloadStatusText = "Importing local model file..."
                )
            }
            val result = modelManager.importLocalModel(uri) { copied, total ->
                val pct = if (total > 0L) (copied.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                _uiState.update {
                    it.copy(
                        downloadProgress = pct,
                        downloadStatusText = "Importing: ${com.turnedoff.app.ai.ModelManager.formatBytes(copied)}"
                    )
                }
            }
            _uiState.update { it.copy(activeDownloadId = null, downloadProgress = 0f, downloadStatusText = "") }
            if (result.isSuccess) {
                val installed = result.getOrThrow()
                prefs.setActiveModel(installed.filePath, installed.name)
                showBanner("Imported ${installed.name} for offline AI.")
                refreshAllState()
            } else {
                showBanner(result.exceptionOrNull()?.message ?: "Model import failed.")
            }
        }
    }

    fun rescanDeviceModels() {
        if (_uiState.value.isScanningModels) return
        viewModelScope.launch {
            _uiState.update { it.copy(isScanningModels = true) }
            val discovered = withContext(Dispatchers.IO) {
                modelManager.listInstalledModels()
            }
            _uiState.update {
                it.copy(
                    isScanningModels = false,
                    installedModels = discovered,
                    modelsSizeBytes = discovered.sumOf { m -> m.sizeBytes }
                )
            }
            if (discovered.isEmpty()) {
                showBanner("No .task/.bin models detected automatically. Tap \"Scan Folder\" to select Downloads or your models folder.")
            } else {
                val activePath = prefs.settings.value.activeModelPath
                if (activePath.isNullOrBlank()) {
                    val best = com.turnedoff.app.ai.ModelManager.pickBestModelForAutoActivation(discovered)
                    if (best != null) {
                        prefs.setActiveModel(best.filePath, best.name)
                        showBanner("Auto-detected & activated ${best.name} (${discovered.size} model(s) found).")
                        return@launch
                    }
                }
                showBanner("Detected ${discovered.size} on-device model(s).")
            }
        }
    }

    fun scanFolderForModels(treeUri: Uri) {
        if (_uiState.value.activeDownloadId != null) return
        downloadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    activeDownloadId = "folder_scan",
                    downloadProgress = 0f,
                    downloadStatusText = "Scanning selected folder for .task / .bin models..."
                )
            }
            val result = modelManager.scanDocumentTreeAndImport(treeUri) { copied, total, statusText ->
                val pct = if (total > 0L) (copied.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                _uiState.update {
                    it.copy(downloadProgress = pct, downloadStatusText = statusText)
                }
            }
            _uiState.update { it.copy(activeDownloadId = null, downloadProgress = 0f, downloadStatusText = "") }
            if (result.isSuccess) {
                val found = result.getOrDefault(emptyList())
                if (found.isEmpty()) {
                    showBanner("No .task / .bin LLM models found in that folder.")
                } else {
                    val best = com.turnedoff.app.ai.ModelManager.pickBestModelForAutoActivation(found) ?: found.first()
                    prefs.setActiveModel(best.filePath, best.name)
                    showBanner("Detected & activated ${best.name} (${found.size} model(s) imported).")
                    refreshAllState()
                }
            } else {
                showBanner("Folder scan failed: ${result.exceptionOrNull()?.message ?: "Permission error"}")
            }
        }
    }

    fun selectActiveModel(model: InstalledModel?) {
        if (model != null && !model.contentUri.isNullOrBlank()) {
            // Scoped Storage MediaStore model -> import into app storage so MediaPipe can read it reliably
            importLocalModel(Uri.parse(model.contentUri))
            return
        }
        viewModelScope.launch {
            llmEngine.release()
            prefs.setActiveModel(
                path = model?.filePath,
                name = model?.name,
                explicitInstantRag = model == null
            )
            showBanner(
                if (model != null) "Active AI engine: ${model.name}"
                else "Switched to Instant Offline RAG Engine (0 MB RAM overhead)"
            )
        }
    }

    fun deleteInstalledModel(model: InstalledModel) {
        if (!model.isManaged) {
            showBanner("External model files in ${model.sourceLabel} are kept safe and not deleted by turnedoff.")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            if (prefs.settings.value.activeModelPath == model.filePath) {
                llmEngine.release()
                prefs.setActiveModel(null, null, explicitInstantRag = null)
            }
            modelManager.deleteModel(model.filePath)
            showBanner("Deleted ${model.name}.")
            refreshAllState()
        }
    }

    // --- Settings ---

    fun setWifiOnlySync(enabled: Boolean) {
        prefs.setWifiOnlySync(enabled)
        SyncScheduler.schedulePeriodicSync(app, prefs.settings.value.autoSyncIntervalHours, enabled)
    }

    fun setAutoSyncIntervalHours(hours: Int) {
        prefs.setAutoSyncIntervalHours(hours)
        SyncScheduler.schedulePeriodicSync(app, hours, prefs.settings.value.wifiOnlySync)
    }

    fun setRetentionDays(days: Int) {
        prefs.setRetentionDays(days)
        viewModelScope.launch(Dispatchers.IO) {
            db.pruneExpiredArticles(days)
            refreshAllState()
        }
    }

    fun clearChatHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            db.clearChatHistory()
            refreshMessagesOnly()
            showBanner("Local chat history cleared.")
        }
    }

    fun clearCachedArticles() {
        viewModelScope.launch(Dispatchers.IO) {
            db.clearAllArticles()
            prefs.setLastSyncTimestamp(0L)
            refreshAllState()
            showBanner("Cached offline articles cleared.")
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }

    private fun showBanner(msg: String) {
        _uiState.update { it.copy(statusBanner = msg) }
    }

    companion object {
        private const val UPDATE_CHECK_THROTTLE_MS = 6L * 60L * 60L * 1000L // 6 hours

        fun factory(app: TurnedOffApp): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return MainViewModel(app) as T
            }
        }
    }
}
