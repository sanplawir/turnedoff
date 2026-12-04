package com.turnedoff.app.voice

import java.util.Locale

data class WakeMatchResult(
    val matched: Boolean,
    val trailingCommand: String = ""
)

object WakePhraseMatcher {

    // Forgiving regex matching "Jarvis Assemble" and common offline STT variations
    private val wakeRegex = Regex(
        "(?:hey\\s+|ok\\s+|okay\\s+)?(?:jarvis|jarves|javis|garvis|service)[\\s,.-]+(?:assemble|a\\s*simple|a\\s*sample|symbol|assembl[ey]?)",
        RegexOption.IGNORE_CASE
    )

    fun match(transcript: String?): WakeMatchResult {
        if (transcript.isNullOrBlank()) return WakeMatchResult(false)
        val normalized = transcript
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s,.-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val found = wakeRegex.find(normalized) ?: return WakeMatchResult(false)
        val after = normalized.substring(found.range.last + 1)
            .trimStart(',', '.', '-', ' ')
            .trim()
        return WakeMatchResult(matched = true, trailingCommand = after)
    }
}
