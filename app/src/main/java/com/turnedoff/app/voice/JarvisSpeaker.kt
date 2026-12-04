package com.turnedoff.app.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

/**
 * On-device Android TextToSpeech wrapper that streams live subtitle chunks
 * synchronized with JARVIS's spoken sentences.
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
    private var pendingSpeak: Pair<String, (() -> Unit)?>? = null
    private var currentDoneCallback: (() -> Unit)? = null
    private val chunkTextById = HashMap<String, String>()
    private var lastUtteranceId: String? = null

    init {
        runCatching {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    runCatching {
                        tts?.language = Locale.US
                        tts?.setSpeechRate(1.03f)
                        tts?.setPitch(0.96f)
                        attachListener()
                    }
                    isReady = true
                    val queued = pendingSpeak
                    pendingSpeak = null
                    if (queued != null) {
                        speak(queued.first, queued.second)
                    }
                }
            }
        }
    }

    private fun attachListener() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val sentence = utteranceId?.let { chunkTextById[it] }.orEmpty()
                mainHandler.post {
                    onSpeakingStateChanged(true)
                    if (sentence.isNotBlank()) onSubtitleUpdate(sentence)
                }
            }

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                val sentence = utteranceId?.let { chunkTextById[it] } ?: return
                if (start in 0..sentence.length && end in start..sentence.length) {
                    // Show a crisp progressive caption window around the current spoken phrase
                    val windowStart = (start - 32).coerceAtLeast(0).let { idx ->
                        if (idx == 0) 0 else sentence.indexOf(' ', idx).takeIf { it in 1 until start }?.plus(1) ?: idx
                    }
                    val windowEnd = (end + 48).coerceAtMost(sentence.length)
                    val snippet = sentence.substring(windowStart, windowEnd).trim()
                    if (snippet.isNotBlank()) {
                        mainHandler.post { onSubtitleUpdate(snippet) }
                    }
                }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == lastUtteranceId) {
                    mainHandler.post {
                        onSpeakingStateChanged(false)
                        val cb = currentDoneCallback
                        currentDoneCallback = null
                        cb?.invoke()
                    }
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
                if (utteranceId == lastUtteranceId || lastUtteranceId == null) {
                    mainHandler.post {
                        onSpeakingStateChanged(false)
                        val cb = currentDoneCallback
                        currentDoneCallback = null
                        cb?.invoke()
                    }
                }
            }
        })
    }

    fun speak(text: String, onComplete: (() -> Unit)? = null) {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) {
            onComplete?.invoke()
            return
        }

        if (!isReady || tts == null) {
            pendingSpeak = clean to onComplete
            mainHandler.post {
                onSpeakingStateChanged(true)
                onSubtitleUpdate(clean.take(140))
            }
            // Fallback timer if TTS engine isn't installed on an unusual ROM
            mainHandler.postDelayed({
                if (!isReady && pendingSpeak?.first == clean) {
                    pendingSpeak = null
                    onSpeakingStateChanged(false)
                    onComplete?.invoke()
                }
            }, 3200L)
            return
        }

        stop()
        currentDoneCallback = onComplete
        chunkTextById.clear()

        val sentences = splitIntoSubtitles(clean)
        sentences.forEachIndexed { idx, chunk ->
            val id = "jarvis_${UUID.randomUUID()}_$idx"
            chunkTextById[id] = chunk
            if (idx == sentences.lastIndex) {
                lastUtteranceId = id
            }
            val queueMode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            runCatching {
                tts?.speak(chunk, queueMode, null, id)
            }
        }
    }

    fun stop() {
        pendingSpeak = null
        currentDoneCallback = null
        lastUtteranceId = null
        runCatching { tts?.stop() }
        mainHandler.post { onSpeakingStateChanged(false) }
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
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
                if (s.length <= 140) {
                    chunks.add(s)
                } else {
                    var start = 0
                    while (start < s.length) {
                        val end = (start + 130).coerceAtMost(s.length)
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
