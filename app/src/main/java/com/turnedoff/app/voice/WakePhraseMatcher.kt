package com.turnedoff.app.voice

import java.util.Locale

data class WakeMatchResult(
    val matched: Boolean,
    val trailingCommand: String = ""
)

object WakePhraseMatcher {

    /**
     * Focused Vosk wake-word grammar JSON used during background WAKE_PHRASE standby.
     * Restricting decoding to the wake phrase + "[unk]" boosts offline wake accuracy
     * dramatically even with accents, quiet voices, or background room noise.
     */
    const val VOSK_WAKE_GRAMMAR_JSON: String =
        """["jarvis assemble", "hey jarvis assemble", "ok jarvis assemble", "jarvis a simple", "jarvis symbol", "jarvis", "assemble", "[unk]"]"""

    // Forgiving regex matching "Jarvis Assemble" and common small-model STT phonetic variants
    private val wakeRegex = Regex(
        "(?:hey\\s+|ok\\s+|okay\\s+)?(?:jarvis|jarves|javis|garvis|charvis|travis|service|jar\\s+is|job\\s+is|java\\s+is)[\\s,.-]+(?:assemble|a\\s*simple|a\\s*sample|a\\s*symbol|symbol|assembl[ey]?|simple)",
        RegexOption.IGNORE_CASE
    )

    fun match(transcript: String?): WakeMatchResult {
        if (transcript.isNullOrBlank()) return WakeMatchResult(false)
        val normalized = transcript
            .lowercase(Locale.US)
            .replace("[unk]", " ")
            .replace(Regex("[^a-z0-9\\s,.-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (normalized.isEmpty()) return WakeMatchResult(false)

        val found = wakeRegex.find(normalized) ?: return WakeMatchResult(false)
        val after = normalized.substring(found.range.last + 1)
            .trimStart(',', '.', '-', ' ')
            .trim()
        return WakeMatchResult(matched = true, trailingCommand = after)
    }
}
