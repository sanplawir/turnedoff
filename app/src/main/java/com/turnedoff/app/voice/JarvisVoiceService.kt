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
import com.turnedoff.app.ai.LocalDeterministicSolver
import com.turnedoff.app.ai.QueryIntent
import com.turnedoff.app.data.ChatMessage
import com.turnedoff.app.data.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Foreground microphone service for JARVIS ("Jarvis Assemble") + Floating Robot Orb.
 *
 * v1.3.0 reliability fixes:
 * - Vosk Grammar Mode during WAKE_PHRASE standby for reliable offline "Jarvis Assemble" triggers.
 * - Background-thread Vosk model loading (never blocks Main Thread).
 * - TTS watchdog & stale-callback guard so greeting ALWAYS transitions cleanly to listening.
 * - Floating popup stays visible for 15s after answering (or until user taps ✕) and shows
 *   live mic levels, live partial dictation, a 1-tap "Send" button, and the full answer!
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
    private var usingNeural = false
    private var usingVosk = false
    private var isPopupSummoned = false
    private var latestPartialText = ""
    private var activeQuestionJob: Job? = null

    private val hideOverlayRunnable = Runnable {
        if (currentMode == JarvisMode.WAKE_LISTENING || currentMode == JarvisMode.IDLE) {
            isPopupSummoned = false
            overlayManager?.hide()
            if (!isBackgroundMode) {
                stopServiceCleanly()
            }
        }
    }

    private val restartSystemListenRunnable = Runnable {
        if (!isDestroyed && !usingNeural && !usingVosk && !inAppMicOwnsEngine.get() &&
            (currentMode == JarvisMode.WAKE_LISTENING || currentMode == JarvisMode.COMMAND_LISTENING)
        ) {
            startSystemSpeechRecognitionInternal()
        }
    }

    private val offlineAsrListener = object : VoskOfflineVoiceEngine.Listener {
        override fun onEngineReady(mode: VoskOfflineVoiceEngine.ListenMode) {
            mainHandler.post {
                if (isDestroyed || inAppMicOwnsEngine.get()) return@post
                val prefix = if (usingNeural) "Neural Zipformer2" else "Vosk Offline"
                val label = if (mode == VoskOfflineVoiceEngine.ListenMode.WAKE_PHRASE) {
                    "$prefix Wake Active · Say \"Jarvis Assemble\""
                } else {
                    "$prefix Listening · Speak now..."
                }
                JarvisStateBus.update { it.copy(engineStatus = label) }
                if (mode == VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION && latestPartialText.isBlank()) {
                    val prompt = "Listening... speak now!"
                    JarvisStateBus.update { it.copy(liveSubtitle = prompt) }
                    overlayManager?.update(JarvisMode.COMMAND_LISTENING, prompt)
                }
            }
        }

        override fun onMicLevel(level: Float) {
            JarvisStateBus.update { it.copy(micLevel = level) }
            overlayManager?.updateMicLevel(level)
        }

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
                    latestPartialText = partialText
                    val caption = "\"$partialText\""
                    JarvisStateBus.update { it.copy(liveSubtitle = caption, lastTranscript = partialText) }
                    overlayManager?.update(JarvisMode.COMMAND_LISTENING, caption)
                }
            }
        }

        override fun onDictationFinal(finalText: String) {
            mainHandler.post {
                if (isDestroyed) return@post
                val resolved = finalText.trim().ifBlank { latestPartialText.trim() }
                latestPartialText = ""
                if (resolved.isNotBlank()) {
                    handleUserSpokenQuestion(resolved)
                } else {
                    val msg = "Didn't catch that. Tap Ask or the robot to speak again."
                    currentMode = if (isBackgroundMode) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE
                    JarvisStateBus.update { it.copy(mode = currentMode, liveSubtitle = msg) }
                    overlayManager?.show(currentMode, msg)
                    if (isBackgroundMode) {
                        transitionToWakeStandby(keepOverlayVisible = true)
                    }
                    mainHandler.removeCallbacks(hideOverlayRunnable)
                    mainHandler.postDelayed(hideOverlayRunnable, 9000L)
                }
            }
        }

        override fun onEngineError(message: String) {
            mainHandler.post {
                if (isDestroyed) return@post
                JarvisStateBus.update {
                    it.copy(
                        statusNote = message,
                        liveSubtitle = message,
                        engineStatus = message
                    )
                }
                overlayManager?.show(JarvisMode.IDLE, message)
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
                activeQuestionJob?.cancel()
                speaker?.stop()
                isPopupSummoned = true
                beginCommandListening()
            },
            onDoneTap = {
                val app = application as? TurnedOffApp
                when {
                    usingNeural -> app?.neuralVoiceEngine?.forceFinishDictation()
                    usingVosk -> app?.voskEngine?.forceFinishDictation()
                    else -> {
                        val text = latestPartialText.trim()
                        stopSystemSpeechRecognitionInternal()
                        if (text.isNotBlank()) {
                            handleUserSpokenQuestion(text)
                        }
                    }
                }
            },
            onDismissTap = {
                mainHandler.removeCallbacks(hideOverlayRunnable)
                activeQuestionJob?.cancel()
                speaker?.stop()
                isPopupSummoned = false
                overlayManager?.hide()
                if (isBackgroundMode) {
                    transitionToWakeStandby(keepOverlayVisible = false)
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
            // Stop ONLY system SpeechRecognizer; do NOT kill shared Neural/Vosk engines if In-App owns them!
            stopSystemSpeechRecognitionInternal()
            if (!inAppMicOwnsEngine.get()) {
                val app = application as? TurnedOffApp
                app?.neuralVoiceEngine?.stop()
                app?.voskEngine?.stop()
            }
            return START_NOT_STICKY
        }

        if (action == ACTION_RESUME_AFTER_INAPP) {
            inAppMicOwnsEngine.set(false)
            if (isBackgroundMode && currentMode != JarvisMode.SPEAKING && currentMode != JarvisMode.THINKING) {
                transitionToWakeStandby(keepOverlayVisible = false)
            }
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

        val app = application as? TurnedOffApp
        usingNeural = app?.offlineVoiceModelManager?.isNeuralModelInstalled() == true
        usingVosk = !usingNeural && app?.offlineVoiceModelManager?.isVoskModelInstalled() == true

        when (action) {
            ACTION_SUMMON_NOW, ACTION_TEST_SPEAK_OVERLAY -> {
                isBackgroundMode = app?.preferences?.settings?.value?.jarvisBackgroundEnabled == true
                JarvisStateBus.update { it.copy(isBackgroundRunning = isBackgroundMode) }
                summonJarvisOverlay(trailingCommand = "")
            }

            else -> {
                isBackgroundMode = true
                app?.preferences?.setJarvisBackgroundEnabled(true)
                val readyMsg = when {
                    usingNeural -> "Loading Neural Zipformer2 Wake Engine..."
                    usingVosk -> "Loading 100% Offline Vosk Wake Engine..."
                    else -> "Standing by for \"Jarvis Assemble\" (install Neural Voice Pack for best offline accuracy)..."
                }
                JarvisStateBus.update {
                    it.copy(
                        isBackgroundRunning = true,
                        mode = JarvisMode.WAKE_LISTENING,
                        liveSubtitle = readyMsg,
                        engineStatus = readyMsg,
                        statusNote = null
                    )
                }
                transitionToWakeStandby(keepOverlayVisible = false)
            }
        }

        // Always START_NOT_STICKY on Android 14+ so OS never illegally cold-restarts a microphone FGS in background!
        return START_NOT_STICKY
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

    private fun transitionToWakeStandby(keepOverlayVisible: Boolean) {
        if (inAppMicOwnsEngine.get()) return
        currentMode = JarvisMode.WAKE_LISTENING
        val app = application as? TurnedOffApp
        val neuralPaths = app?.offlineVoiceModelManager?.getNeuralModelPaths()
        val voskPath = app?.offlineVoiceModelManager?.getVoiceModelPath()

        usingNeural = neuralPaths != null
        usingVosk = neuralPaths == null && voskPath != null

        val standbyLabel = when {
            usingNeural -> "Neural Offline Standby · Say \"Jarvis Assemble\""
            usingVosk -> "Offline Standby · Say \"Jarvis Assemble\""
            else -> "Standing by for \"Jarvis Assemble\"..."
        }
        JarvisStateBus.update {
            it.copy(
                isBackgroundRunning = isBackgroundMode,
                mode = JarvisMode.WAKE_LISTENING,
                liveSubtitle = if (keepOverlayVisible) it.liveSubtitle else standbyLabel
            )
        }

        if (neuralPaths != null && app != null) {
            stopSystemSpeechRecognitionInternal()
            app.voskEngine.stop()
            val started = app.neuralVoiceEngine.start(
                paths = neuralPaths,
                mode = VoskOfflineVoiceEngine.ListenMode.WAKE_PHRASE,
                listener = offlineAsrListener
            )
            if (started) return
            usingNeural = false
        }

        if (voskPath != null && app != null) {
            stopSystemSpeechRecognitionInternal()
            app.neuralVoiceEngine.stop()
            usingVosk = true
            val started = app.voskEngine.start(voskPath, VoskOfflineVoiceEngine.ListenMode.WAKE_PHRASE, offlineAsrListener)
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
        activeQuestionJob?.cancel()
        pauseAllRecognition()
        latestPartialText = ""
        isPopupSummoned = true

        if (trailingCommand.isNotBlank()) {
            overlayManager?.show(JarvisMode.THINKING, "Heard: \"$trailingCommand\"")
            handleUserSpokenQuestion(trailingCommand)
            return
        }

        val greeting = "JARVIS online. Listening."
        currentMode = JarvisMode.SPEAKING
        JarvisStateBus.update { it.copy(mode = JarvisMode.SPEAKING, liveSubtitle = greeting) }
        overlayManager?.show(JarvisMode.SPEAKING, greeting)
        speaker?.speak(greeting) {
            if (!isDestroyed) {
                beginCommandListening()
            }
        }
    }

    private fun beginCommandListening() {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        latestPartialText = ""
        currentMode = JarvisMode.COMMAND_LISTENING
        val app = application as? TurnedOffApp
        val neuralPaths = app?.offlineVoiceModelManager?.getNeuralModelPaths()
        val modelPath = app?.offlineVoiceModelManager?.getVoiceModelPath()
        val preferNeuralGoogle = app?.preferences?.settings?.value?.jarvisPreferNeuralVoice == true
        val isOnline = app?.connectivityObserver?.status?.value?.isOnline == true

        // Optional override only if user explicitly enabled Google SpeechRecognizer
        if (preferNeuralGoogle && canUseNeuralSystemRecognizer(isOnline)) {
            usingNeural = false
            usingVosk = false
            app?.neuralVoiceEngine?.stop()
            app?.voskEngine?.stop()
            val label = if (isOnline) "Google Speech · Listening..." else "On-Device Speech · Listening..."
            JarvisStateBus.update {
                it.copy(
                    mode = JarvisMode.COMMAND_LISTENING,
                    liveSubtitle = "Listening... speak now.",
                    engineStatus = label
                )
            }
            overlayManager?.show(JarvisMode.COMMAND_LISTENING, "Listening... speak now.")
            startSystemSpeechRecognitionInternal(allowVoskFallback = (neuralPaths != null || modelPath != null))
            return
        }

        // Priority 1: Modern Neural Streaming Zipformer2 (Sherpa-ONNX, high accuracy, 0ms handover!)
        if (neuralPaths != null && app != null) {
            stopSystemSpeechRecognitionInternal()
            app.voskEngine.stop()
            usingNeural = true
            usingVosk = false
            val promptMsg = "Listening (Neural)... speak now."
            JarvisStateBus.update {
                it.copy(
                    mode = JarvisMode.COMMAND_LISTENING,
                    liveSubtitle = promptMsg,
                    engineStatus = "Neural Zipformer2 Ready · Speak now..."
                )
            }
            overlayManager?.show(JarvisMode.COMMAND_LISTENING, promptMsg)
            val started = app.neuralVoiceEngine.start(
                paths = neuralPaths,
                mode = VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION,
                listener = offlineAsrListener
            )
            if (started) return
            usingNeural = false
        }

        // Priority 2: Compact Vosk Dictation
        startVoskDictationFallback(modelPath)
    }

    private fun startVoskDictationFallback(modelPath: String?) {
        val app = application as? TurnedOffApp
        usingNeural = false
        usingVosk = modelPath != null
        val promptMsg = if (usingVosk) "Listening offline... speak now." else "Listening... ask JARVIS anything."
        JarvisStateBus.update {
            it.copy(
                mode = JarvisMode.COMMAND_LISTENING,
                liveSubtitle = promptMsg,
                engineStatus = if (usingVosk) "Vosk Offline Dictation Ready · Speak now..." else "Device Speech Listening..."
            )
        }
        overlayManager?.show(JarvisMode.COMMAND_LISTENING, promptMsg)

        if (modelPath != null && app != null) {
            stopSystemSpeechRecognitionInternal()
            app.neuralVoiceEngine.stop()
            val started = app.voskEngine.start(modelPath, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, offlineAsrListener)
            if (!started) {
                usingVosk = false
                scheduleSystemListenRestart(150L)
            }
        } else {
            scheduleSystemListenRestart(150L)
        }
    }

    private fun canUseNeuralSystemRecognizer(isOnline: Boolean): Boolean {
        if (isOnline) {
            return runCatching { SpeechRecognizer.isRecognitionAvailable(this) }.getOrDefault(false)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(this) }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    private fun handleUserSpokenQuestion(rawQuestion: String) {
        val question = SpokenTextNormalizer.normalize(rawQuestion).ifBlank { rawQuestion.trim() }
        mainHandler.removeCallbacks(hideOverlayRunnable)
        activeQuestionJob?.cancel()
        pauseAllRecognition()
        currentMode = JarvisMode.THINKING
        val summonedActive = isPopupSummoned
        JarvisStateBus.update {
            it.copy(
                mode = JarvisMode.THINKING,
                lastTranscript = question,
                liveSubtitle = "Thinking: \"$question\""
            )
        }
        overlayManager?.show(JarvisMode.THINKING, "Thinking: \"$question\"")

        activeQuestionJob = serviceScope.launch {
            try {
                val app = application as? TurnedOffApp
                if (app == null) {
                    speakAnswerAndFinish("I could not access local storage right now.", "I could not access local storage right now.")
                    return@launch
                }

                // Layer 1 Wake-Gated Device Control: ONLY allowed when the JARVIS popup was summoned first ("Jarvis Assemble")
                val parsedDeviceCommand = if (summonedActive) {
                    JarvisDeviceCommandExecutor.parseCommand(question)
                } else null

                if (parsedDeviceCommand != null) {
                    val allowed = app.preferences.settings.value.jarvisDeviceControlEnabled
                    val cmdResult = app.deviceCommandExecutor.execute(parsedDeviceCommand, allowed)
                    withContext(Dispatchers.IO) {
                        runCatching {
                            app.database.insertChatMessage(
                                ChatMessage(
                                    role = MessageRole.USER,
                                    content = question,
                                    timestamp = System.currentTimeMillis()
                                )
                            )
                            app.database.insertChatMessage(
                                ChatMessage(
                                    role = MessageRole.ASSISTANT,
                                    content = cmdResult.displayMessage,
                                    engineUsed = if (cmdResult.executed) "JARVIS · Device Control" else "JARVIS · Permission Required",
                                    timestamp = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                    speakAnswerAndFinish(
                        displayAnswer = cmdResult.displayMessage,
                        spokenText = cmdResult.spokenMessage,
                        keepVisibleMs = if (cmdResult.executed) 6500L else 12000L
                    )
                    return@launch
                }

                val allowSemanticActions = summonedActive && app.preferences.settings.value.jarvisDeviceControlEnabled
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
                        val deterministic = LocalDeterministicSolver.trySolve(question)
                        var retrieval = app.ragEngine.retrieve(question, limit = 5)
                        val isOnline = app.connectivityObserver.status.value.isOnline
                        var learnedOnline = false

                        // Hard 4s timeout on online lookup so Wi-Fi ON NEVER stalls or drops voice answers!
                        if (deterministic == null && isOnline &&
                            (!retrieval.hasStrongMatch || retrieval.intent == QueryIntent.NEWS_BRIEFING)
                        ) {
                            val fetched = withTimeoutOrNull(4000L) {
                                app.broadKnowledgeFetcher.fetchBroadKnowledge(
                                    query = question,
                                    intent = retrieval.intent,
                                    includeNews = retrieval.intent == QueryIntent.NEWS_BRIEFING
                                )
                            }.orEmpty()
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
                            recentHistory = priorHistory,
                            allowDeviceActionTags = allowSemanticActions
                        )
                        res
                    }.getOrNull()
                }

                // Layer 2 Semantic Action Execution: if the local LLM recognized an indirect human device command!
                val llmActionCmd = if (allowSemanticActions && response != null) {
                    JarvisDeviceCommandExecutor.parseLlmActionTag(response.answer)
                } else null

                if (llmActionCmd != null) {
                    val cmdResult = app.deviceCommandExecutor.execute(llmActionCmd, deviceControlPermitted = true)
                    withContext(Dispatchers.IO) {
                        runCatching {
                            app.database.insertChatMessage(
                                ChatMessage(
                                    role = MessageRole.ASSISTANT,
                                    content = cmdResult.displayMessage,
                                    engineUsed = "JARVIS · Smart Device Control",
                                    timestamp = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                    speakAnswerAndFinish(
                        displayAnswer = cmdResult.displayMessage,
                        spokenText = cmdResult.spokenMessage,
                        keepVisibleMs = 6500L
                    )
                    return@launch
                }

                val cleanAnswer = response?.answer?.let { JarvisDeviceCommandExecutor.stripActionTags(it) }
                if (response != null && !cleanAnswer.isNullOrBlank()) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            app.database.insertChatMessage(
                                ChatMessage(
                                    role = MessageRole.ASSISTANT,
                                    content = cleanAnswer,
                                    citations = response.citations,
                                    engineUsed = response.engineUsed,
                                    timestamp = System.currentTimeMillis(),
                                    canQueue = response.canQueue,
                                    queuedQuery = if (response.canQueue) question else null
                                )
                            )
                        }
                    }
                }

                val fullDisplay = cleanAnswer?.ifBlank { "I answered your question." }
                    ?: "Sorry, I ran into an issue answering that. Tap Ask to try again."
                val spoken = response?.spokenSummary
                    ?.let { JarvisDeviceCommandExecutor.stripActionTags(it) }
                    ?.ifBlank { fullDisplay }
                    ?: fullDisplay
                speakAnswerAndFinish(fullDisplay, spoken)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                speakAnswerAndFinish(
                    "Sorry, I hit a temporary hiccup. Tap Ask to try again.",
                    "Sorry, I hit a temporary hiccup. Tap Ask to try again."
                )
            }
        }
    }

    private fun speakAnswerAndFinish(
        displayAnswer: String,
        spokenText: String,
        keepVisibleMs: Long = 15000L
    ) {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        currentMode = JarvisMode.SPEAKING
        pauseAllRecognition()
        val initialCaption = displayAnswer.replace("\n", " ").take(240)
        JarvisStateBus.update { it.copy(mode = JarvisMode.SPEAKING, liveSubtitle = initialCaption) }
        overlayManager?.show(JarvisMode.SPEAKING, initialCaption)

        speaker?.speak(spokenText) {
            if (isDestroyed) return@speak
            val postAnswerDisplay = displayAnswer.replace("\n", " ").take(260)
            if (isBackgroundMode) {
                transitionToWakeStandby(keepOverlayVisible = true)
                overlayManager?.show(JarvisMode.WAKE_LISTENING, postAnswerDisplay)
                mainHandler.removeCallbacks(hideOverlayRunnable)
                mainHandler.postDelayed(hideOverlayRunnable, keepVisibleMs)
            } else {
                currentMode = JarvisMode.IDLE
                JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = postAnswerDisplay) }
                overlayManager?.show(JarvisMode.IDLE, postAnswerDisplay)
                mainHandler.removeCallbacks(hideOverlayRunnable)
                mainHandler.postDelayed(hideOverlayRunnable, keepVisibleMs.coerceAtLeast(12000L))
            }
        }
    }

    private fun pauseAllRecognition() {
        val app = application as? TurnedOffApp
        if (!inAppMicOwnsEngine.get()) {
            app?.neuralVoiceEngine?.setPaused(true)
            app?.voskEngine?.setPaused(true)
        }
        stopSystemSpeechRecognitionInternal()
    }

    private fun scheduleSystemListenRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartSystemListenRunnable)
        mainHandler.postDelayed(restartSystemListenRunnable, delayMs)
    }

    private fun createBestSystemRecognizer(isOnline: Boolean): SpeechRecognizer? {
        // When ONLINE: use Google's full high-accuracy Neural SpeechRecognizer first!
        if (isOnline) {
            val standardOk = runCatching { SpeechRecognizer.isRecognitionAvailable(this) }.getOrDefault(false)
            if (standardOk) {
                val created = runCatching { SpeechRecognizer.createSpeechRecognizer(this) }.getOrNull()
                if (created != null) return created
            }
        }
        // When OFFLINE (or fallback): use Android 12+ On-Device Neural SpeechRecognizer first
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

    private fun startSystemSpeechRecognitionInternal(allowVoskFallback: Boolean = false) {
        if (isDestroyed || usingNeural || usingVosk || inAppMicOwnsEngine.get()) return
        stopSystemSpeechRecognitionInternal()

        val app = application as? TurnedOffApp
        val isOnline = app?.connectivityObserver?.status?.value?.isOnline == true
        val neuralPaths = app?.offlineVoiceModelManager?.getNeuralModelPaths()
        val voskModelPath = app?.offlineVoiceModelManager?.getVoiceModelPath()

        val recognizer = createBestSystemRecognizer(isOnline)
        if (recognizer == null) {
            if (allowVoskFallback && currentMode == JarvisMode.COMMAND_LISTENING) {
                if (neuralPaths != null && app != null) {
                    usingNeural = true
                    app.neuralVoiceEngine.start(neuralPaths, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, offlineAsrListener)
                    return
                }
                if (voskModelPath != null) {
                    startVoskDictationFallback(voskModelPath)
                    return
                }
            }
            val msg = "Install the Neural Offline Voice Pack in the JARVIS tab for 100% offline voice!"
            JarvisStateBus.update { it.copy(statusNote = msg, liveSubtitle = msg) }
            overlayManager?.show(JarvisMode.IDLE, msg)
            return
        }

        try {
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (currentMode == JarvisMode.COMMAND_LISTENING && latestPartialText.isBlank()) {
                        val readyTxt = if (isOnline) "Google Neural Ready · Speak naturally..." else "On-Device Neural Ready · Speak naturally..."
                        JarvisStateBus.update { it.copy(engineStatus = readyTxt) }
                    }
                }
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) {
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    JarvisStateBus.update { it.copy(micLevel = norm) }
                    overlayManager?.updateMicLevel(norm)
                }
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
                        latestPartialText = text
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
                        val resolved = best.ifBlank { latestPartialText.trim() }
                        latestPartialText = ""
                        if (resolved.isNotBlank()) {
                            handleUserSpokenQuestion(resolved)
                        } else {
                            overlayManager?.show(JarvisMode.IDLE, "Didn't catch that. Tap Ask to try again.")
                            if (isBackgroundMode) transitionToWakeStandby(keepOverlayVisible = true)
                            mainHandler.postDelayed(hideOverlayRunnable, 8000L)
                        }
                    }
                }

                override fun onError(error: Int) {
                    if (isDestroyed) return
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        stopServiceCleanly()
                        return
                    }

                    if (currentMode == JarvisMode.COMMAND_LISTENING && latestPartialText.isNotBlank()) {
                        val fallback = latestPartialText.trim()
                        latestPartialText = ""
                        handleUserSpokenQuestion(fallback)
                        return
                    }

                    // Seamless instant fallback to Neural / Vosk whenever Google/System SpeechRecognizer fails!
                    val shouldFallbackToOffline = allowVoskFallback &&
                        (neuralPaths != null || voskModelPath != null) &&
                        currentMode == JarvisMode.COMMAND_LISTENING &&
                        error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT &&
                        error != SpeechRecognizer.ERROR_NO_MATCH

                    if (shouldFallbackToOffline) {
                        stopSystemSpeechRecognitionInternal()
                        if (neuralPaths != null && app != null) {
                            usingNeural = true
                            app.neuralVoiceEngine.start(neuralPaths, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, offlineAsrListener)
                        } else if (voskModelPath != null) {
                            startVoskDictationFallback(voskModelPath)
                        }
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
                            "Install the 41 MB Offline Voice Pack in the JARVIS tab for 100% offline popup voice!"
                        } else {
                            "Didn't hear a question. Tap Ask to speak again."
                        }
                        JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = msg) }
                        overlayManager?.show(JarvisMode.IDLE, msg)
                        if (isBackgroundMode) {
                            transitionToWakeStandby(keepOverlayVisible = true)
                        }
                        mainHandler.postDelayed(hideOverlayRunnable, 9000L)
                    }
                }
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                // Only force offline extra when actually offline; online uses Google's full Neural Speech model!
                if (!isOnline) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }

            systemRecognizer = recognizer
            recognizer.startListening(intent)
        } catch (_: Throwable) {
            if (allowVoskFallback && voskModelPath != null && currentMode == JarvisMode.COMMAND_LISTENING) {
                startVoskDictationFallback(voskModelPath)
            } else if (isBackgroundMode && currentMode == JarvisMode.WAKE_LISTENING) {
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
        if (!inAppMicOwnsEngine.get()) {
            val app = application as? TurnedOffApp
            app?.neuralVoiceEngine?.stop()
            app?.voskEngine?.stop()
        }
        stopSystemSpeechRecognitionInternal()
        speaker?.stop()
        overlayManager?.hide()
        JarvisStateBus.update {
            it.copy(
                isBackgroundRunning = false,
                mode = JarvisMode.IDLE,
                liveSubtitle = "",
                micLevel = 0f,
                engineStatus = "Offline Engine Idle",
                isOverlayShowing = false
            )
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        isDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        if (!inAppMicOwnsEngine.get()) {
            val app = application as? TurnedOffApp
            app?.neuralVoiceEngine?.stop()
            app?.voskEngine?.stop()
        }
        stopSystemSpeechRecognitionInternal()
        speaker?.shutdown()
        overlayManager?.hide()
        serviceScope.cancel()
        JarvisStateBus.update {
            it.copy(
                isBackgroundRunning = false,
                mode = JarvisMode.IDLE,
                micLevel = 0f,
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
            "100% Offline Vosk Ready · Say \"Jarvis Assemble\" anywhere."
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

        // Synchronous handoff flag preventing async pause intent from killing in-app recording
        val inAppMicOwnsEngine = java.util.concurrent.atomic.AtomicBoolean(false)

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
