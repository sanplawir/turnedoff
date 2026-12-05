package com.turnedoff.app.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.turnedoff.app.MainActivity
import com.turnedoff.app.R
import com.turnedoff.app.TurnedOffApp
import com.turnedoff.app.ai.QueryIntent
import com.turnedoff.app.data.ChatMessage
import com.turnedoff.app.data.MessageRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Foreground microphone service for JARVIS ("Jarvis Assemble") + Floating Robot Orb.
 *
 * Engine Priority:
 * 1. Embedded 100% offline Vosk + AudioRecord engine (zero internet, zero timeouts,
 *    zero system beeps, continuous real-time wake-phrase + live offline dictation).
 * 2. Fallback: Android On-Device SpeechRecognizer (API 31+) / System SpeechRecognizer
 *    (now properly visible via AndroidManifest <queries>).
 */
class JarvisVoiceService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var systemRecognizer: SpeechRecognizer? = null
    private var speaker: JarvisSpeaker? = null
    private var overlayManager: JarvisOverlayManager? = null

    private var isBackgroundMode = false
    private var currentMode = JarvisMode.IDLE
    private var isDestroyed = false
    private var usingVosk = false

    private val hideOverlayRunnable = Runnable {
        if (currentMode == JarvisMode.WAKE_LISTENING || currentMode == JarvisMode.IDLE) {
            overlayManager?.hide()
            if (!isBackgroundMode) {
                stopServiceCleanly()
            }
        }
    }

    private val restartSystemListenRunnable = Runnable {
        if (!isDestroyed && !usingVosk &&
            (currentMode == JarvisMode.WAKE_LISTENING || currentMode == JarvisMode.COMMAND_LISTENING)
        ) {
            startSystemSpeechRecognitionInternal()
        }
    }

    private val voskListener = object : VoskOfflineVoiceEngine.Listener {
        override fun onWakePhraseDetected(trailingCommand: String) {
            mainHandler.post {
                if (!isDestroyed) {
                    summonJarvisOverlay(trailingCommand)
                }
            }
        }

        override fun onDictationPartial(partialText: String) {
            mainHandler.post {
                if (!isDestroyed && currentMode == JarvisMode.COMMAND_LISTENING) {
                    val caption = "\"$partialText\""
                    JarvisStateBus.update { it.copy(liveSubtitle = caption, lastTranscript = partialText) }
                    overlayManager?.update(JarvisMode.COMMAND_LISTENING, caption)
                }
            }
        }

        override fun onDictationFinal(finalText: String) {
            mainHandler.post {
                if (isDestroyed) return@post
                if (finalText.isNotBlank()) {
                    handleUserSpokenQuestion(finalText)
                } else {
                    val msg = "Didn't hear a question. Tap the robot to speak again."
                    JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = msg) }
                    overlayManager?.update(JarvisMode.IDLE, msg)
                    if (isBackgroundMode) {
                        transitionToWakeStandby()
                        mainHandler.postDelayed(hideOverlayRunnable, 4500L)
                    } else {
                        mainHandler.postDelayed(hideOverlayRunnable, 4500L)
                    }
                }
            }
        }

        override fun onEngineError(message: String) {
            mainHandler.post {
                if (isDestroyed) return@post
                JarvisStateBus.update { it.copy(statusNote = message, liveSubtitle = message) }
                overlayManager?.update(JarvisMode.IDLE, message)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        overlayManager = JarvisOverlayManager(
            context = this,
            onOrbTap = {
                mainHandler.removeCallbacks(hideOverlayRunnable)
                speaker?.stop()
                beginCommandListening()
            },
            onDismissTap = {
                mainHandler.removeCallbacks(hideOverlayRunnable)
                speaker?.stop()
                overlayManager?.hide()
                if (isBackgroundMode) {
                    transitionToWakeStandby()
                } else {
                    stopServiceCleanly()
                }
            },
            onOpenAppTap = {
                val openIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                runCatching { startActivity(openIntent) }
            }
        )

        speaker = JarvisSpeaker(
            context = this,
            onSubtitleUpdate = { subtitle ->
                JarvisStateBus.update { it.copy(liveSubtitle = subtitle) }
                overlayManager?.update(currentMode, subtitle)
            },
            onSpeakingStateChanged = { speaking ->
                if (speaking) {
                    currentMode = JarvisMode.SPEAKING
                    pauseAllRecognition()
                    JarvisStateBus.update { it.copy(mode = JarvisMode.SPEAKING) }
                    overlayManager?.update(JarvisMode.SPEAKING, JarvisStateBus.state.value.liveSubtitle)
                }
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_BACKGROUND

        if (action == ACTION_STOP_BACKGROUND) {
            (application as? TurnedOffApp)?.preferences?.setJarvisBackgroundEnabled(false)
            stopServiceCleanly()
            return START_NOT_STICKY
        }

        if (action == ACTION_PAUSE_FOR_INAPP) {
            pauseAllRecognition()
            return if (isBackgroundMode) START_STICKY else START_NOT_STICKY
        }

        if (action == ACTION_RESUME_AFTER_INAPP) {
            if (isBackgroundMode && currentMode != JarvisMode.SPEAKING && currentMode != JarvisMode.THINKING) {
                transitionToWakeStandby()
            }
            return if (isBackgroundMode) START_STICKY else START_NOT_STICKY
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMic) {
            JarvisStateBus.update {
                it.copy(
                    isBackgroundRunning = false,
                    mode = JarvisMode.IDLE,
                    statusNote = "Microphone permission is required for JARVIS voice."
                )
            }
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundSafe()) {
            JarvisStateBus.update {
                it.copy(
                    isBackgroundRunning = false,
                    mode = JarvisMode.IDLE,
                    statusNote = "Unable to start background microphone service on this device."
                )
            }
            stopSelf()
            return START_NOT_STICKY
        }

        val app = application as? TurnedOffApp
        usingVosk = app?.offlineVoiceModelManager?.isVoiceModelInstalled() == true

        when (action) {
            ACTION_SUMMON_NOW, ACTION_TEST_SPEAK_OVERLAY -> {
                isBackgroundMode = app?.preferences?.settings?.value?.jarvisBackgroundEnabled == true
                JarvisStateBus.update { it.copy(isBackgroundRunning = isBackgroundMode) }
                summonJarvisOverlay(trailingCommand = "")
            }

            else -> {
                isBackgroundMode = true
                app?.preferences?.setJarvisBackgroundEnabled(true)
                val readyMsg = if (usingVosk) {
                    "100% Offline Engine ready · Say \"Jarvis Assemble\"..."
                } else {
                    "Standing by for \"Jarvis Assemble\" (install 41 MB Offline Voice Pack for Airplane Mode)..."
                }
                JarvisStateBus.update {
                    it.copy(
                        isBackgroundRunning = true,
                        mode = JarvisMode.WAKE_LISTENING,
                        liveSubtitle = readyMsg,
                        statusNote = null
                    )
                }
                transitionToWakeStandby()
            }
        }

        return if (isBackgroundMode) START_STICKY else START_NOT_STICKY
    }

    private fun startForegroundSafe(): Boolean {
        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun transitionToWakeStandby() {
        currentMode = JarvisMode.WAKE_LISTENING
        val app = application as? TurnedOffApp
        val modelPath = app?.offlineVoiceModelManager?.getVoiceModelPath()
        usingVosk = modelPath != null

        JarvisStateBus.update {
            it.copy(
                isBackgroundRunning = isBackgroundMode,
                mode = JarvisMode.WAKE_LISTENING,
                liveSubtitle = if (usingVosk) "Offline Standby · Say \"Jarvis Assemble\""
                else "Standing by for \"Jarvis Assemble\"..."
            )
        }

        if (modelPath != null && app != null) {
            stopSystemSpeechRecognitionInternal()
            val started = app.voskEngine.start(modelPath, VoskOfflineVoiceEngine.ListenMode.WAKE_PHRASE, voskListener)
            if (!started) {
                usingVosk = false
                scheduleSystemListenRestart(400L)
            }
        } else {
            scheduleSystemListenRestart(300L)
        }
    }

    private fun summonJarvisOverlay(trailingCommand: String) {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        pauseAllRecognition()

        if (trailingCommand.isNotBlank()) {
            overlayManager?.show(JarvisMode.THINKING, "Heard: \"$trailingCommand\"")
            handleUserSpokenQuestion(trailingCommand)
        } else {
            val greeting = "JARVIS online. How can I help you?"
            currentMode = JarvisMode.SPEAKING
            JarvisStateBus.update { it.copy(mode = JarvisMode.SPEAKING, liveSubtitle = greeting) }
            overlayManager?.show(JarvisMode.SPEAKING, greeting)
            speaker?.speak(greeting) {
                if (!isDestroyed) {
                    beginCommandListening()
                }
            }
        }
    }

    private fun beginCommandListening() {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        currentMode = JarvisMode.COMMAND_LISTENING
        val app = application as? TurnedOffApp
        val modelPath = app?.offlineVoiceModelManager?.getVoiceModelPath()
        usingVosk = modelPath != null

        val promptMsg = if (usingVosk) "Listening offline... ask JARVIS anything." else "Listening... ask JARVIS anything."
        JarvisStateBus.update {
            it.copy(
                mode = JarvisMode.COMMAND_LISTENING,
                liveSubtitle = promptMsg
            )
        }
        overlayManager?.show(JarvisMode.COMMAND_LISTENING, promptMsg)

        if (modelPath != null && app != null) {
            stopSystemSpeechRecognitionInternal()
            val started = app.voskEngine.start(modelPath, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, voskListener)
            if (!started) {
                usingVosk = false
                scheduleSystemListenRestart(150L)
            }
        } else {
            scheduleSystemListenRestart(150L)
        }
    }

    private fun handleUserSpokenQuestion(question: String) {
        pauseAllRecognition()
        currentMode = JarvisMode.THINKING
        JarvisStateBus.update {
            it.copy(
                mode = JarvisMode.THINKING,
                lastTranscript = question,
                liveSubtitle = "Thinking: \"$question\""
            )
        }
        overlayManager?.show(JarvisMode.THINKING, "Thinking: \"$question\"")

        serviceScope.launch {
            val app = application as? TurnedOffApp
            if (app == null) {
                speakAnswerAndFinish("I could not access local storage right now.")
                return@launch
            }

            val response = withContext(Dispatchers.IO) {
                runCatching {
                    val priorHistory = app.database.getChatMessages(limit = 20).takeLast(6)
                    app.database.insertChatMessage(
                        ChatMessage(
                            role = MessageRole.USER,
                            content = question,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                    var retrieval = app.ragEngine.retrieve(question, limit = 5)
                    val isOnline = app.connectivityObserver.status.value.isOnline
                    var learnedOnline = false
                    if (isOnline && (!retrieval.hasStrongMatch || retrieval.intent == QueryIntent.NEWS_BRIEFING)) {
                        val fetched = app.broadKnowledgeFetcher.fetchBroadKnowledge(
                            query = question,
                            intent = retrieval.intent,
                            includeNews = retrieval.intent == QueryIntent.NEWS_BRIEFING
                        )
                        if (fetched.isNotEmpty()) {
                            app.database.upsertArticles(fetched)
                            learnedOnline = true
                            retrieval = app.ragEngine.retrieve(question, limit = 5)
                        }
                    }
                    val settings = app.preferences.settings.value
                    val res = app.llmEngine.answerWithRag(
                        userQuery = question,
                        retrieval = retrieval,
                        totalCachedArticles = app.database.getArticleCount(),
                        lastSyncTimestamp = settings.lastSyncTimestamp,
                        activeModelPath = settings.activeModelPath,
                        activeModelName = settings.activeModelName,
                        maxTokens = settings.maxTokens,
                        isOnline = isOnline,
                        justLearnedOnline = learnedOnline,
                        recentHistory = priorHistory
                    )
                    app.database.insertChatMessage(
                        ChatMessage(
                            role = MessageRole.ASSISTANT,
                            content = res.answer,
                            citations = res.citations,
                            engineUsed = res.engineUsed,
                            timestamp = System.currentTimeMillis(),
                            canQueue = res.canQueue,
                            queuedQuery = if (res.canQueue) question else null
                        )
                    )
                    res
                }.getOrNull()
            }

            val spoken = response?.spokenSummary?.ifBlank { response.answer }
                ?: "Sorry, I ran into an issue answering that offline."
            speakAnswerAndFinish(spoken)
        }
    }

    private fun speakAnswerAndFinish(spokenText: String) {
        currentMode = JarvisMode.SPEAKING
        pauseAllRecognition()
        JarvisStateBus.update { it.copy(mode = JarvisMode.SPEAKING, liveSubtitle = spokenText.take(140)) }
        overlayManager?.show(JarvisMode.SPEAKING, spokenText.take(140))

        speaker?.speak(spokenText) {
            if (isDestroyed) return@speak
            if (isBackgroundMode) {
                transitionToWakeStandby()
                overlayManager?.update(JarvisMode.WAKE_LISTENING, "Tap robot to ask again, or say \"Jarvis Assemble\".")
                mainHandler.removeCallbacks(hideOverlayRunnable)
                mainHandler.postDelayed(hideOverlayRunnable, 5500L)
            } else {
                currentMode = JarvisMode.IDLE
                JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE) }
                overlayManager?.update(JarvisMode.IDLE, "Tap robot to ask another question.")
                mainHandler.removeCallbacks(hideOverlayRunnable)
                mainHandler.postDelayed(hideOverlayRunnable, 7000L)
            }
        }
    }

    private fun pauseAllRecognition() {
        (application as? TurnedOffApp)?.voskEngine?.setPaused(true)
        stopSystemSpeechRecognitionInternal()
    }

    private fun scheduleSystemListenRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartSystemListenRunnable)
        mainHandler.postDelayed(restartSystemListenRunnable, delayMs)
    }

    private fun createBestSystemRecognizer(): SpeechRecognizer? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val onDeviceOk = runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(this) }.getOrDefault(false)
            if (onDeviceOk) {
                val created = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(this) }.getOrNull()
                if (created != null) return created
            }
        }
        val standardOk = runCatching { SpeechRecognizer.isRecognitionAvailable(this) }.getOrDefault(false)
        if (standardOk) {
            return runCatching { SpeechRecognizer.createSpeechRecognizer(this) }.getOrNull()
        }
        return null
    }

    private fun startSystemSpeechRecognitionInternal() {
        if (isDestroyed || usingVosk) return
        stopSystemSpeechRecognitionInternal()

        val recognizer = createBestSystemRecognizer()
        if (recognizer == null) {
            val msg = "Install the 41 MB Offline Voice Pack in the JARVIS tab for 100% offline voice!"
            JarvisStateBus.update { it.copy(statusNote = msg, liveSubtitle = msg) }
            overlayManager?.update(JarvisMode.IDLE, msg)
            return
        }

        try {
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isBlank()) return

                    if (currentMode == JarvisMode.WAKE_LISTENING) {
                        val match = WakePhraseMatcher.match(text)
                        if (match.matched) {
                            summonJarvisOverlay(match.trailingCommand)
                        }
                    } else if (currentMode == JarvisMode.COMMAND_LISTENING) {
                        JarvisStateBus.update { it.copy(liveSubtitle = "\"$text\"", lastTranscript = text) }
                        overlayManager?.update(JarvisMode.COMMAND_LISTENING, "\"$text\"")
                    }
                }

                override fun onResults(results: Bundle?) {
                    val candidates = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        .orEmpty()
                    val best = candidates.firstOrNull()?.trim().orEmpty()

                    if (currentMode == JarvisMode.WAKE_LISTENING) {
                        val match = candidates.firstNotNullOfOrNull { c ->
                            WakePhraseMatcher.match(c).takeIf { it.matched }
                        }
                        if (match != null) {
                            summonJarvisOverlay(match.trailingCommand)
                        } else if (isBackgroundMode) {
                            scheduleSystemListenRestart(350L)
                        }
                    } else if (currentMode == JarvisMode.COMMAND_LISTENING) {
                        if (best.isNotBlank()) {
                            handleUserSpokenQuestion(best)
                        } else {
                            val fallbackPartial = JarvisStateBus.state.value.lastTranscript.trim()
                            if (fallbackPartial.isNotBlank()) {
                                handleUserSpokenQuestion(fallbackPartial)
                            } else if (isBackgroundMode) {
                                overlayManager?.hide()
                                transitionToWakeStandby()
                            } else {
                                overlayManager?.update(JarvisMode.IDLE, "Didn't catch that. Tap robot to try again.")
                                mainHandler.postDelayed(hideOverlayRunnable, 4000L)
                            }
                        }
                    }
                }

                override fun onError(error: Int) {
                    if (isDestroyed) return
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        stopServiceCleanly()
                        return
                    }

                    val offlineError = error == SpeechRecognizer.ERROR_NETWORK ||
                        error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                        error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED

                    if (currentMode == JarvisMode.WAKE_LISTENING && isBackgroundMode) {
                        scheduleSystemListenRestart(if (offlineError) 2500L else 500L)
                    } else if (currentMode == JarvisMode.COMMAND_LISTENING) {
                        val msg = if (offlineError) {
                            "System speech needs internet here. Install the 41 MB Offline Voice Pack in the JARVIS tab for 100% offline voice!"
                        } else {
                            "Didn't catch that. Tap the robot to try again."
                        }
                        JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = msg) }
                        overlayManager?.update(JarvisMode.IDLE, msg)
                        if (isBackgroundMode) {
                            transitionToWakeStandby()
                        }
                        mainHandler.postDelayed(hideOverlayRunnable, 5500L)
                    }
                }
            })

            val app = application as? TurnedOffApp
            val isOffline = app?.connectivityObserver?.status?.value?.isOnline == false
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                if (isOffline) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }

            systemRecognizer = recognizer
            recognizer.startListening(intent)
        } catch (_: Throwable) {
            if (isBackgroundMode && currentMode == JarvisMode.WAKE_LISTENING) {
                scheduleSystemListenRestart(1800L)
            }
        }
    }

    private fun stopSystemSpeechRecognitionInternal() {
        mainHandler.removeCallbacks(restartSystemListenRunnable)
        runCatching {
            systemRecognizer?.cancel()
            systemRecognizer?.destroy()
        }
        systemRecognizer = null
    }

    private fun stopServiceCleanly() {
        isBackgroundMode = false
        currentMode = JarvisMode.IDLE
        mainHandler.removeCallbacksAndMessages(null)
        (application as? TurnedOffApp)?.voskEngine?.stop()
        stopSystemSpeechRecognitionInternal()
        speaker?.stop()
        overlayManager?.hide()
        JarvisStateBus.update {
            it.copy(
                isBackgroundRunning = false,
                mode = JarvisMode.IDLE,
                liveSubtitle = "",
                isOverlayShowing = false
            )
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        isDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        (application as? TurnedOffApp)?.voskEngine?.stop()
        stopSystemSpeechRecognitionInternal()
        speaker?.shutdown()
        overlayManager?.hide()
        serviceScope.cancel()
        JarvisStateBus.update {
            it.copy(
                isBackgroundRunning = false,
                mode = JarvisMode.IDLE,
                isOverlayShowing = false
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "JARVIS Offline Voice",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps JARVIS listening offline in the background for \"Jarvis Assemble\"."
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            3001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, JarvisVoiceService::class.java).apply {
            action = ACTION_STOP_BACKGROUND
        }
        val stopPi = PendingIntent.getService(
            this,
            3002,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val summonIntent = Intent(this, JarvisVoiceService::class.java).apply {
            action = ACTION_SUMMON_NOW
        }
        val summonPi = PendingIntent.getService(
            this,
            3003,
            summonIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val engineNote = if ((application as? TurnedOffApp)?.offlineVoiceModelManager?.isVoiceModelInstalled() == true) {
            "100% Offline Active · Say \"Jarvis Assemble\" anywhere."
        } else {
            "Say \"Jarvis Assemble\" anywhere to summon JARVIS."
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("JARVIS Active")
            .setContentText(engineNote)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "Summon Now", summonPi)
            .addAction(0, "Turn Off", stopPi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "turnedoff_jarvis_voice"
        private const val NOTIFICATION_ID = 3010

        const val ACTION_START_BACKGROUND = "com.turnedoff.app.action.START_JARVIS_BG"
        const val ACTION_STOP_BACKGROUND = "com.turnedoff.app.action.STOP_JARVIS_BG"
        const val ACTION_SUMMON_NOW = "com.turnedoff.app.action.SUMMON_JARVIS_NOW"
        const val ACTION_TEST_SPEAK_OVERLAY = "com.turnedoff.app.action.TEST_JARVIS_OVERLAY"
        const val ACTION_PAUSE_FOR_INAPP = "com.turnedoff.app.action.PAUSE_FOR_INAPP"
        const val ACTION_RESUME_AFTER_INAPP = "com.turnedoff.app.action.RESUME_AFTER_INAPP"

        fun startBackground(context: Context) {
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_START_BACKGROUND
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun summonNow(context: Context) {
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_SUMMON_NOW
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopBackground(context: Context) {
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_STOP_BACKGROUND
            }
            runCatching { context.startService(intent) }
        }

        fun pauseForInApp(context: Context) {
            if (!JarvisStateBus.state.value.isBackgroundRunning) return
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_PAUSE_FOR_INAPP
            }
            runCatching { context.startService(intent) }
        }

        fun resumeAfterInApp(context: Context) {
            if (!JarvisStateBus.state.value.isBackgroundRunning) return
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_RESUME_AFTER_INAPP
            }
            runCatching { context.startService(intent) }
        }
    }
}
