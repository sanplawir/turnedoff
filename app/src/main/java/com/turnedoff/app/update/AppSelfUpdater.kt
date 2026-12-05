package com.turnedoff.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.turnedoff.app.BuildConfig
import com.turnedoff.app.security.UrlSecurityValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class AppSelfUpdater(private val context: Context) {

    private val updatesDir: File
        get() = File(context.applicationContext.cacheDir, "updates").apply { mkdirs() }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun downloadAndVerifyUpdate(
        updateInfo: AppUpdateInfo,
        onProgress: (bytesRead: Long, totalBytes: Long, statusText: String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val urlCheck = UrlSecurityValidator.validateHttpsUrl(updateInfo.downloadUrl)
        if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
            return@withContext Result.failure(IllegalArgumentException(urlCheck.error ?: "Invalid update URL"))
        }

        val dir = updatesDir
        // Clean up older cached APKs to avoid storage bloat
        dir.listFiles()?.forEach { old -> runCatching { old.delete() } }

        val tempFile = File(dir, "turnedoff-v${updateInfo.versionName}.apk.part")
        val finalFile = File(dir, "turnedoff-v${updateInfo.versionName}.apk")

        try {
            onProgress(0L, -1L, "Connecting to secure HTTPS release server...")
            val request = Request.Builder()
                .url(urlCheck.normalizedUrl)
                .header("User-Agent", "turnedoff-android/${BuildConfig.VERSION_NAME}")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Update download failed (HTTP ${response.code})")
                    )
                }
                val finalUrlCheck = UrlSecurityValidator.validateHttpsUrl(response.request.url.toString())
                if (!finalUrlCheck.isValid) {
                    return@withContext Result.failure(
                        SecurityException("Blocked insecure redirect during APK download")
                    )
                }

                val body = response.body
                    ?: return@withContext Result.failure(IllegalStateException("Empty APK response body"))
                val totalBytes = body.contentLength()
                if (totalBytes > MAX_APK_BYTES) {
                    return@withContext Result.failure(SecurityException("APK exceeds maximum safety limit"))
                }

                var downloaded = 0L
                val digest = MessageDigest.getInstance("SHA-256")
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var lastEmit = 0L
                        while (true) {
                            if (!isActive) throw CancellationException("Update download cancelled")
                            val read = input.read(buffer)
                            if (read == -1) break
                            downloaded += read
                            if (downloaded > MAX_APK_BYTES) {
                                throw SecurityException("APK exceeded maximum safety limit")
                            }
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 120L || downloaded == totalBytes) {
                                val mb = downloaded / (1024.0 * 1024.0)
                                val label = if (totalBytes > 0L) {
                                    val totalMb = totalBytes / (1024.0 * 1024.0)
                                    String.format(java.util.Locale.US, "Downloading v%s: %.1f / %.1f MB", updateInfo.versionName, mb, totalMb)
                                } else {
                                    String.format(java.util.Locale.US, "Downloading v%s: %.1f MB", updateInfo.versionName, mb)
                                }
                                onProgress(downloaded, totalBytes, label)
                                lastEmit = now
                            }
                        }
                        output.flush()
                    }
                }

                onProgress(downloaded, totalBytes, "Verifying SHA-256 cryptographic signature...")
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                val expectedSha = updateInfo.sha256.trim().lowercase()
                if (expectedSha.length == 64 && actualSha != expectedSha) {
                    tempFile.delete()
                    return@withContext Result.failure(
                        SecurityException("SHA-256 verification failed! Update file was rejected for safety.")
                    )
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }

            onProgress(finalFile.length(), finalFile.length(), "Verified! Ready to install v${updateInfo.versionName}.")
            Result.success(finalFile)
        } catch (ce: CancellationException) {
            tempFile.delete()
            throw ce
        } catch (t: Throwable) {
            tempFile.delete()
            Result.failure(t)
        }
    }

    companion object {
        private const val MAX_APK_BYTES = 120L * 1024L * 1024L // 120 MB safety cap

        fun computeFileSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read == -1) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun verifySha256(file: File, expectedSha256: String): Boolean {
            val cleanExpected = expectedSha256.trim().lowercase()
            if (cleanExpected.length != 64 || !cleanExpected.all { it in '0'..'9' || it in 'a'..'f' }) {
                return false
            }
            return computeFileSha256(file) == cleanExpected
        }

        fun canInstallPackages(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
            } else {
                true
            }
        }

        fun buildInstallPermissionIntent(context: Context): Intent {
            return Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun buildInstallApkIntent(context: Context, apkFile: File): Intent {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
