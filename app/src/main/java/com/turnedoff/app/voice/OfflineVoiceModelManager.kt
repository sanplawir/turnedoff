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

/**
 * Manages the proven, mobile-optimized 100% offline Vosk English speech model (~41 MB zip)
 * stored privately inside app filesDir. Automatically purges any desktop-class lgraph model
 * from earlier builds to prevent Android native OOM crashes and CPU lag.
 */
class OfflineVoiceModelManager(context: Context) {

    private val voiceRootDir: File = File(context.applicationContext.filesDir, "voice_models").apply {
        mkdirs()
    }
    private val modelDir: File = File(voiceRootDir, MODEL_FOLDER_NAME)

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * Removes any desktop-sized lgraph model or broken partial zip from previous versions
     * so mobile devices never hit native OOM crashes on startup.
     */
    fun purgeHeavyIncompatibleModels() {
        runCatching {
            val heavyDir = File(voiceRootDir, LEGACY_HEAVY_MODEL_FOLDER)
            if (heavyDir.exists()) heavyDir.deleteRecursively()
            voiceRootDir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part") || f.name.endsWith("_extract_tmp")) {
                    f.deleteRecursively()
                }
            }
        }
    }

    fun isVoiceModelInstalled(): Boolean {
        if (!modelDir.exists() || !modelDir.isDirectory) return false
        val amDir = File(modelDir, "am")
        val confDir = File(modelDir, "conf")
        return amDir.exists() && confDir.exists()
    }

    fun getVoiceModelPath(): String? = if (isVoiceModelInstalled()) modelDir.absolutePath else null

    fun getInstalledSizeBytes(): Long {
        if (!modelDir.exists()) return 0L
        return modelDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun deleteVoiceModel(): Boolean {
        if (!voiceRootDir.exists()) return false
        return voiceRootDir.listFiles()?.all { it.deleteRecursively() } ?: true
    }

    suspend fun downloadAndInstallVoiceModel(
        onProgress: (phase: String, progress: Float, detail: String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val urlCheck = UrlSecurityValidator.validateHttpsUrl(MODEL_DOWNLOAD_URL)
        if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
            return@withContext Result.failure(IllegalArgumentException(urlCheck.error ?: "Invalid voice model URL"))
        }

        val zipFile = File(voiceRootDir, "$MODEL_FOLDER_NAME.zip.part")
        val extractTempDir = File(voiceRootDir, "${MODEL_FOLDER_NAME}_extract_tmp")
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
                                val mbTotal = if (totalBytes > 0L) String.format(java.util.Locale.US, "%.1f MB", totalBytes / (1024.0 * 1024.0)) else MODEL_SIZE_LABEL
                                onProgress("Downloading", pct * 0.85f, "Downloading offline voice pack: $mbDone / $mbTotal")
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

            if (modelDir.exists()) modelDir.deleteRecursively()
            if (!extractedRoot.renameTo(modelDir)) {
                extractedRoot.copyRecursively(modelDir, overwrite = true)
            }
            extractTempDir.deleteRecursively()
            purgeHeavyIncompatibleModels()

            if (!isVoiceModelInstalled()) {
                return@withContext Result.failure(IllegalStateException("Voice pack verification failed after extraction."))
            }

            onProgress("Ready", 1f, "100% Offline Voice Pack installed!")
            Result.success(modelDir.absolutePath)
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
        const val LEGACY_HEAVY_MODEL_FOLDER = "vosk-model-en-us-0.22-lgraph"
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
