package com.turnedoff.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AudioInputOwner {
    NONE,
    BACKGROUND_WAKE,
    POPUP_COMMAND,
    CONVERSATION_MIC,
    VOICE_ENROLLMENT
}

enum class AudioInputStatus {
    IDLE,
    LISTENING,
    ERROR
}

data class AudioInputSnapshot(
    val status: AudioInputStatus = AudioInputStatus.IDLE,
    val owner: AudioInputOwner = AudioInputOwner.NONE,
    val engineName: String = "",
    val errorMessage: String? = null
)

/**
 * Single shared microphone arbiter for the entire app.
 *
 * Guarantees that ONLY ONE audio consumer owns the microphone at any instant:
 * - Background "Jarvis Assemble" wake listener ([AudioInputOwner.BACKGROUND_WAKE])
 * - Floating popup command dictation ([AudioInputOwner.POPUP_COMMAND])
 * - Conversation/Ask tab mic button ([AudioInputOwner.CONVERSATION_MIC])
 * - Owner voiceprint enrollment ([AudioInputOwner.VOICE_ENROLLMENT])
 *
 * Whenever a foreground consumer acquires the mic, the active background listener is
 * synchronously stopped BEFORE the new recorder opens, and automatically resumed on release.
 */
class SharedAudioInputManager(private val context: Context) {

    private val lock = Any()
    private var currentOwner: AudioInputOwner = AudioInputOwner.NONE
    private var currentUsesSharedOfflineEngine: Boolean = false
    private var activePreemptCallback: (() -> Unit)? = null
    private var suspendedBackgroundResume: (() -> Unit)? = null
    private var backgroundResumeHandler: (() -> Unit)? = null

    private val _snapshot = MutableStateFlow(AudioInputSnapshot())
    val snapshot: StateFlow<AudioInputSnapshot> = _snapshot.asStateFlow()

    fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    fun registerBackgroundResumeHandler(handler: (() -> Unit)?) {
        synchronized(lock) {
            backgroundResumeHandler = handler
        }
    }

    fun currentOwner(): AudioInputOwner = synchronized(lock) { currentOwner }

    /**
     * Acquires exclusive microphone ownership for [owner].
     * When both the previous owner and new owner share the warm in-process offline ASR engine
     * ([usesSharedOfflineEngine] == true), hands over ownership in 0ms WITHOUT tearing down AudioRecord!
     * When switching to/from a separate recorder (e.g. raw Enrollment AudioRecord),
     * synchronously preempts the previous owner so two recorders never open the mic at once.
     */
    fun acquire(
        owner: AudioInputOwner,
        engineName: String = "",
        usesSharedOfflineEngine: Boolean = false,
        onPreempted: () -> Unit
    ): Result<Unit> {
        if (!hasRecordAudioPermission()) {
            val msg = "Microphone permission (RECORD_AUDIO) is required. Grant Microphone access to speak."
            reportError(owner, msg)
            return Result.failure(SecurityException(msg))
        }

        synchronized(lock) {
            val prevOwner = currentOwner
            val warmHandoff = prevOwner != AudioInputOwner.NONE &&
                prevOwner != owner &&
                currentUsesSharedOfflineEngine &&
                usesSharedOfflineEngine

            val prevPreempt = if (prevOwner != AudioInputOwner.NONE && prevOwner != owner && !warmHandoff) {
                activePreemptCallback
            } else {
                null
            }

            if (prevOwner == AudioInputOwner.BACKGROUND_WAKE &&
                (owner == AudioInputOwner.CONVERSATION_MIC || owner == AudioInputOwner.VOICE_ENROLLMENT)
            ) {
                suspendedBackgroundResume = backgroundResumeHandler
            }

            if (warmHandoff) {
                JarvisLog.d("MIC_START", "0ms warm offline-engine handoff from $prevOwner -> $owner (AudioRecord kept alive)")
            } else if (prevPreempt != null) {
                JarvisLog.d("MIC_START", "Preempting previous mic owner=$prevOwner for new owner=$owner")
                try {
                    prevPreempt.invoke()
                } catch (t: Throwable) {
                    JarvisLog.e("MIC_START", "Error stopping previous mic owner=$prevOwner", t)
                }
            }

            currentOwner = owner
            currentUsesSharedOfflineEngine = usesSharedOfflineEngine
            activePreemptCallback = onPreempted
            _snapshot.value = AudioInputSnapshot(
                status = AudioInputStatus.LISTENING,
                owner = owner,
                engineName = engineName,
                errorMessage = null
            )
            JarvisLog.d("MIC_START", "state=LISTENING owner=$owner engine=\"$engineName\" prevOwner=$prevOwner warmHandoff=$warmHandoff")
        }

        return Result.success(Unit)
    }

    fun updateEngineName(owner: AudioInputOwner, engineName: String) {
        synchronized(lock) {
            if (currentOwner == owner) {
                _snapshot.value = _snapshot.value.copy(
                    status = AudioInputStatus.LISTENING,
                    engineName = engineName,
                    errorMessage = null
                )
            }
        }
    }

    fun reportError(owner: AudioInputOwner, message: String) {
        var resumeCallback: (() -> Unit)? = null
        synchronized(lock) {
            JarvisLog.e("MIC_START", "state=ERROR owner=$owner reason=\"$message\"")
            if (currentOwner == owner) {
                currentOwner = AudioInputOwner.NONE
                currentUsesSharedOfflineEngine = false
                activePreemptCallback = null
                if (owner == AudioInputOwner.CONVERSATION_MIC || owner == AudioInputOwner.VOICE_ENROLLMENT) {
                    resumeCallback = suspendedBackgroundResume
                    suspendedBackgroundResume = null
                }
            }
            _snapshot.value = AudioInputSnapshot(
                status = AudioInputStatus.ERROR,
                owner = owner,
                engineName = "",
                errorMessage = message
            )
        }
        resumeCallback?.let { invokeResumeSafe(it) }
    }

    fun clearError() {
        synchronized(lock) {
            if (_snapshot.value.status == AudioInputStatus.ERROR) {
                _snapshot.value = AudioInputSnapshot(
                    status = if (currentOwner != AudioInputOwner.NONE) AudioInputStatus.LISTENING else AudioInputStatus.IDLE,
                    owner = currentOwner,
                    engineName = _snapshot.value.engineName,
                    errorMessage = null
                )
            }
        }
    }

    fun release(owner: AudioInputOwner, resumeBackground: Boolean = true) {
        var resumeCallback: (() -> Unit)? = null
        synchronized(lock) {
            if (currentOwner != owner) return
            currentOwner = AudioInputOwner.NONE
            currentUsesSharedOfflineEngine = false
            activePreemptCallback = null
            _snapshot.value = AudioInputSnapshot(
                status = AudioInputStatus.IDLE,
                owner = AudioInputOwner.NONE,
                engineName = "",
                errorMessage = null
            )
            JarvisLog.d("MIC_START", "state=IDLE owner=$owner released (resumeBg=$resumeBackground)")
            if (resumeBackground && (owner == AudioInputOwner.CONVERSATION_MIC || owner == AudioInputOwner.VOICE_ENROLLMENT)) {
                resumeCallback = suspendedBackgroundResume
                suspendedBackgroundResume = null
            }
        }
        resumeCallback?.let { invokeResumeSafe(it) }
    }

    private fun invokeResumeSafe(callback: () -> Unit) {
        try {
            JarvisLog.d("MIC_START", "Resuming background wake listener after foreground mic release")
            callback.invoke()
        } catch (t: Throwable) {
            JarvisLog.e("MIC_START", "Failed to resume background wake listener", t)
        }
    }
}
