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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
    private var hasDisplayedFinalOutcome = false
    private var pendingDismissReason = "POST_ANSWER_TIMEOUT"
    private var latestPartialText = ""
    private var activeQuestionJob: Job? = null

    private val hideOverlayRunnable = Runnable {
        if ((currentMode == JarvisMode.WAKE_LISTENING || currentMode == JarvisMode.IDLE) && hasDisplayedFinalOutcome) {
            JarvisLog.d("UI_DISMISS", "Auto-dismissing popup reason=$pendingDismissReason mode=$currentMode isBackground=$isBackgroundMode")
            isPopupSummoned = false
            val hidden = overlayManager?.hide(reason = pendingDismissReason, force = false) ?: true
            if (hidden && !isBackgroundMode) {
                stopServiceCleanly(reason = pendingDismissReason)
            }
        } else {
            JarvisLog.w(
                "UI_DISMISS",
                "Skipped hideOverlayRunnable (mode=$currentMode, hasDisplayedFinalOutcome=$hasDisplayedFinalOutcome)"
            )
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
                JarvisLog.d("TRANSCRIPT", "Offline ASR final transcript=\"$resolved\"")
                if (resolved.isNotBlank()) {
                    handleUserSpokenQuestion(resolved)
                } else {
                    val msg = "I didn't hear a clear transcript. Tap Ask or the robot to speak again."
                    JarvisLog.w("TRANSCRIPT", "Empty final transcript from offline ASR; showing visible error instead of closing")
                    currentMode = if (isBackgroundMode) JarvisMode.WAKE_LISTENING else JarvisMode.IDLE
                    hasDisplayedFinalOutcome = true
                    pendingDismissReason = "POST_ERROR_TIMEOUT"
                    JarvisStateBus.update { it.copy(mode = currentMode, liveSubtitle = msg) }
                    overlayManager?.show(currentMode, msg, isFinalOutcome = true)
                    if (isBackgroundMode) {
                        transitionToWakeStandby(keepOverlayVisible = true)
                    }
                    mainHandler.removeCallbacks(hideOverlayRunnable)
                    mainHandler.postDelayed(hideOverlayRunnable, 10_000L)
                }
            }
        }

        override fun onEngineError(message: String) {
            mainHandler.post {
                if (isDestroyed) return@post
                JarvisLog.e("MIC_START", "Offline ASR engine error: $message")
                currentMode = JarvisMode.IDLE
                hasDisplayedFinalOutcome = true
                pendingDismissReason = "POST_ERROR_TIMEOUT"
                JarvisStateBus.update {
                    it.copy(
                        mode = JarvisMode.IDLE,
                        statusNote = message,
                        liveSubtitle = message,
                        engineStatus = message
                    )
                }
                overlayManager?.show(JarvisMode.IDLE, message, isFinalOutcome = true)
                mainHandler.removeCallbacks(hideOverlayRunnable)
                mainHandler.postDelayed(hideOverlayRunnable, 12_000L)
            }
        }
    }

        override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val app = application as? TurnedOffApp
        app?.neuralVoiceEngine?.setSpeakerVerificationGate(
            gate = { samples16k, stage ->
                val s = app.preferences.settings.value
                if (!s.voiceprintEnabled || !app.speakerVerificationEngine.isOwnerEnrolled()) {
                    true
                } else {
                    val sens = VoiceprintSensitivity.fromName(s.voiceprintSensitivity)
                    app.speakerVerificationEngine.verifyUtterance(samples16k, sens, stage = stage).accepted
                }
            },
            onUnverifiedDropped = {
                mainHandler.post {
                    if (!isDestroyed) {
                        JarvisLog.d("SPEAKER_VERIFY", "Silently dismissing/resetting popup for unverified speaker")
                        isPopupSummoned = false
                        hasDisplayedFinalOutcome = false
                        overlayManager?.hide(reason = "UNVERIFIED_SPEAKER_SILENT_DROP", force = true)
                        if (isBackgroundMode) {
                            transitionToWakeStandby(keepOverlayVisible = false)
                        } else {
                            stopServiceCleanly(reason = "UNVERIFIED_SPEAKER_SILENT_DROP")
                        }
                    }
                }
            }
        )
        app?.audioInputManager?.registerBackgroundResumeHandler {
            mainHandler.post {
                if (!isDestroyed && isBackgroundMode &&
                    currentMode != JarvisMode.SPEAKING &&
                    currentMode != JarvisMode.THINKING &&
                    currentMode != JarvisMode.COMMAND_LISTENING
                ) {
                    transitionToWakeStandby(keepOverlayVisible = false)
                }
            }
        }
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
                JarvisLog.d("UI_DISMISS", "User tapped close button (✕) on popup")
                mainHandler.removeCallbacks(hideOverlayRunnable)
                activeQuestionJob?.cancel()
                speaker?.stop()
                isPopupSummoned = false
                hasDisplayedFinalOutcome = false
                overlayManager?.hide(reason = "USER_CLOSE", force = true)
                if (isBackgroundMode) {
                    transitionToWakeStandby(keepOverlayVisible = false)
                } else {
                    stopServiceCleanly(reason = "USER_CLOSE")
                }
            },
            onOpenAppTap = {
                val openIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                try {
                    startActivity(openIntent)
                } catch (t: Throwable) {
                    JarvisLog.e("UI_OVERLAY", "Failed to open MainActivity from overlay", t)
                }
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
        JarvisLog.d("SERVICE", "onStartCommand action=$action currentMode=$currentMode isPopupSummoned=$isPopupSummoned isBg=$isBackgroundMode")

        if (action == ACTION_STOP_BACKGROUND) {
            (application as? TurnedOffApp)?.preferences?.setJarvisBackgroundEnabled(false)
            stopServiceCleanly(reason = "USER_STOP_BACKGROUND")
            return START_NOT_STICKY
        }

        if (action == ACTION_PAUSE_FOR_INAPP) {
            JarvisLog.d("MIC_START", "Pausing background voice service for in-app Conversation mic")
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
            if (isBackgroundMode && currentMode != JarvisMode.SPEAKING && currentMode != JarvisMode.THINKING && currentMode != JarvisMode.COMMAND_LISTENING) {
                JarvisLog.d("MIC_START", "Resuming background wake standby after in-app mic finished")
                transitionToWakeStandby(keepOverlayVisible = false)
            }
            return START_NOT_STICKY
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMic) {
            JarvisLog.e("MIC_START", "RECORD_AUDIO permission missing; stopping JarvisVoiceService")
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
            JarvisLog.e("SERVICE", "startForegroundSafe() failed; cannot run microphone foreground service")
            JarvisStateBus.update {
                it.copy(
                    isBackgroundRunning = false,
                    mode = JarvisMode.IDLE,
                    statusNote = "Unable to start background microphone service on this device. Disable battery optimization for turnedoff and retry."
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
                // Do NOT clobber an active summoned popup / thinking / speaking session!
                if (isPopupSummoned && (currentMode == JarvisMode.COMMAND_LISTENING || currentMode == JarvisMode.THINKING || currentMode == JarvisMode.SPEAKING)) {
                    JarvisLog.d("SERVICE", "Ignoring redundant ACTION_START_BACKGROUND while popup is active in mode=$currentMode")
                    JarvisStateBus.update { it.copy(isBackgroundRunning = true) }
                    return START_NOT_STICKY
                }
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
        } catch (t: Throwable) {
            JarvisLog.e("SERVICE", "startForeground(MICROPHONE) threw exception", t)
            false
        }
    }

    private fun stopRecordersSynchronouslyForPreempt() {
        val app = application as? TurnedOffApp
        app?.neuralVoiceEngine?.stop()
        app?.voskEngine?.stop()
        mainHandler.post { stopSystemSpeechRecognitionInternal() }
    }

    private fun transitionToWakeStandby(keepOverlayVisible: Boolean) {
        if (inAppMicOwnsEngine.get()) return
        currentMode = JarvisMode.WAKE_LISTENING
        val app = application as? TurnedOffApp
        val acquired = app?.audioInputManager?.acquire(
            owner = AudioInputOwner.BACKGROUND_WAKE,
            engineName = "Wake Standby",
            onPreempted = { stopRecordersSynchronouslyForPreempt() }
        )
        if (acquired != null && acquired.isFailure) {
            JarvisLog.e("MIC_START", "Cannot start background wake standby: ${acquired.exceptionOrNull()?.message}")
            return
        }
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
        JarvisLog.d("MIC_START", "Summoning JARVIS popup (trailingCommand=\"$trailingCommand\")")
        mainHandler.removeCallbacks(hideOverlayRunnable)
        activeQuestionJob?.cancel()
        pauseAllRecognition()
        latestPartialText = ""
        isPopupSummoned = true
        hasDisplayedFinalOutcome = false
        overlayManager?.markPendingSession()

        if (trailingCommand.isNotBlank()) {
            overlayManager?.show(JarvisMode.THINKING, "Heard: \"$trailingCommand\"", isFinalOutcome = false)
            handleUserSpokenQuestion(trailingCommand)
            return
        }

        val greeting = "JARVIS online. Listening."
        currentMode = JarvisMode.SPEAKING
        JarvisStateBus.update { it.copy(mode = JarvisMode.SPEAKING, liveSubtitle = greeting) }
        overlayManager?.show(JarvisMode.SPEAKING, greeting, isFinalOutcome = false)
        speaker?.speak(greeting) {
            if (!isDestroyed) {
                beginCommandListening()
            }
        }
    }

    private fun beginCommandListening() {
        JarvisLog.d("MIC_START", "Starting popup command listening (preferGoogle=${(application as? TurnedOffApp)?.preferences?.settings?.value?.jarvisPreferNeuralVoice == true})")
        mainHandler.removeCallbacks(hideOverlayRunnable)
        latestPartialText = ""
        hasDisplayedFinalOutcome = false
        overlayManager?.markPendingSession()
        currentMode = JarvisMode.COMMAND_LISTENING
        val app = application as? TurnedOffApp
        val acquired = app?.audioInputManager?.acquire(
            owner = AudioInputOwner.POPUP_COMMAND,
            engineName = "Popup Dictation",
            onPreempted = { stopRecordersSynchronouslyForPreempt() }
        )
        if (acquired != null && acquired.isFailure) {
            val err = acquired.exceptionOrNull()?.message ?: "Microphone permission required."
            currentMode = JarvisMode.IDLE
            hasDisplayedFinalOutcome = true
            pendingDismissReason = "POST_ERROR_TIMEOUT"
            overlayManager?.show(JarvisMode.IDLE, err, isFinalOutcome = true)
            mainHandler.postDelayed(hideOverlayRunnable, 10_000L)
            return
        }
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
        JarvisLog.d("TRANSCRIPT", "Popup handling spoken input raw=\"$rawQuestion\" normalized=\"$question\" summoned=$isPopupSummoned")
        mainHandler.removeCallbacks(hideOverlayRunnable)
        activeQuestionJob?.cancel()
        pauseAllRecognition()
        currentMode = JarvisMode.THINKING
        hasDisplayedFinalOutcome = false
        overlayManager?.markPendingSession()
        val summonedActive = isPopupSummoned
        JarvisStateBus.update {
            it.copy(
                mode = JarvisMode.THINKING,
                lastTranscript = question,
                liveSubtitle = "Thinking: \"$question\""
            )
        }
        overlayManager?.show(JarvisMode.THINKING, "Thinking: \"$question\"", isFinalOutcome = false)

        activeQuestionJob = serviceScope.launch {
            try {
                val app = application as? TurnedOffApp
                if (app == null) {
                    val err = "I heard \"$question\" but couldn't access app storage right now."
                    JarvisLog.e("ACTION_RESULT", err)
                    speakAnswerAndFinish(err, err, keepVisibleMs = 12_000L, dismissReason = "POST_ERROR_TIMEOUT")
                    return@launch
                }

                val outcome = withTimeoutOrNull(POPUP_DISPATCH_TIMEOUT_MS) {
                    app.intentDispatcher.dispatch(
                        rawInput = question,
                        allowDeviceControlRouting = summonedActive
                    )
                }

                if (outcome == null) {
                    val timeoutMsg = "I couldn't generate an answer for \"$question\" (timed out after ${POPUP_DISPATCH_TIMEOUT_MS / 1000}s)."
                    JarvisLog.e("ACTION_RESULT", timeoutMsg)
                    speakAnswerAndFinish(
                        displayAnswer = timeoutMsg,
                        spokenText = "I couldn't generate an answer because the request timed out.",
                        keepVisibleMs = 12_000L,
                        dismissReason = "POST_ERROR_TIMEOUT"
                    )
                    return@launch
                }

                val finalText = outcome.displayAnswer.trim().ifBlank {
                    "I couldn't generate an answer for \"$question\"."
                }
                val finalSpoken = outcome.spokenText.trim().ifBlank { finalText }
                JarvisLog.d(
                    "ACTION_RESULT",
                    "Popup outcome engine=${outcome.engineUsed} isCmd=${outcome.isDeviceCommand} executed=${outcome.commandExecuted} len=${finalText.length}"
                )
                val holdMs = if (outcome.isDeviceCommand) {
                    if (outcome.commandExecuted) 7500L else 12_000L
                } else {
                    15_000L
                }
                val reason = if (outcome.isDeviceCommand && !outcome.commandExecuted) "POST_ERROR_TIMEOUT" else "POST_ANSWER_TIMEOUT"
                speakAnswerAndFinish(
                    displayAnswer = finalText,
                    spokenText = finalSpoken,
                    keepVisibleMs = holdMs,
                    dismissReason = reason
                )
            } catch (ce: CancellationException) {
                JarvisLog.d("ACTION_RESULT", "Popup question job cancelled for \"$question\"")
                throw ce
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                val errMsg = "I heard \"$question\" but couldn't finish because $reason."
                JarvisLog.e("ACTION_RESULT", "Popup pipeline threw exception: $errMsg", t)
                speakAnswerAndFinish(
                    displayAnswer = errMsg,
                    spokenText = errMsg,
                    keepVisibleMs = 12_000L,
                    dismissReason = "POST_ERROR_TIMEOUT"
                )
            }
        }
    }

    private fun speakAnswerAndFinish(
        displayAnswer: String,
        spokenText: String,
        keepVisibleMs: Long = 15_000L,
        dismissReason: String = "POST_ANSWER_TIMEOUT"
    ) {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        currentMode = JarvisMode.SPEAKING
        hasDisplayedFinalOutcome = true
        pendingDismissReason = dismissReason
        pauseAllRecognition()
        val initialCaption = displayAnswer.replace("\n", " ").take(240)
        JarvisStateBus.update { it.copy(mode = JarvisMode.SPEAKING, liveSubtitle = initialCaption) }
        overlayManager?.show(JarvisMode.SPEAKING, initialCaption, isFinalOutcome = true)

        speaker?.speak(spokenText) {
            if (isDestroyed) return@speak
            val postAnswerDisplay = displayAnswer.replace("\n", " ").take(260)
            if (isBackgroundMode) {
                transitionToWakeStandby(keepOverlayVisible = true)
                overlayManager?.show(JarvisMode.WAKE_LISTENING, postAnswerDisplay, isFinalOutcome = true)
                mainHandler.removeCallbacks(hideOverlayRunnable)
                mainHandler.postDelayed(hideOverlayRunnable, keepVisibleMs)
            } else {
                currentMode = JarvisMode.IDLE
                JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = postAnswerDisplay) }
                overlayManager?.show(JarvisMode.IDLE, postAnswerDisplay, isFinalOutcome = true)
                mainHandler.removeCallbacks(hideOverlayRunnable)
                mainHandler.postDelayed(hideOverlayRunnable, keepVisibleMs.coerceAtLeast(12_000L))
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
                        JarvisLog.d("TRANSCRIPT", "System SpeechRecognizer final=\"$resolved\"")
                        if (resolved.isNotBlank()) {
                            handleUserSpokenQuestion(resolved)
                        } else {
                            val msg = "I didn't catch any speech. Tap Ask to try again."
                            hasDisplayedFinalOutcome = true
                            pendingDismissReason = "POST_ERROR_TIMEOUT"
                            currentMode = JarvisMode.IDLE
                            overlayManager?.show(JarvisMode.IDLE, msg, isFinalOutcome = true)
                            if (isBackgroundMode) transitionToWakeStandby(keepOverlayVisible = true)
                            mainHandler.postDelayed(hideOverlayRunnable, 9000L)
                        }
                    }
                }

                override fun onError(error: Int) {
                    if (isDestroyed) return
                    JarvisLog.e("MIC_START", "System SpeechRecognizer onError code=$error mode=$currentMode")
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        val permMsg = "Microphone permission was revoked. Re-grant RECORD_AUDIO in Settings."
                        hasDisplayedFinalOutcome = true
                        overlayManager?.show(JarvisMode.IDLE, permMsg, isFinalOutcome = true)
                        stopServiceCleanly(reason = "MIC_PERMISSION_REVOKED")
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
                            "Speech service is offline (error $error). Install the Neural Voice Pack in the JARVIS tab for offline voice."
                        } else {
                            "Didn't hear a question (speech error $error). Tap Ask to speak again."
                        }
                        currentMode = JarvisMode.IDLE
                        hasDisplayedFinalOutcome = true
                        pendingDismissReason = "POST_ERROR_TIMEOUT"
                        JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = msg) }
                        overlayManager?.show(JarvisMode.IDLE, msg, isFinalOutcome = true)
                        if (isBackgroundMode) {
                            transitionToWakeStandby(keepOverlayVisible = true)
                        }
                        mainHandler.postDelayed(hideOverlayRunnable, 10_000L)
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
        } catch (t: Throwable) {
            JarvisLog.e("MIC_START", "System SpeechRecognizer startListening threw exception", t)
            if (allowVoskFallback && voskModelPath != null && currentMode == JarvisMode.COMMAND_LISTENING) {
                startVoskDictationFallback(voskModelPath)
            } else if (isBackgroundMode && currentMode == JarvisMode.WAKE_LISTENING) {
                scheduleSystemListenRestart(1800L)
            } else if (currentMode == JarvisMode.COMMAND_LISTENING) {
                val err = "Couldn't start speech recognition (${t.message ?: t.javaClass.simpleName})."
                currentMode = JarvisMode.IDLE
                hasDisplayedFinalOutcome = true
                pendingDismissReason = "POST_ERROR_TIMEOUT"
                overlayManager?.show(JarvisMode.IDLE, err, isFinalOutcome = true)
                mainHandler.postDelayed(hideOverlayRunnable, 10_000L)
            }
        }
    }

    private fun stopSystemSpeechRecognitionInternal() {
        mainHandler.removeCallbacks(restartSystemListenRunnable)
        try {
            systemRecognizer?.cancel()
            systemRecognizer?.destroy()
        } catch (t: Throwable) {
            JarvisLog.e("MIC_START", "Error destroying system SpeechRecognizer", t)
        }
        systemRecognizer = null
    }

    private fun stopServiceCleanly(reason: String = "STOP_SERVICE") {
        JarvisLog.d("UI_DISMISS", "stopServiceCleanly reason=$reason")
        isBackgroundMode = false
        currentMode = JarvisMode.IDLE
        hasDisplayedFinalOutcome = false
        mainHandler.removeCallbacksAndMessages(null)
        val app = application as? TurnedOffApp
        app?.audioInputManager?.release(AudioInputOwner.BACKGROUND_WAKE, resumeBackground = false)
        app?.audioInputManager?.release(AudioInputOwner.POPUP_COMMAND, resumeBackground = false)
        app?.audioInputManager?.registerBackgroundResumeHandler(null)
        if (!inAppMicOwnsEngine.get()) {
            app?.neuralVoiceEngine?.stop()
            app?.voskEngine?.stop()
        }
        stopSystemSpeechRecognitionInternal()
        speaker?.stop()
        overlayManager?.hide(reason = reason, force = true)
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
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            JarvisLog.e("SERVICE", "stopForeground threw exception", t)
        }
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        JarvisLog.w("SERVICE", "onTaskRemoved called (isBackgroundMode=$isBackgroundMode currentMode=$currentMode)")
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        JarvisLog.w("SERVICE", "onTrimMemory level=$level currentMode=$currentMode")
        super.onTrimMemory(level)
    }

    override fun onDestroy() {
        JarvisLog.d("UI_DISMISS", "JarvisVoiceService.onDestroy called (currentMode=$currentMode)")
        isDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        val app = application as? TurnedOffApp
        app?.audioInputManager?.release(AudioInputOwner.BACKGROUND_WAKE, resumeBackground = false)
        app?.audioInputManager?.release(AudioInputOwner.POPUP_COMMAND, resumeBackground = false)
        app?.audioInputManager?.registerBackgroundResumeHandler(null)
        if (!inAppMicOwnsEngine.get()) {
            app?.neuralVoiceEngine?.stop()
            app?.voskEngine?.stop()
        }
        stopSystemSpeechRecognitionInternal()
        speaker?.shutdown()
        overlayManager?.hide(reason = "SERVICE_DESTROY", force = true)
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
        private const val POPUP_DISPATCH_TIMEOUT_MS = 32_000L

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
