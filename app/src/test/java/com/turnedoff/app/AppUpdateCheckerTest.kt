package com.turnedoff.app

import com.turnedoff.app.update.AppSelfUpdater
import com.turnedoff.app.update.AppUpdateChecker
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun parsesValidHttpsUpdateManifest() {
        val json = """
            {
              "versionCode": 2,
              "versionName": "1.1.0",
              "releaseNotes": "Faster FTS5 ranking and improved offline summaries.",
              "downloadUrl": "https://github.com/sanplawir/turnedoff/releases/download/v1.1.0/turnedoff-arm64.apk",
              "siteUrl": "https://sanplawir.github.io/turnedoff/",
              "sha256": "abcdef0123456789"
            }
        """.trimIndent()

        val info = AppUpdateChecker.parseManifest(json)
        assertNotNull(info)
        assertEquals(2, info!!.versionCode)
        assertEquals("1.1.0", info.versionName)
        assertTrue(info.downloadUrl.startsWith("https://"))
        assertTrue(AppUpdateChecker.isUpdateAvailable(info, currentVersionCode = 1))
        assertFalse(AppUpdateChecker.isUpdateAvailable(info, currentVersionCode = 2))
        assertFalse(AppUpdateChecker.isUpdateAvailable(info, currentVersionCode = 3))
    }

    @Test
    fun rejectsInsecureOrMalformedManifest() {
        val httpDownload = """
            {
              "versionCode": 2,
              "versionName": "1.1.0",
              "releaseNotes": "Insecure test",
              "downloadUrl": "http://evil.example.com/app.apk",
              "siteUrl": "https://sanplawir.github.io/turnedoff/"
            }
        """.trimIndent()
        assertNull(AppUpdateChecker.parseManifest(httpDownload))

        val ssrfSite = """
            {
              "versionCode": 2,
              "versionName": "1.1.0",
              "releaseNotes": "SSRF test",
              "downloadUrl": "https://github.com/sanplawir/turnedoff/releases/latest/download/turnedoff-arm64.apk",
              "siteUrl": "https://127.0.0.1/admin"
            }
        """.trimIndent()
        assertNull(AppUpdateChecker.parseManifest(ssrfSite))

        assertNull(AppUpdateChecker.parseManifest("{ invalid json"))
        assertNull(AppUpdateChecker.parseManifest("""{"versionCode": 0, "versionName": ""}"""))
    }

    @Test
    fun deduplicatesNotificationsAndDialogsPerVersion() {
        assertTrue(AppUpdateChecker.shouldNotifyForVersion(remoteVersionCode = 2, lastNotifiedVersionCode = 0))
        assertFalse(AppUpdateChecker.shouldNotifyForVersion(remoteVersionCode = 2, lastNotifiedVersionCode = 2))
        assertTrue(AppUpdateChecker.shouldNotifyForVersion(remoteVersionCode = 3, lastNotifiedVersionCode = 2))

        assertTrue(AppUpdateChecker.shouldShowDialogForVersion(2, lastDismissedVersionCode = 0, forceManual = false))
        assertFalse(AppUpdateChecker.shouldShowDialogForVersion(2, lastDismissedVersionCode = 2, forceManual = false))
        assertTrue(AppUpdateChecker.shouldShowDialogForVersion(2, lastDismissedVersionCode = 2, forceManual = true))
    }

    @Test
    fun verifiesSelfUpdaterSha256AndRejectsTamperedFiles() {
        val tempFile = File(System.getProperty("java.io.tmpdir"), "turnedoff_sha_test_${System.nanoTime()}.apk")
        try {
            tempFile.writeText("turnedoff-v1.3.0-verified-payload")
            val expected = AppSelfUpdater.computeFileSha256(tempFile)
            assertEquals(64, expected.length)
            assertTrue(AppSelfUpdater.verifySha256(tempFile, expected))
            assertTrue(AppSelfUpdater.verifySha256(tempFile, expected.uppercase()))
            assertFalse(AppSelfUpdater.verifySha256(tempFile, "0".repeat(64)))
            assertFalse(AppSelfUpdater.verifySha256(tempFile, "too-short"))
        } finally {
            tempFile.delete()
        }
    }
}
