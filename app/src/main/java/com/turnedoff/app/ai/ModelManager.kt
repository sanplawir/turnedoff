package com.turnedoff.app.ai

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.turnedoff.app.data.InstalledModel
import com.turnedoff.app.data.ModelCatalogItem
import com.turnedoff.app.security.UrlSecurityValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class ModelManager(private val context: Context) {

    private val modelsDir: File = File(context.applicationContext.filesDir, "models").apply {
        mkdirs()
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    val catalog: List<ModelCatalogItem> = listOf(
        ModelCatalogItem(
            id = "qwen25-0.5b",
            name = "Qwen 2.5 0.5B (Compact)",
            tier = "Compact",
            sizeLabel = "~520 MB",
            ramRequired = "4 GB+ RAM",
            description = "Ultra-fast LiteRT model for quick offline summaries and older devices.",
            downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            fileName = "Qwen2.5-0.5B-Instruct_q8.task"
        ),
        ModelCatalogItem(
            id = "qwen25-1.5b",
            name = "Qwen 2.5 1.5B (Recommended)",
            tier = "Recommended",
            sizeLabel = "~1.5 GB",
            ramRequired = "6 GB+ RAM",
            description = "Recommended for deep understanding, multi-turn JARVIS reasoning, coding, and nuanced offline answers.",
            downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            fileName = "Qwen2.5-1.5B-Instruct_q8.task"
        )
    )

    fun listInstalledModels(): List<InstalledModel> {
        val files = modelsDir.listFiles { file ->
            file.isFile && (file.name.endsWith(".task", true) || file.name.endsWith(".bin", true))
        } ?: return emptyList()

        return files.map { file ->
            InstalledModel(
                name = file.nameWithoutExtension.replace('_', ' '),
                filePath = file.absolutePath,
                sizeBytes = file.length(),
                addedAt = file.lastModified()
            )
        }.sortedByDescending { it.addedAt }
    }

    fun totalModelsSizeBytes(): Long = listInstalledModels().sumOf { it.sizeBytes }

    fun deleteModel(filePath: String): Boolean {
        val target = File(filePath)
        // Security check: only allow deleting inside our app's models directory
        if (!target.canonicalPath.startsWith(modelsDir.canonicalPath)) return false
        return target.exists() && target.delete()
    }

    suspend fun downloadCatalogModel(
        item: ModelCatalogItem,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): Result<InstalledModel> = withContext(Dispatchers.IO) {
        val validation = UrlSecurityValidator.validateHttpsUrl(item.downloadUrl)
        if (!validation.isValid || validation.normalizedUrl == null) {
            return@withContext Result.failure(IllegalArgumentException(validation.error ?: "Invalid model URL"))
        }

        val tempFile = File(modelsDir, "${item.fileName}.part")
        val finalFile = File(modelsDir, item.fileName)
        try {
            val request = Request.Builder()
                .url(validation.normalizedUrl)
                .header("User-Agent", "turnedoff-android/1.0")
                .build()

            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Download failed (HTTP ${response.code})"))
                }
                val body = response.body ?: return@withContext Result.failure(IllegalStateException("Empty response body"))
                val totalBytes = body.contentLength()
                var downloaded = 0L

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var lastEmit = 0L
                        while (true) {
                            if (!isActive) throw CancellationException("Download cancelled")
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 150L || downloaded == totalBytes) {
                                onProgress(downloaded, totalBytes)
                                lastEmit = now
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }

            Result.success(
                InstalledModel(
                    name = item.name,
                    filePath = finalFile.absolutePath,
                    sizeBytes = finalFile.length(),
                    addedAt = finalFile.lastModified()
                )
            )
        } catch (ce: CancellationException) {
            tempFile.delete()
            throw ce
        } catch (t: Throwable) {
            tempFile.delete()
            Result.failure(t)
        }
    }

    suspend fun importLocalModel(
        uri: Uri,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit
    ): Result<InstalledModel> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var fileName = "local_model_${System.currentTimeMillis()}.task"
        var totalSize = -1L

        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) {
                    val raw = c.getString(nameIdx)
                    if (!raw.isNullOrBlank()) {
                        fileName = raw.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    }
                }
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                    totalSize = c.getLong(sizeIdx)
                }
            }
        }

        if (!fileName.endsWith(".task", true) && !fileName.endsWith(".bin", true)) {
            return@withContext Result.failure(
                IllegalArgumentException("Please select a MediaPipe/LiteRT .task or .bin model file.")
            )
        }

        val target = File(modelsDir, fileName)
        val tempFile = File(modelsDir, "$fileName.part")
        try {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    var lastEmit = 0L
                    while (true) {
                        if (!isActive) throw CancellationException("Import cancelled")
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 150L) {
                            onProgress(copied, totalSize)
                            lastEmit = now
                        }
                    }
                    output.flush()
                }
            } ?: return@withContext Result.failure(IllegalStateException("Unable to read selected file."))

            if (target.exists()) target.delete()
            if (!tempFile.renameTo(target)) {
                tempFile.copyTo(target, overwrite = true)
                tempFile.delete()
            }

            Result.success(
                InstalledModel(
                    name = target.nameWithoutExtension.replace('_', ' '),
                    filePath = target.absolutePath,
                    sizeBytes = target.length(),
                    addedAt = target.lastModified()
                )
            )
        } catch (ce: CancellationException) {
            tempFile.delete()
            throw ce
        } catch (t: Throwable) {
            tempFile.delete()
            Result.failure(t)
        }
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "0 B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
            return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
        }
    }
}
