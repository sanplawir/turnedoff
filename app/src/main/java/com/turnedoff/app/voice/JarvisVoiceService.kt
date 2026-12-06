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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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

/**
 * Foreground microphone service for JARVIS ("Jarvis Assemble") + Floating Robot Orb.
 *
 * Uses strictly our on-device offline speech transcribers ONLY (Google SpeechRecognizer removed):
 * 1. Modern Neural Streaming Zipformer2 (Sherpa-ONNX)
 * 2. Compact Vosk Offline ASR
 */
class JarvisVoiceService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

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
                if (mode == VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION &&
                    currentMode == JarvisMode.COMMAND_LISTENING &&
                    latestPartialText.isBlank()
                ) {
                    val prompt = "Listening... speak now!"
                    JarvisStateBus.update { it.copy(liveSubtitle = prompt) }
                    overlayManager?.update(JarvisMode.COMMAND_LISTENING, prompt)
                }
            }
        }

        override fun onMicLevel(level: Float) {
            if (inAppMicOwnsEngine.get()) return
            JarvisStateBus.update { it.copy(micLevel = level) }
            overlayManager?.updateMicLevel(level)
        }

        override fun onWakePhraseDetected(trailingCommand: String) {
            mainHandler.post {
                if (!isDestroyed && !inAppMicOwnsEngine.get()) {
                    summonJarvisOverlay(trailingCommand)
                }
            }
        }

        override fun onDictationPartial(partialText: String) {
            mainHandler.post {
                if (!isDestroyed && !inAppMicOwnsEngine.get() && currentMode == JarvisMode.COMMAND_LISTENING) {
                    latestPartialText = partialText
                    val caption = "\"$partialText\""
                    JarvisStateBus.update { it.copy(liveSubtitle = caption, lastTranscript = partialText) }
                    overlayManager?.update(JarvisMode.COMMAND_LISTENING, caption)
                }
            }
        }

        override fun onDictationFinal(finalText: String) {
            mainHandler.post {
                if (isDestroyed || inAppMicOwnsEngine.get()) return@post
                // Guard against stale delayed callbacks arriving AFTER we already transitioned to THINKING/SPEAKING/WAKE!
                if (currentMode != JarvisMode.COMMAND_LISTENING) {
                    JarvisLog.d("TRANSCRIPT", "Ignoring stale offline ASR final=\"$finalText\" while currentMode=$currentMode")
                    return@post
                }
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
                if (isDestroyed || inAppMicOwnsEngine.get()) return@post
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
                    if (!isDestroyed && !inAppMicOwnsEngine.get()) {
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
                    !inAppMicOwnsEngine.get() &&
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
                val a = application as? TurnedOffApp
                when {
                    usingNeural -> a?.neuralVoiceEngine?.forceFinishDictation()
                    usingVosk -> a?.voskEngine?.forceFinishDictation()
                    else -> {
                        val text = latestPartialText.trim()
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
                    else -> "Offline voice pack not installed. Open the JARVIS tab to download Neural Zipformer2 (~68 MB)."
                }
                JarvisStateBus.update {
                    it.copy(
                        isBackgroundRunning = true,
                        mode = JarvisMode.WAKE_LISTENING,
                        liveSubtitle = readyMsg,
                        engineStatus = readyMsg,
                        statusNote = if (!usingNeural && !usingVosk) readyMsg else null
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
    }

    private fun transitionToWakeStandby(keepOverlayVisible: Boolean) {
        if (inAppMicOwnsEngine.get()) return
        currentMode = JarvisMode.WAKE_LISTENING
        val app = application as? TurnedOffApp
        val neuralPaths = app?.offlineVoiceModelManager?.getNeuralModelPaths()
        val voskPath = app?.offlineVoiceModelManager?.getVoiceModelPath()

        if (neuralPaths == null && voskPath == null) {
            usingNeural = false
            usingVosk = false
            val msg = "No offline voice pack installed. Open the JARVIS tab to download the Neural Voice Pack (~68 MB)."
            JarvisLog.e("MIC_START", "Wake standby unavailable: $msg")
            app?.audioInputManager?.reportError(AudioInputOwner.BACKGROUND_WAKE, msg)
            JarvisStateBus.update {
                it.copy(
                    isBackgroundRunning = isBackgroundMode,
                    mode = JarvisMode.IDLE,
                    engineStatus = msg,
                    liveSubtitle = if (keepOverlayVisible) it.liveSubtitle else msg,
                    statusNote = msg
                )
            }
            return
        }

        val acquired = app.audioInputManager.acquire(
            owner = AudioInputOwner.BACKGROUND_WAKE,
            engineName = if (neuralPaths != null) "Neural Zipformer2 Wake" else "Vosk Wake",
            usesSharedOfflineEngine = true,
            onPreempted = { stopRecordersSynchronouslyForPreempt() }
        )
        if (acquired.isFailure) {
            JarvisLog.e("MIC_START", "Cannot start background wake standby: ${acquired.exceptionOrNull()?.message}")
            return
        }

        usingNeural = neuralPaths != null
        usingVosk = neuralPaths == null && voskPath != null

        val standbyLabel = if (usingNeural) {
            "Neural Offline Standby · Say \"Jarvis Assemble\""
        } else {
            "Offline Standby · Say \"Jarvis Assemble\""
        }
        JarvisStateBus.update {
            it.copy(
                isBackgroundRunning = isBackgroundMode,
                mode = JarvisMode.WAKE_LISTENING,
                liveSubtitle = if (keepOverlayVisible) it.liveSubtitle else standbyLabel
            )
        }

        if (neuralPaths != null) {
            app.voskEngine.stop()
            val started = app.neuralVoiceEngine.start(
                paths = neuralPaths,
                mode = VoskOfflineVoiceEngine.ListenMode.WAKE_PHRASE,
                listener = offlineAsrListener
            )
            if (started) return
            usingNeural = false
            JarvisLog.e("MIC_START", "NeuralOfflineVoiceEngine failed to start WAKE_PHRASE; trying Vosk fallback")
        }

        if (voskPath != null) {
            app.neuralVoiceEngine.stop()
            usingVosk = true
            val started = app.voskEngine.start(voskPath, VoskOfflineVoiceEngine.ListenMode.WAKE_PHRASE, offlineAsrListener)
            if (!started) {
                usingVosk = false
                val err = "Offline wake engine could not open microphone."
                JarvisLog.e("MIC_START", err)
                app.audioInputManager.reportError(AudioInputOwner.BACKGROUND_WAKE, err)
            }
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
        JarvisLog.d("MIC_START", "Starting popup command listening (on-device offline ASR only)")
        mainHandler.removeCallbacks(hideOverlayRunnable)
        latestPartialText = ""
        hasDisplayedFinalOutcome = false
        overlayManager?.markPendingSession()
        currentMode = JarvisMode.COMMAND_LISTENING

        val app = application as? TurnedOffApp
        val neuralPaths = app?.offlineVoiceModelManager?.getNeuralModelPaths()
        val modelPath = app?.offlineVoiceModelManager?.getVoiceModelPath()

        if (neuralPaths == null && modelPath == null) {
            val err = "No offline voice pack installed. Open the JARVIS tab to download the Neural Voice Pack (~68 MB)."
            JarvisLog.e("MIC_START", "Popup dictation blocked: $err")
            app?.audioInputManager?.reportError(AudioInputOwner.POPUP_COMMAND, err)
            currentMode = JarvisMode.IDLE
            hasDisplayedFinalOutcome = true
            pendingDismissReason = "POST_ERROR_TIMEOUT"
            JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = err, statusNote = err) }
            overlayManager?.show(JarvisMode.IDLE, err, isFinalOutcome = true)
            mainHandler.postDelayed(hideOverlayRunnable, 12_000L)
            return
        }

        val acquired = app.audioInputManager.acquire(
            owner = AudioInputOwner.POPUP_COMMAND,
            engineName = if (neuralPaths != null) "Neural Zipformer2" else "Vosk Offline",
            usesSharedOfflineEngine = true,
            onPreempted = { stopRecordersSynchronouslyForPreempt() }
        )
        if (acquired.isFailure) {
            val err = acquired.exceptionOrNull()?.message ?: "Microphone permission required."
            currentMode = JarvisMode.IDLE
            hasDisplayedFinalOutcome = true
            pendingDismissReason = "POST_ERROR_TIMEOUT"
            overlayManager?.show(JarvisMode.IDLE, err, isFinalOutcome = true)
            mainHandler.postDelayed(hideOverlayRunnable, 10_000L)
            return
        }

        // Priority 1: Modern Neural Streaming Zipformer2 (Sherpa-ONNX, high accuracy, 0ms handover!)
        if (neuralPaths != null) {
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
            JarvisLog.e("MIC_START", "NeuralOfflineVoiceEngine failed to start COMMAND_DICTATION; trying Vosk fallback")
        }

        // Priority 2: Compact Vosk Dictation
        if (modelPath != null) {
            app.neuralVoiceEngine.stop()
            usingNeural = false
            usingVosk = true
            val promptMsg = "Listening offline... speak now."
            JarvisStateBus.update {
                it.copy(
                    mode = JarvisMode.COMMAND_LISTENING,
                    liveSubtitle = promptMsg,
                    engineStatus = "Vosk Offline Dictation Ready · Speak now..."
                )
            }
            overlayManager?.show(JarvisMode.COMMAND_LISTENING, promptMsg)
            val started = app.voskEngine.start(modelPath, VoskOfflineVoiceEngine.ListenMode.COMMAND_DICTATION, offlineAsrListener)
            if (started) return
            usingVosk = false
        }

        val err = "Couldn't start offline speech recognizer (microphone busy or model unreadable). Tap Ask to retry."
        JarvisLog.e("MIC_START", err)
        app.audioInputManager.reportError(AudioInputOwner.POPUP_COMMAND, err)
        currentMode = JarvisMode.IDLE
        hasDisplayedFinalOutcome = true
        pendingDismissReason = "POST_ERROR_TIMEOUT"
        JarvisStateBus.update { it.copy(mode = JarvisMode.IDLE, liveSubtitle = err, statusNote = err) }
        overlayManager?.show(JarvisMode.IDLE, err, isFinalOutcome = true)
        mainHandler.postDelayed(hideOverlayRunnable, 12_000L)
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

        val engineNote = when {
            (application as? TurnedOffApp)?.offlineVoiceModelManager?.isNeuralModelInstalled() == true ->
                "100% Offline Neural Zipformer2 Ready · Say \"Jarvis Assemble\" anywhere."
            (application as? TurnedOffApp)?.offlineVoiceModelManager?.isVoiceModelInstalled() == true ->
                "100% Offline Vosk Ready · Say \"Jarvis Assemble\" anywhere."
            else ->
                "Install the Neural Voice Pack in the JARVIS tab to activate offline voice."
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
            try {
                context.startService(intent)
            } catch (t: Throwable) {
                JarvisLog.e("SERVICE", "stopBackground failed", t)
            }
        }

        fun pauseForInApp(context: Context) {
            if (!JarvisStateBus.state.value.isBackgroundRunning) return
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_PAUSE_FOR_INAPP
            }
            try {
                context.startService(intent)
            } catch (t: Throwable) {
                JarvisLog.e("MIC_START", "pauseForInApp failed", t)
            }
        }

        fun resumeAfterInApp(context: Context) {
            if (!JarvisStateBus.state.value.isBackgroundRunning) return
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_RESUME_AFTER_INAPP
            }
            try {
                context.startService(intent)
            } catch (t: Throwable) {
                JarvisLog.e("MIC_START", "resumeAfterInApp failed", t)
            }
        }
    }
}
