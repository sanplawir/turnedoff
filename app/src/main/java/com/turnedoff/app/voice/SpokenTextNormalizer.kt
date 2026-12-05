package com.turnedoff.app.voice

import java.util.Locale

/**
 * Normalizes raw ASR transcripts (from Vosk Compact, Vosk HD, or Google Neural) into clean human intent text:
 * - Converts spoken numbers & natural times ("seven in the morning" -> "7:00 am",
 *   "half past six" -> "6:30", "quarter to eight" -> "7:45", "seven thirty at night" -> "7:30 pm").
 * - Repairs common small-model phonetic ASR slips on commands ("sit an alarm" / "set in alarm" -> "set an alarm",
 *   "sit a timer" -> "set a timer", "you tube" -> "YouTube", "spot if i" -> "Spotify", "why fi" -> "Wi-Fi").
 */
object SpokenTextNormalizer {

    private val numberWords = linkedMapOf(
        "fifty nine" to 59, "fifty eight" to 58, "fifty seven" to 57, "fifty six" to 56, "fifty five" to 55,
        "fifty four" to 54, "fifty three" to 53, "fifty two" to 52, "fifty one" to 51, "fifty" to 50,
        "forty nine" to 49, "forty eight" to 48, "forty seven" to 47, "forty six" to 46, "forty five" to 45,
        "forty four" to 44, "forty three" to 43, "forty two" to 42, "forty one" to 41, "forty" to 40,
        "thirty nine" to 39, "thirty eight" to 38, "thirty seven" to 37, "thirty six" to 36, "thirty five" to 35,
        "thirty four" to 34, "thirty three" to 33, "thirty two" to 32, "thirty one" to 31, "thirty" to 30,
        "twenty nine" to 29, "twenty eight" to 28, "twenty seven" to 27, "twenty six" to 26, "twenty five" to 25,
        "twenty four" to 24, "twenty three" to 23, "twenty two" to 22, "twenty one" to 21, "twenty" to 20,
        "nineteen" to 19, "eighteen" to 18, "seventeen" to 17, "sixteen" to 16, "fifteen" to 15,
        "fourteen" to 14, "thirteen" to 13, "twelve" to 12, "eleven" to 11, "ten" to 10,
        "nine" to 9, "eight" to 8, "seven" to 7, "six" to 6, "five" to 5,
        "four" to 4, "three" to 3, "two" to 2, "one" to 1
    )

    private val phoneticRepairs = listOf(
        // Command-verb ASR slip repairs (critical for compact offline models!)
        Regex("^(?:sit|sat|said|send|sell)\\s+(an?\\s+(?:alarm|timer))\\b", RegexOption.IGNORE_CASE) to "set $1",
        Regex("\\bset\\s+(?:in|on|and)\\s+(alarm|timer)\\b", RegexOption.IGNORE_CASE) to "set an $1",
        Regex("^(?:oh\\s+pen|upon|open\\s+up)\\s+([a-z0-9])", RegexOption.IGNORE_CASE) to "open $1",
        Regex("^(?:turn\\s+of|turn\\s+off\\s+of)\\b", RegexOption.IGNORE_CASE) to "turn off",
        Regex("\\b(?:a\\s+larm|elarm|all\\s+arm)\\b", RegexOption.IGNORE_CASE) to "alarm",
        // App & hardware brand repairs
        Regex("\\b(?:you\\s+tube|u\\s+tube|yu\\s*tube)\\b", RegexOption.IGNORE_CASE) to "YouTube",
        Regex("\\b(?:spot\\s+if\\s+i|spot\\s+a\\s+phi|spot\\s+a\\s+fy|spot\\s+if\\s+eye)\\b", RegexOption.IGNORE_CASE) to "Spotify",
        Regex("\\b(?:whats\\s+app|what's\\s+app)\\b", RegexOption.IGNORE_CASE) to "WhatsApp",
        Regex("\\b(?:tik\\s+tok|tick\\s+tock)\\b", RegexOption.IGNORE_CASE) to "TikTok",
        Regex("\\b(?:flash\\s+light)\\b", RegexOption.IGNORE_CASE) to "flashlight",
        Regex("\\b(?:why\\s+fi|wi\\s+fi|wife\\s+eye)\\b", RegexOption.IGNORE_CASE) to "Wi-Fi",
        Regex("\\b(?:blue\\s+tooth)\\b", RegexOption.IGNORE_CASE) to "Bluetooth",
        Regex("\\b(?:play\\s+store)\\b", RegexOption.IGNORE_CASE) to "Play Store",
        Regex("\\b(?:g\\s+mail)\\b", RegexOption.IGNORE_CASE) to "Gmail",
        Regex("\\b(?:insta\\s+gram)\\b", RegexOption.IGNORE_CASE) to "Instagram",
        Regex("\\b(?:face\\s+book)\\b", RegexOption.IGNORE_CASE) to "Facebook"
    )

    private val halfPastRegex = Regex("\\bhalf\\s+past\\s+(\\d{1,2})\\b", RegexOption.IGNORE_CASE)
    private val quarterPastRegex = Regex("\\b(?:a\\s+)?quarter\\s+past\\s+(\\d{1,2})\\b", RegexOption.IGNORE_CASE)
    private val quarterToRegex = Regex("\\b(?:a\\s+)?quarter\\s+(?:to|til|till|before)\\s+(\\d{1,2})\\b", RegexOption.IGNORE_CASE)
    private val oClockRegex = Regex("\\b(\\d{1,2})\\s*(?:o'?clock|sharp)\\b", RegexOption.IGNORE_CASE)
    private val ohMinuteRegex = Regex("\\b(\\d{1,2})\\s+oh\\s+(\\d)\\b", RegexOption.IGNORE_CASE)

    fun normalize(raw: String): String {
        var text = raw.replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) return ""

        for ((pattern, replacement) in phoneticRepairs) {
            text = text.replace(pattern, replacement)
        }

        text = text.replace(Regex("\\b(?:a|an)\\s+(second|minute|hour)\\b", RegexOption.IGNORE_CASE)) { m ->
            "1 ${m.groupValues[1]}"
        }

        if (looksNumericOrTemporal(text)) {
            text = replaceSpokenNumberWords(text)
        }

        text = text.replace(Regex("\\bnoon\\b", RegexOption.IGNORE_CASE), "12:00 pm")
        text = text.replace(Regex("\\bmidnight\\b", RegexOption.IGNORE_CASE), "12:00 am")

        text = halfPastRegex.replace(text) { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            "$h:30"
        }
        text = quarterPastRegex.replace(text) { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            "$h:15"
        }
        text = quarterToRegex.replace(text) { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val prevH = if (h <= 1) 12 else h - 1
            "$prevH:45"
        }
        text = ohMinuteRegex.replace(text) { m ->
            "${m.groupValues[1]}:0${m.groupValues[2]}"
        }
        text = oClockRegex.replace(text) { m ->
            "${m.groupValues[1]}:00"
        }

        return text.replace(Regex("\\s+"), " ").trim()
    }

    private fun looksNumericOrTemporal(text: String): Boolean {
        val lower = text.lowercase(Locale.US)
        return Regex(
            "\\b(alarm|wake|timer|countdown|minute|minutes|min|second|seconds|sec|hour|hours|morning|afternoon|evening|night|tonight|am|pm|a\\.m\\.|p\\.m\\.|o'clock|oclock|past|quarter|half|plus|minus|times|divided|percent|calculate)\\b"
        ).containsMatchIn(lower)
    }

    fun replaceSpokenNumberWords(input: String): String {
        var result = input
        for ((word, value) in numberWords) {
            val regex = Regex("\\b${Regex.escape(word)}\\b", RegexOption.IGNORE_CASE)
            result = result.replace(regex, value.toString())
        }
        return result
    }
}
