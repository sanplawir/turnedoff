package com.turnedoff.app.sync

object HtmlSanitizer {
    private val scriptOrStyleRegex = Regex("<(script|style|noscript|iframe)[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE)
    private val blockBreakRegex = Regex("</?(p|br|div|li|h[1-6]|tr|blockquote|section|article)[^>]*>", RegexOption.IGNORE_CASE)
    private val inlineTagRegex = Regex("</?(b|strong|i|em|u|s|a|span|small|mark|code|sub|sup)[^>]*>", RegexOption.IGNORE_CASE)
    private val otherTagRegex = Regex("<[^>]+>")
    private val numericEntityRegex = Regex("&#(x?[0-9a-fA-F]+);")
    private val multiSpaceRegex = Regex("[ \\t\\x0B\\f\\r]+")
    private val multiNewlineRegex = Regex("\\n{3,}")

    private val namedEntities = mapOf(
        "&amp;" to "&",
        "&lt;" to "<",
        "&gt;" to ">",
        "&quot;" to "\"",
        "&apos;" to "'",
        "&#39;" to "'",
        "&nbsp;" to " ",
        "&mdash;" to "—",
        "&ndash;" to "–",
        "&hellip;" to "...",
        "&lsquo;" to "'",
        "&rsquo;" to "'",
        "&ldquo;" to "\"",
        "&rdquo;" to "\""
    )

    fun toPlainText(rawHtml: String?, maxLength: Int = 8000): String {
        if (rawHtml.isNullOrBlank()) return ""
        var text = rawHtml
            .replace(scriptOrStyleRegex, " ")
            .replace(blockBreakRegex, "\n")
            .replace(inlineTagRegex, "")
            .replace(otherTagRegex, " ")

        for ((entity, replacement) in namedEntities) {
            text = text.replace(entity, replacement)
        }
        text = numericEntityRegex.replace(text) { match ->
            val code = match.groupValues[1]
            val codePoint = try {
                if (code.startsWith("x", ignoreCase = true)) {
                    code.substring(1).toInt(16)
                } else {
                    code.toInt(10)
                }
            } catch (_: NumberFormatException) {
                -1
            }
            if (codePoint in 32..0x10FFFF) String(Character.toChars(codePoint)) else " "
        }

        text = text
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .replace(multiSpaceRegex, " ")
            .lines()
            .joinToString("\n") { it.trim() }
            .replace(multiNewlineRegex, "\n\n")
            .trim()

        return if (text.length > maxLength) text.take(maxLength).trimEnd() + "..." else text
    }

    fun summarizeSnippet(text: String, maxChars: Int = 320): String {
        val flat = text.replace("\n", " ").replace(multiSpaceRegex, " ").trim()
        if (flat.length <= maxChars) return flat
        val cut = flat.lastIndexOf(' ', maxChars).takeIf { it > maxChars / 2 } ?: maxChars
        return flat.take(cut).trimEnd('.', ',', ';', ':') + "..."
    }
}
