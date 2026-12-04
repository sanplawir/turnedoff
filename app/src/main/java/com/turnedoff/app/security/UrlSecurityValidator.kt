package com.turnedoff.app.security

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

object UrlSecurityValidator {

    data class ValidationResult(
        val isValid: Boolean,
        val normalizedUrl: String? = null,
        val error: String? = null
    )

    private val blockedHosts = setOf(
        "localhost",
        "localhost.localdomain",
        "ip6-localhost",
        "ip6-loopback",
        "metadata.google.internal",
        "0.0.0.0"
    )

    fun validateHttpsUrl(rawUrl: String): ValidationResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return ValidationResult(false, error = "URL cannot be empty.")
        }
        if (trimmed.length > 2048) {
            return ValidationResult(false, error = "URL is too long.")
        }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return ValidationResult(false, error = "Invalid URL format.")
        }

        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "https") {
            return ValidationResult(false, error = "Only secure HTTPS URLs are allowed.")
        }

        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.')
        if (host.isNullOrBlank()) {
            return ValidationResult(false, error = "URL must include a valid domain name.")
        }

        if (isPrivateOrUnsafeHost(host)) {
            return ValidationResult(false, error = "Local or private network addresses are blocked for security.")
        }

        if (uri.userInfo != null) {
            return ValidationResult(false, error = "Embedded credentials in URLs are not allowed.")
        }

        return ValidationResult(true, normalizedUrl = uri.toASCIIString())
    }

    internal fun isPrivateOrUnsafeHost(host: String): Boolean {
        val cleanHost = host.removePrefix("[").removeSuffix("]").lowercase(Locale.US)
        if (cleanHost in blockedHosts) return true
        if (cleanHost.endsWith(".local") || cleanHost.endsWith(".internal") || cleanHost.endsWith(".localhost")) {
            return true
        }
        if (cleanHost == "::1" || cleanHost.startsWith("fe80:") || cleanHost.startsWith("fc") || cleanHost.startsWith("fd")) {
            return true
        }
        // Check IPv4 private/loopback/link-local ranges
        val ipv4Parts = cleanHost.split(".")
        if (ipv4Parts.size == 4 && ipv4Parts.all { it.toIntOrNull() in 0..255 }) {
            val a = ipv4Parts[0].toInt()
            val b = ipv4Parts[1].toInt()
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 169 && b == 254) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            if (a == 100 && b in 64..127) return true // CGNAT
        }
        return false
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
