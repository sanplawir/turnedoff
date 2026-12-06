package com.turnedoff.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * On-device Android TextToSpeech wrapper that streams synchronized live subtitles
 * with strict stale-utterance guards and a completion watchdog.
 *
 * Uses the system's working default English voice with standard AudioAttributes
 * (never overrides voice with potentially uninstalled stubs or deprecated network keys).
 */
class JarvisSpeaker(
    context: Context,
    private val onSubtitleUpdate: (String) -> Unit,
    private val onSpeakingStateChanged: (Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    @Volatile
    private var isReady = false
    @Volatile
    private var activeSessionId: Long = 0L
    private var pendingSpeak: Pair<String, (() -> Unit)?>? = null
    private var currentDoneCallback: (() -> Unit)? = null
    private val chunkTextById = ConcurrentHashMap<String, String>()
    @Volatile
    private var lastUtteranceId: String? = null
    private var watchdogRunnable: Runnable? = null

    init {
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    try {
                        val langResult = tts?.setLanguage(Locale.US)
                        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts?.setLanguage(Locale.getDefault())
                        }
                        tts?.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        tts?.setSpeechRate(1.04f)
                        tts?.setPitch(0.96f)
                        attachListener()
                    } catch (t: Throwable) {
                        JarvisLog.e("TTS", "Failed to configure TextToSpeech attributes", t)
                    }
                    isReady = true
                    JarvisLog.d("TTS", "TextToSpeech initialized successfully")
                    val queued = pendingSpeak
                    pendingSpeak = null
                    if (queued != null) {
                        mainHandler.post { speak(queued.first, queued.second) }
                    }
                } else {
                    JarvisLog.e("TTS", "TextToSpeech init failed with status=$status")
                }
            }
        } catch (t: Throwable) {
            JarvisLog.e("TTS", "TextToSpeech constructor threw exception", t)
        }
    }

    private fun attachListener() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val sentence = utteranceId?.let { chunkTextById[it] } ?: return
                val session = activeSessionId
                mainHandler.post {
                    if (session != activeSessionId) return@post
                    onSpeakingStateChanged(true)
                    if (sentence.isNotBlank()) onSubtitleUpdate(sentence)
                }
            }

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                val sentence = utteranceId?.let { chunkTextById[it] } ?: return
                val session = activeSessionId
                if (start in 0..sentence.length && end in start..sentence.length) {
                    val windowStart = (start - 32).coerceAtLeast(0).let { idx ->
                        if (idx == 0) 0 else sentence.indexOf(' ', idx).takeIf { it in 1 until start }?.plus(1) ?: idx
                    }
                    val windowEnd = (end + 52).coerceAtMost(sentence.length)
                    val snippet = sentence.substring(windowStart, windowEnd).trim()
                    if (snippet.isNotBlank()) {
                        mainHandler.post {
                            if (session == activeSessionId) onSubtitleUpdate(snippet)
                        }
                    }
                }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null && utteranceId == lastUtteranceId) {
                    val session = activeSessionId
                    mainHandler.post { completeSession(session) }
                }
            }

            @Deprecated("Deprecated in Android API")
            override fun onError(utteranceId: String?) {
                handleError(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                handleError(utteranceId)
            }

            private fun handleError(utteranceId: String?) {
                if (utteranceId == null || utteranceId == lastUtteranceId || lastUtteranceId == null) {
                    val session = activeSessionId
                    mainHandler.post { completeSession(session) }
                }
            }
        })
    }

    private fun completeSession(session: Long) {
        if (session != activeSessionId) return
        cancelWatchdog()
        lastUtteranceId = null
        chunkTextById.clear()
        onSpeakingStateChanged(false)
        val cb = currentDoneCallback
        currentDoneCallback = null
        cb?.invoke()
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    fun speak(text: String, onComplete: (() -> Unit)? = null) {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) {
            onComplete?.invoke()
            return
        }

        mainHandler.post {
            stopInternal(notifyState = false)
            val session = ++activeSessionId
            currentDoneCallback = onComplete

            if (!isReady || tts == null) {
                pendingSpeak = clean to onComplete
                onSpeakingStateChanged(true)
                onSubtitleUpdate(clean.take(180))
                val fallbackWait = (clean.length * 45L).coerceIn(1800L, 4500L)
                val wd = Runnable {
                    if (session == activeSessionId) {
                        pendingSpeak = null
                        completeSession(session)
                    }
                }
                watchdogRunnable = wd
                mainHandler.postDelayed(wd, fallbackWait)
                return@post
            }

            val sentences = splitIntoSubtitles(clean)
            chunkTextById.clear()
            var anyQueued = false

            sentences.forEachIndexed { idx, chunk ->
                val id = "jarvis_${session}_${UUID.randomUUID()}_$idx"
                chunkTextById[id] = chunk
                if (idx == sentences.lastIndex) {
                    lastUtteranceId = id
                }
                val queueMode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                val rc = try {
                    tts?.speak(chunk, queueMode, null, id) ?: TextToSpeech.ERROR
                } catch (t: Throwable) {
                    JarvisLog.e("TTS", "tts.speak threw exception on chunk=$idx", t)
                    TextToSpeech.ERROR
                }
                if (rc == TextToSpeech.SUCCESS) anyQueued = true
            }

            onSpeakingStateChanged(true)
            onSubtitleUpdate(sentences.first())

            // Safety watchdog so muted/broken OEM TTS engines never block listening
            val maxWaitMs = if (anyQueued) {
                (clean.length * 75L + 2600L).coerceIn(3200L, 26000L)
            } else {
                1800L
            }
            val wd = Runnable { completeSession(session) }
            watchdogRunnable = wd
            mainHandler.postDelayed(wd, maxWaitMs)
        }
    }

    fun stop() {
        mainHandler.post { stopInternal(notifyState = true) }
    }

    private fun stopInternal(notifyState: Boolean) {
        activeSessionId++
        cancelWatchdog()
        pendingSpeak = null
        currentDoneCallback = null
        lastUtteranceId = null
        chunkTextById.clear()
        try {
            tts?.stop()
        } catch (t: Throwable) {
            JarvisLog.e("TTS", "tts.stop threw exception", t)
        }
        if (notifyState) {
            onSpeakingStateChanged(false)
        }
    }

    fun shutdown() {
        stop()
        try {
            tts?.shutdown()
        } catch (t: Throwable) {
            JarvisLog.e("TTS", "tts.shutdown threw exception", t)
        }
        tts = null
        isReady = false
    }

    companion object {
        fun splitIntoSubtitles(text: String): List<String> {
            val rawSentences = text.split(Regex("(?<=[.!?])\\s+"))
                .map { it.trim() }
                .filter { it.isNotBlank() }
            if (rawSentences.isEmpty()) return listOf(text.take(160))

            val chunks = mutableListOf<String>()
            for (s in rawSentences) {
                if (s.length <= 150) {
                    chunks.add(s)
                } else {
                    var start = 0
                    while (start < s.length) {
                        val end = (start + 140).coerceAtMost(s.length)
                        val cut = if (end < s.length) {
                            s.lastIndexOf(' ', end).takeIf { it > start + 40 } ?: end
                        } else end
                        chunks.add(s.substring(start, cut).trim())
                        start = cut
                    }
                }
            }
            return chunks.take(8)
        }
    }
}
