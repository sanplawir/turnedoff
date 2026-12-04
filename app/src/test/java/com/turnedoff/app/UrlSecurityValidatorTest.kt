package com.turnedoff.app

import com.turnedoff.app.security.UrlSecurityValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlSecurityValidatorTest {

    @Test
    fun acceptsValidPublicHttpsFeeds() {
        val result = UrlSecurityValidator.validateHttpsUrl("https://feeds.bbci.co.uk/news/world/rss.xml")
        assertTrue(result.isValid)
        assertEquals("https://feeds.bbci.co.uk/news/world/rss.xml", result.normalizedUrl)
    }

    @Test
    fun rejectsCleartextHttpAndDangerousSchemes() {
        assertFalse(UrlSecurityValidator.validateHttpsUrl("http://example.com/rss.xml").isValid)
        assertFalse(UrlSecurityValidator.validateHttpsUrl("file:///etc/passwd").isValid)
        assertFalse(UrlSecurityValidator.validateHttpsUrl("javascript:alert(1)").isValid)
        assertFalse(UrlSecurityValidator.validateHttpsUrl("").isValid)
    }

    @Test
    fun blocksPrivateAndLoopbackSsrfTargets() {
        val unsafe = listOf(
            "https://localhost/feed.xml",
            "https://127.0.0.1/feed.xml",
            "https://10.0.0.1/internal.xml",
            "https://192.168.1.10/rss",
            "https://172.16.5.2/rss",
            "https://169.254.169.254/latest/meta-data/",
            "https://metadata.google.internal/computeMetadata/v1/",
            "https://[::1]/rss",
            "https://user:pass@example.com/rss"
        )
        unsafe.forEach { url ->
            assertFalse("Expected blocked: $url", UrlSecurityValidator.validateHttpsUrl(url).isValid)
        }
    }

    @Test
    fun computesDeterministicSha256() {
        val h1 = UrlSecurityValidator.sha256Hex("turnedoff")
        val h2 = UrlSecurityValidator.sha256Hex("turnedoff")
        assertEquals(64, h1.length)
        assertEquals(h1, h2)
    }
}
