package com.turnedoff.app.ai

import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Deterministic zero-hallucination local solver for math, simple conversions,
 * local clock/date, and basic JARVIS greetings — works even without a downloaded LLM.
 */
object LocalDeterministicSolver {

    private val numberFormat = DecimalFormat("#.######")

    data class QuickAnswer(
        val answer: String,
        val spokenText: String,
        val engineLabel: String
    )

    fun trySolve(rawInput: String): QuickAnswer? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.US)

        // 1. Friendly JARVIS greetings / identity
        if (Regex("^((?:hi|hello|hey|yo|good morning|good afternoon|good evening)(?:\\s+jarvis)?|jarvis(?:\\s+assemble)?)[!.?,\\s]*$").matches(lower)) {
            val reply = "Hello! I'm JARVIS, your offline-first AI assistant inside turnedoff. Ask me math or general questions anytime, say \"Jarvis Assemble\" to summon me with voice, or ask about your latest synced news."
            return QuickAnswer(reply, "Hello! I am JARVIS. How can I help you today?", "JARVIS Core")
        }

        if (Regex("^(who are you|what is your name|what's your name|what can you do)[?.!\\s]*$").matches(lower)) {
            val reply = "I'm JARVIS, your private on-device AI companion built into turnedoff.\n\n" +
                "• Instant Math & Clock: Accurate calculations and local date/time offline.\n" +
                "• Grounded News Briefings: Summaries cited directly from your synced RSS feeds so I never invent breaking news.\n" +
                "• General Offline AI: Download Qwen 2.5 in the Models tab for full conversational Q&A, coding, and writing completely offline.\n" +
                "• Voice Summon: Enable Background Voice in the JARVIS tab and say \"Jarvis Assemble\" anywhere."
            return QuickAnswer(
                reply,
                "I'm JARVIS, your offline AI assistant. I can solve math, summarize your synced news with citations, and answer general questions privately on your phone.",
                "JARVIS Core"
            )
        }

        // 2. Local date & time (100% accurate offline)
        if (Regex(".*\\b(what time is it|current time|time now|tell me the time)\\b.*").matches(lower)) {
            val timeStr = SimpleDateFormat("h:mm a", Locale.US).format(Date())
            val dateStr = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).format(Date())
            val reply = "It is currently $timeStr ($dateStr)."
            return QuickAnswer(reply, "It is currently $timeStr.", "JARVIS Local Clock")
        }

        if (Regex(".*\\b(what(?:'s| is) (?:today'?s |the )?date|what day is (?:it|today))\\b.*").matches(lower)) {
            val dateStr = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).format(Date())
            val reply = "Today is $dateStr."
            return QuickAnswer(reply, reply, "JARVIS Local Clock")
        }

        // 3. Deterministic math expression evaluation (e.g. "1 + 1", "what is 25 * 4?", "sqrt(144)", "15% of 200")
        val mathResult = tryEvaluateMath(lower)
        if (mathResult != null) {
            val (exprDisplay, value) = mathResult
            val formatted = formatDouble(value)
            val reply = "$exprDisplay = $formatted"
            return QuickAnswer(reply, "$exprDisplay equals $formatted.", "JARVIS Math Engine")
        }

        return null
    }

    internal fun tryEvaluateMath(rawLower: String): Pair<String, Double>? {
        // Handle "X% of Y"
        val pctMatch = Regex("(?:what(?:'s| is)\\s+)?(-?\\d+(?:\\.\\d+)?)\\s*(?:%|percent)\\s+of\\s+(-?\\d+(?:\\.\\d+)?)").find(rawLower)
        if (pctMatch != null) {
            val pct = pctMatch.groupValues[1].toDoubleOrNull() ?: return null
            val base = pctMatch.groupValues[2].toDoubleOrNull() ?: return null
            val res = (pct / 100.0) * base
            if (res.isFinite()) return "${pctMatch.groupValues[1]}% of ${pctMatch.groupValues[2]}" to res
        }

        // Handle "square root of X" / "sqrt(X)"
        val sqrtMatch = Regex("(?:square root of|sqrt\\s*\\(?\\s*)(-?\\d+(?:\\.\\d+)?)\\s*\\)?").find(rawLower)
        if (sqrtMatch != null) {
            val v = sqrtMatch.groupValues[1].toDoubleOrNull() ?: return null
            if (v >= 0.0) return "√${sqrtMatch.groupValues[1]}" to sqrt(v)
        }

        // Convert spoken math words into symbols
        var expr = rawLower
            .replace(Regex("^(?:hey\\s+)?(?:jarvis\\s+)?(?:what(?:'s| is)|calculate|compute|solve|evaluate)\\s+"), "")
            .replace(Regex("[?!.,]+$"), "")
            .replace("divided by", "/")
            .replace("multiplied by", "*")
            .replace("times", "*")
            .replace("plus", "+")
            .replace("minus", "-")
            .replace("x", "*")
            .replace("×", "*")
            .replace("÷", "/")
            .trim()

        // Must contain at least one digit and one operator, and ONLY safe math characters
        if (!expr.any { it.isDigit() }) return null
        if (!expr.any { it in "+-*/^" }) return null
        if (!Regex("^[0-9.+\\-*/^()\\s]+$").matches(expr)) return null

        val value = try {
            RecursiveMathParser(expr).parse()
        } catch (_: Exception) {
            null
        } ?: return null

        if (!value.isFinite()) return null
        val cleanDisplay = expr.replace(Regex("\\s+"), " ").trim()
        return cleanDisplay to value
    }

    private fun formatDouble(v: Double): String {
        val rounded = kotlin.math.round(v)
        return if (kotlin.math.abs(v - rounded) < 1e-9 && kotlin.math.abs(rounded) < 1e15) {
            rounded.toLong().toString()
        } else {
            numberFormat.format(v)
        }
    }

    private class RecursiveMathParser(private val s: String) {
        private var pos = 0

        fun parse(): Double {
            val result = parseExpression()
            skipWhitespace()
            if (pos < s.length) throw IllegalArgumentException("Unexpected trailing token")
            return result
        }

        private fun skipWhitespace() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        private fun parseExpression(): Double {
            var left = parseTerm()
            while (true) {
                skipWhitespace()
                if (pos >= s.length) break
                when (s[pos]) {
                    '+' -> { pos++; left += parseTerm() }
                    '-' -> { pos++; left -= parseTerm() }
                    else -> return left
                }
            }
            return left
        }

        private fun parseTerm(): Double {
            var left = parsePower()
            while (true) {
                skipWhitespace()
                if (pos >= s.length) break
                when (s[pos]) {
                    '*' -> { pos++; left *= parsePower() }
                    '/' -> {
                        pos++
                        val divisor = parsePower()
                        if (divisor == 0.0) throw ArithmeticException("Division by zero")
                        left /= divisor
                    }
                    else -> return left
                }
            }
            return left
        }

        private fun parsePower(): Double {
            val base = parseUnary()
            skipWhitespace()
            if (pos < s.length && s[pos] == '^') {
                pos++
                val exp = parsePower()
                return base.pow(exp)
            }
            return base
        }

        private fun parseUnary(): Double {
            skipWhitespace()
            if (pos < s.length && s[pos] == '+') { pos++; return parseUnary() }
            if (pos < s.length && s[pos] == '-') { pos++; return -parseUnary() }
            return parsePrimary()
        }

        private fun parsePrimary(): Double {
            skipWhitespace()
            if (pos < s.length && s[pos] == '(') {
                pos++
                val value = parseExpression()
                skipWhitespace()
                if (pos >= s.length || s[pos] != ')') throw IllegalArgumentException("Missing closing parenthesis")
                pos++
                return value
            }
            val start = pos
            while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) pos++
            if (start == pos) throw IllegalArgumentException("Expected number")
            return s.substring(start, pos).toDouble()
        }
    }
}
