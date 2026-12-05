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
 * Foreground microphone service that listens for the wake phrase "Jarvis Assemble"
 * when toggled ON by the user, pops up the floating JARVIS robot orb + live subtitles,
 * processes questions offline via TurnedOffApp's JARVIS engine, and speaks replies aloud.
 */
class JarvisVoiceService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var speechRecognizer: SpeechRecognizer? = null
    private var speaker: JarvisSpeaker? = null
    private var overlayManager: JarvisOverlayManager? = null

    private var isBackgroundMode = false
    private var currentMode = JarvisMode.IDLE
    private var isDestroyed = false

    private val hideOverlayRunnable = Runnable {
        if (currentMode == JarvisMode.WAKE_LISTENING || currentMode == JarvisMode.IDLE) {
            overlayManager?.hide()
            if (!isBackgroundMode) {
                stopServiceCleanly()
            }
        }
    }

    private val restartListenRunnable = Runnable {
        if (!isDestroyed && (currentMode == JarvisMode.WAKE_LISTENING || currentMode == JarvisMode.COMMAND_LISTENING)) {
            startSpeechRecognitionInternal()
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

        when (action) {
            ACTION_SUMMON_NOW -> {
                val app = application as? TurnedOffApp
                isBackgroundMode = app?.preferences?.settings?.value?.jarvisBackgroundEnabled == true
                JarvisStateBus.update { it.copy(isBackgroundRunning = isBackgroundMode) }
                summonJarvisOverlay(trailingCommand = "")
            }

            ACTION_TEST_SPEAK_OVERLAY -> {
                val app = application as? TurnedOffApp
                isBackgroundMode = app?.preferences?.settings?.value?.jarvisBackgroundEnabled == true
                JarvisStateBus.update { it.copy(isBackgroundRunning = isBackgroundMode) }
                showGreetingAndListen(demoOnly = false)
            }

            else -> {
                isBackgroundMode = true
                (application as? TurnedOffApp)?.preferences?.setJarvisBackgroundEnabled(true)
                JarvisStateBus.update {
                    it.copy(
                        isBackgroundRunning = true,
                        mode = JarvisMode.WAKE_LISTENING,
                        liveSubtitle = "Listening for \"Jarvis Assemble\"...",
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
        JarvisStateBus.update {
            it.copy(
                isBackgroundRunning = isBackgroundMode,
                mode = JarvisMode.WAKE_LISTENING,
                liveSubtitle = "Standing by for \"Jarvis Assemble\"..."
            )
        }
        scheduleListenRestart(300L)
    }

    private fun summonJarvisOverlay(trailingCommand: String) {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        stopSpeechRecognitionInternal()

        if (trailingCommand.isNotBlank()) {
            overlayManager?.show(JarvisMode.THINKING, "Heard: \"$trailingCommand\"")
            handleUserSpokenQuestion(trailingCommand)
        } else {
            showGreetingAndListen(demoOnly = false)
        }
    }

    private fun showGreetingAndListen(demoOnly: Boolean) {
        val greeting = "JARVIS online. How can I help you?"
        currentMode = JarvisMode.SPEAKING
        JarvisStateBus.update { it.copy(mode = JarvisMode.SPEAKING, liveSubtitle = greeting) }
        overlayManager?.show(JarvisMode.SPEAKING, greeting)
        speaker?.speak(greeting) {
            if (!isDestroyed && !demoOnly) {
                beginCommandListening()
            }
        }
    }

    private fun beginCommandListening() {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        currentMode = JarvisMode.COMMAND_LISTENING
        JarvisStateBus.update {
            it.copy(
                mode = JarvisMode.COMMAND_LISTENING,
                liveSubtitle = "Listening... ask JARVIS anything."
            )
        }
        overlayManager?.show(JarvisMode.COMMAND_LISTENING, "Listening... ask JARVIS anything.")
        scheduleListenRestart(150L)
    }

    private fun handleUserSpokenQuestion(question: String) {
        stopSpeechRecognitionInternal()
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
                    if (isOnline && (!retrieval.hasStrongMatch || retrieval.intent == com.turnedoff.app.ai.QueryIntent.NEWS_BRIEFING)) {
                        val fetched = app.broadKnowledgeFetcher.fetchBroadKnowledge(
                            query = question,
                            intent = retrieval.intent,
                            includeNews = retrieval.intent == com.turnedoff.app.ai.QueryIntent.NEWS_BRIEFING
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

    private fun scheduleListenRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartListenRunnable)
        mainHandler.postDelayed(restartListenRunnable, delayMs)
    }

    private fun startSpeechRecognitionInternal() {
        if (isDestroyed) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            JarvisStateBus.update {
                it.copy(
                    statusNote = "Speech recognition service is not installed on this device.",
                    liveSubtitle = "Speech recognition unavailable on this device."
                )
            }
            return
        }

        stopSpeechRecognitionInternal()
        try {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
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
                        JarvisStateBus.update { it.copy(liveSubtitle = "\"$text\"") }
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
                            scheduleListenRestart(350L)
                        }
                    } else if (currentMode == JarvisMode.COMMAND_LISTENING) {
                        if (best.isNotBlank()) {
                            handleUserSpokenQuestion(best)
                        } else {
                            if (isBackgroundMode) {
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
                    val backoffMs = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 400L
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        SpeechRecognizer.ERROR_CLIENT -> 1500L
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            stopServiceCleanly()
                            return
                        }
                        else -> 1200L
                    }

                    if (currentMode == JarvisMode.WAKE_LISTENING && isBackgroundMode) {
                        scheduleListenRestart(backoffMs)
                    } else if (currentMode == JarvisMode.COMMAND_LISTENING) {
                        val msg = "I didn't hear a question. Tap the robot to speak again."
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

            speechRecognizer = recognizer
            recognizer.startListening(intent)
        } catch (_: Throwable) {
            if (isBackgroundMode && currentMode == JarvisMode.WAKE_LISTENING) {
                scheduleListenRestart(1800L)
            }
        }
    }

    private fun stopSpeechRecognitionInternal() {
        mainHandler.removeCallbacks(restartListenRunnable)
        runCatching {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    private fun stopServiceCleanly() {
        isBackgroundMode = false
        currentMode = JarvisMode.IDLE
        mainHandler.removeCallbacksAndMessages(null)
        stopSpeechRecognitionInternal()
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
        stopSpeechRecognitionInternal()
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
            "JARVIS Background Voice",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps JARVIS listening in the background for \"Jarvis Assemble\"."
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("JARVIS Active")
            .setContentText("Say \"Jarvis Assemble\" anywhere to summon JARVIS.")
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
    }
}
