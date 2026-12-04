package com.turnedoff.app.update

import com.turnedoff.app.BuildConfig
import com.turnedoff.app.security.UrlSecurityValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val releaseNotes: String,
    val downloadUrl: String,
    val siteUrl: String,
    val sha256: String
)

class AppUpdateChecker(
    private val manifestUrl: String = DEFAULT_MANIFEST_URL
) {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun checkForUpdate(
        currentVersionCode: Int = BuildConfig.VERSION_CODE
    ): Result<AppUpdateInfo?> = withContext(Dispatchers.IO) {
        val urlCheck = UrlSecurityValidator.validateHttpsUrl(manifestUrl)
        if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
            return@withContext Result.failure(IllegalArgumentException(urlCheck.error ?: "Invalid manifest URL"))
        }

        try {
            val request = Request.Builder()
                .url(urlCheck.normalizedUrl)
                .header("User-Agent", "turnedoff-android/${BuildConfig.VERSION_NAME}")
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Update check HTTP ${response.code}"))
                }
                val redirectCheck = UrlSecurityValidator.validateHttpsUrl(response.request.url.toString())
                if (!redirectCheck.isValid) {
                    return@withContext Result.failure(SecurityException("Blocked insecure redirect during update check"))
                }

                val body = response.body ?: return@withContext Result.failure(IllegalStateException("Empty update manifest"))
                val out = ByteArrayOutputStream()
                body.byteStream().use { input ->
                    val buf = ByteArray(4096)
                    var total = 0
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > MAX_MANIFEST_BYTES) break
                        out.write(buf, 0, read)
                    }
                }
                val info = parseManifest(out.toString("UTF-8"))
                    ?: return@withContext Result.failure(IllegalStateException("Invalid update manifest format"))

                val available = if (isUpdateAvailable(info, currentVersionCode)) info else null
                Result.success(available)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    companion object {
        const val DEFAULT_MANIFEST_URL = "https://sanplawir.github.io/turnedoff/version.json"
        const val DEFAULT_SITE_URL = "https://sanplawir.github.io/turnedoff/"
        private const val MAX_MANIFEST_BYTES = 64 * 1024

        fun parseManifest(jsonText: String): AppUpdateInfo? {
            if (jsonText.isBlank()) return null
            return try {
                val obj = JSONObject(jsonText)
                val versionCode = obj.optInt("versionCode", -1)
                val versionName = obj.optString("versionName", "").trim()
                val releaseNotes = obj.optString("releaseNotes", "").trim()
                val rawDownloadUrl = obj.optString("downloadUrl", "").trim()
                val rawSiteUrl = obj.optString("siteUrl", DEFAULT_SITE_URL).trim()
                val sha256 = obj.optString("sha256", "").trim()

                if (versionCode <= 0 || versionName.isBlank()) return null

                val downloadValid = UrlSecurityValidator.validateHttpsUrl(rawDownloadUrl)
                val siteValid = UrlSecurityValidator.validateHttpsUrl(rawSiteUrl)
                if (!downloadValid.isValid || downloadValid.normalizedUrl == null) return null
                if (!siteValid.isValid || siteValid.normalizedUrl == null) return null

                AppUpdateInfo(
                    versionCode = versionCode,
                    versionName = versionName,
                    releaseNotes = releaseNotes.ifBlank { "Bug fixes, performance improvements, and security updates." },
                    downloadUrl = downloadValid.normalizedUrl,
                    siteUrl = siteValid.normalizedUrl,
                    sha256 = sha256
                )
            } catch (_: Exception) {
                null
            }
        }

        fun isUpdateAvailable(remote: AppUpdateInfo, currentVersionCode: Int): Boolean {
            return remote.versionCode > currentVersionCode
        }

        fun shouldNotifyForVersion(remoteVersionCode: Int, lastNotifiedVersionCode: Int): Boolean {
            return remoteVersionCode > lastNotifiedVersionCode
        }

        fun shouldShowDialogForVersion(
            remoteVersionCode: Int,
            lastDismissedVersionCode: Int,
            forceManual: Boolean
        ): Boolean {
            return forceManual || remoteVersionCode > lastDismissedVersionCode
        }
    }
}
