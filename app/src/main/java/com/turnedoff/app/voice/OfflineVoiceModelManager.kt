package com.turnedoff.app.voice

import android.content.Context
import com.turnedoff.app.security.UrlSecurityValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

enum class OfflineVoiceTier(
    val id: String,
    val title: String,
    val folderName: String,
    val downloadUrl: String,
    val sizeLabel: String,
    val description: String
) {
    HD(
        id = "hd",
        title = "HD Accuracy English Pack (~125 MB)",
        folderName = "vosk-model-en-us-0.22-lgraph",
        downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22-lgraph.zip",
        sizeLabel = "~125 MB",
        description = "Recommended: Dynamic large-graph US English neural model (7.82% WER) for much higher real-time transcription & command accuracy offline."
    ),
    COMPACT(
        id = "compact",
        title = "Compact English Pack (~41 MB)",
        folderName = "vosk-model-small-en-us-0.15",
        downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
        sizeLabel = "~41 MB",
        description = "Lightweight US English pack for tight storage; fast offline wake word and basic dictation."
    )
}

/**
 * Manages 100% offline Vosk English speech recognition models stored privately inside filesDir.
 * Supports both Compact (~41 MB) and HD Accuracy (~125 MB lgraph) packs with automatic HD preference.
 */
class OfflineVoiceModelManager(context: Context) {

    private val voiceRootDir: File = File(context.applicationContext.filesDir, "voice_models").apply {
        mkdirs()
    }

    private fun dirForTier(tier: OfflineVoiceTier): File = File(voiceRootDir, tier.folderName)

    private fun isTierValid(tier: OfflineVoiceTier): Boolean {
        val dir = dirForTier(tier)
        if (!dir.exists() || !dir.isDirectory) return false
        return File(dir, "am").exists() && File(dir, "conf").exists()
    }

    fun getInstalledTier(): OfflineVoiceTier? {
        if (isTierValid(OfflineVoiceTier.HD)) return OfflineVoiceTier.HD
        if (isTierValid(OfflineVoiceTier.COMPACT)) return OfflineVoiceTier.COMPACT
        return null
    }

    fun isVoiceModelInstalled(): Boolean = getInstalledTier() != null

    fun getVoiceModelPath(): String? {
        val tier = getInstalledTier() ?: return null
        return dirForTier(tier).absolutePath
    }

    fun getInstalledSizeBytes(): Long {
        if (!voiceRootDir.exists()) return 0L
        return voiceRootDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun deleteVoiceModel(): Boolean {
        if (!voiceRootDir.exists()) return false
        return voiceRootDir.listFiles()?.all { it.deleteRecursively() } ?: true
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun downloadAndInstallVoiceModel(
        tier: OfflineVoiceTier = OfflineVoiceTier.HD,
        onProgress: (phase: String, progress: Float, detail: String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val urlCheck = UrlSecurityValidator.validateHttpsUrl(tier.downloadUrl)
        if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
            return@withContext Result.failure(IllegalArgumentException(urlCheck.error ?: "Invalid voice model URL"))
        }

        val targetDir = dirForTier(tier)
        val zipFile = File(voiceRootDir, "${tier.folderName}.zip.part")
        val extractTempDir = File(voiceRootDir, "${tier.folderName}_extract_tmp")
        try {
            extractTempDir.deleteRecursively()
            extractTempDir.mkdirs()

            val request = Request.Builder()
                .url(urlCheck.normalizedUrl)
                .header("User-Agent", "turnedoff-jarvis/1.6")
                .build()

            downloadClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Voice pack download failed (HTTP ${resp.code})"))
                }
                val redirectCheck = UrlSecurityValidator.validateHttpsUrl(resp.request.url.toString())
                if (!redirectCheck.isValid) {
                    return@withContext Result.failure(SecurityException("Blocked insecure redirect during voice pack download"))
                }
                val body = resp.body ?: return@withContext Result.failure(IllegalStateException("Empty voice pack body"))
                val totalBytes = body.contentLength()
                var downloaded = 0L

                body.byteStream().use { input ->
                    FileOutputStream(zipFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var lastEmit = 0L
                        while (true) {
                            if (!isActive) throw CancellationException("Voice pack download cancelled")
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 150L || downloaded == totalBytes) {
                                val pct = if (totalBytes > 0L) (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                                val mbDone = String.format(java.util.Locale.US, "%.1f MB", downloaded / (1024.0 * 1024.0))
                                val mbTotal = if (totalBytes > 0L) String.format(java.util.Locale.US, "%.1f MB", totalBytes / (1024.0 * 1024.0)) else tier.sizeLabel
                                onProgress("Downloading", pct * 0.85f, "Downloading ${tier.title}: $mbDone / $mbTotal")
                                lastEmit = now
                            }
                        }
                        output.flush()
                    }
                }
            }

            onProgress("Extracting", 0.90f, "Unpacking offline speech engine...")
            unzipSafely(zipFile, extractTempDir)
            zipFile.delete()

            val extractedRoot = findModelRoot(extractTempDir)
                ?: return@withContext Result.failure(IllegalStateException("Voice pack archive structure invalid."))

            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!extractedRoot.renameTo(targetDir)) {
                extractedRoot.copyRecursively(targetDir, overwrite = true)
            }
            extractTempDir.deleteRecursively()

            if (!isTierValid(tier)) {
                return@withContext Result.failure(IllegalStateException("Voice pack verification failed after extraction."))
            }

            onProgress("Ready", 1f, "${tier.title} installed!")
            Result.success(targetDir.absolutePath)
        } catch (ce: CancellationException) {
            zipFile.delete()
            extractTempDir.deleteRecursively()
            throw ce
        } catch (t: Throwable) {
            zipFile.delete()
            extractTempDir.deleteRecursively()
            Result.failure(t)
        }
    }

    private fun findModelRoot(dir: File): File? {
        if (File(dir, "am").exists() && File(dir, "conf").exists()) return dir
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory && File(child, "am").exists() && File(child, "conf").exists()) {
                return child
            }
        }
        return null
    }

    companion object {
        const val MODEL_FOLDER_NAME = "vosk-model-small-en-us-0.15"
        const val MODEL_DOWNLOAD_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        const val MODEL_SIZE_LABEL = "~41 MB"

        /**
         * Zip-Slip hardened extraction (prevents path traversal outside destination directory).
         */
        internal fun unzipSafely(zipFile: File, destDir: File) {
            val canonicalDest = destDir.canonicalPath + File.separator
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val outFile = File(destDir, entry.name)
                    val canonicalOut = outFile.canonicalPath
                    if (!canonicalOut.startsWith(canonicalDest)) {
                        throw SecurityException("Blocked unsafe zip entry path: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val read = zis.read(buffer)
                                if (read == -1) break
                                fos.write(buffer, 0, read)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
        }
    }
}
