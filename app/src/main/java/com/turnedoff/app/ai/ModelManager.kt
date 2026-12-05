package com.turnedoff.app.ai

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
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

    /**
     * Automatically discovers on-device MediaPipe/LiteRT models across:
     * 1. App internal managed models directory (filesDir/models)
     * 2. App-specific external directories (getExternalFilesDir)
     * 3. Readable shared/public folders (Downloads, Documents, /sdcard/Models, /sdcard/turnedoff, /data/local/tmp/llm)
     * 4. MediaStore.Downloads (API 29+)
     */
    fun listInstalledModels(): List<InstalledModel> {
        val searchDirs = mutableListOf<Pair<File, String>>()
        searchDirs += modelsDir to "App Storage"

        runCatching { context.getExternalFilesDir("models") }.getOrNull()?.let {
            searchDirs += it to "App External Storage"
        }
        runCatching { context.getExternalFilesDir(null) }.getOrNull()?.let {
            searchDirs += it to "App External Storage"
        }

        // Shared/public device locations (only scanned if readable)
        runCatching {
            @Suppress("DEPRECATION")
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }.getOrNull()?.let { searchDirs += it to "Downloads" }

        runCatching {
            @Suppress("DEPRECATION")
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        }.getOrNull()?.let { searchDirs += it to "Documents" }

        searchDirs += File("/sdcard/Models") to "Device Models"
        searchDirs += File("/sdcard/turnedoff") to "Device turnedoff"
        searchDirs += File("/data/local/tmp/llm") to "Device LLM Temp"

        val filesystemModels = scanDirectoriesForModels(searchDirs, managedRoot = modelsDir)
        val mediaStoreModels = queryMediaStoreDownloads()
        return deduplicateModels(filesystemModels + mediaStoreModels)
    }

    private fun queryMediaStoreDownloads(): List<InstalledModel> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val found = mutableListOf<InstalledModel>()
        runCatching {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED,
                MediaStore.Downloads.DATA
            )
            val selection =
                "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? OR ${MediaStore.Downloads.DISPLAY_NAME} LIKE ? OR ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
            val selectionArgs = arrayOf("%.task", "%.bin", "%.litertlm")

            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Downloads._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.Downloads.DATE_MODIFIED)
                val dataIdx = cursor.getColumnIndex(MediaStore.Downloads.DATA)

                while (cursor.moveToNext()) {
                    val displayName = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else continue
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    if (!isValidModelFileNameAndSize(displayName, size, isManagedDir = false)) continue

                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                    val modifiedMs = if (modIdx >= 0) cursor.getLong(modIdx) * 1000L else System.currentTimeMillis()
                    val directPath = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                    val directFile = directPath?.takeIf { it.isNotBlank() }?.let { File(it) }
                    val canReadDirectly = directFile != null && directFile.exists() && directFile.isFile && directFile.canRead()

                    found += InstalledModel(
                        name = prettyModelName(displayName),
                        filePath = if (canReadDirectly) directFile!!.absolutePath else "content://$displayName",
                        sizeBytes = size,
                        addedAt = modifiedMs,
                        isManaged = false,
                        sourceLabel = if (canReadDirectly) "Detected in Downloads" else "Detected in Downloads (Tap Activate)",
                        contentUri = if (canReadDirectly) null else uri.toString()
                    )
                }
            }
        }
        return found
    }

    /**
     * Scoped-Storage-safe folder scanner via OpenDocumentTree (SAF).
     * Returns all matching .task / .bin / .litertlm document URIs found inside the user-selected folder.
     */
    suspend fun scanDocumentTreeAndImport(
        treeUri: Uri,
        onProgress: (bytesCopied: Long, totalBytes: Long, statusText: String) -> Unit
    ): Result<List<InstalledModel>> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return@withContext Result.failure(IllegalArgumentException("Unable to open selected folder."))

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        val candidates = mutableListOf<Triple<Uri, String, Long>>()

        runCatching {
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE
            )
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val docId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else continue
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    if (isValidModelFileNameAndSize(name, size, isManagedDir = false)) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        candidates += Triple(docUri, name, size)
                    }
                }
            }
        }.onFailure {
            return@withContext Result.failure(it)
        }

        if (candidates.isEmpty()) {
            return@withContext Result.success(emptyList())
        }

        val imported = mutableListOf<InstalledModel>()
        val existingManaged = scanDirectoriesForModels(listOf(modelsDir to "App Storage"), managedRoot = modelsDir)
        for ((docUri, displayName, size) in candidates) {
            if (!isActive) throw CancellationException("Folder scan cancelled")
            // Skip if already imported with same filename and size
            val sanitizedName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val alreadyInApp = existingManaged.firstOrNull {
                File(it.filePath).name.equals(sanitizedName, ignoreCase = true) && it.sizeBytes == size
            }
            if (alreadyInApp != null) {
                imported += alreadyInApp
                continue
            }
            val result = importLocalModel(docUri) { copied, total ->
                onProgress(
                    copied,
                    if (total > 0L) total else size,
                    "Importing $displayName (${formatBytes(copied)})..."
                )
            }
            result.getOrNull()?.let { imported += it }
        }
        Result.success(imported)
    }

    fun totalModelsSizeBytes(): Long = listInstalledModels().sumOf { it.sizeBytes }

    fun deleteModel(filePath: String): Boolean {
        val target = File(filePath)
        // Security check: only allow deleting inside our app's managed models directory
        val managedCanonical = runCatching { modelsDir.canonicalPath }.getOrNull() ?: return false
        val targetCanonical = runCatching { target.canonicalPath }.getOrNull() ?: return false
        if (!targetCanonical.startsWith(managedCanonical + File.separator)) return false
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
                .header("User-Agent", "turnedoff-android/1.3")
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
                    addedAt = finalFile.lastModified(),
                    isManaged = true,
                    sourceLabel = "App Storage"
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

        if (!hasSupportedModelExtension(fileName)) {
            return@withContext Result.failure(
                IllegalArgumentException("Please select a MediaPipe/LiteRT .task, .bin, or .litertlm model file.")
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
                    name = prettyModelName(target.name),
                    filePath = target.absolutePath,
                    sizeBytes = target.length(),
                    addedAt = target.lastModified(),
                    isManaged = true,
                    sourceLabel = "App Storage"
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
        const val MIN_EXTERNAL_TASK_BYTES = 10L * 1024L * 1024L   // 10 MB
        const val MIN_EXTERNAL_BIN_BYTES = 50L * 1024L * 1024L    // 50 MB (avoids random small .bin files)

        fun hasSupportedModelExtension(fileName: String): Boolean {
            val lower = fileName.lowercase()
            return lower.endsWith(".task") || lower.endsWith(".bin") || lower.endsWith(".litertlm")
        }

        fun isValidModelFileNameAndSize(fileName: String, sizeBytes: Long, isManagedDir: Boolean): Boolean {
            if (!hasSupportedModelExtension(fileName)) return false
            if (isManagedDir) return sizeBytes > 0L
            val lower = fileName.lowercase()
            return when {
                lower.endsWith(".bin") -> sizeBytes >= MIN_EXTERNAL_BIN_BYTES
                else -> sizeBytes >= MIN_EXTERNAL_TASK_BYTES
            }
        }

        fun prettyModelName(fileName: String): String {
            val base = fileName.substringBeforeLast('.')
            val lower = base.lowercase()
            return when {
                lower.contains("qwen2.5-1.5b") || lower.contains("qwen25-1.5b") -> "Qwen 2.5 1.5B (Detected)"
                lower.contains("qwen2.5-0.5b") || lower.contains("qwen25-0.5b") -> "Qwen 2.5 0.5B (Detected)"
                else -> base.replace('_', ' ')
            }
        }

        fun scanDirectoriesForModels(
            directories: List<Pair<File, String>>,
            managedRoot: File
        ): List<InstalledModel> {
            val managedCanonical = runCatching { managedRoot.canonicalPath }.getOrDefault(managedRoot.absolutePath)
            val discovered = mutableListOf<InstalledModel>()
            val visitedDirs = HashSet<String>()

            fun scanDir(dir: File, label: String, depth: Int) {
                if (depth > 2) return
                val canonical = runCatching { dir.canonicalPath }.getOrNull() ?: return
                if (!visitedDirs.add(canonical)) return
                if (!dir.exists() || !dir.isDirectory || !dir.canRead()) return

                val isManaged = canonical == managedCanonical || canonical.startsWith(managedCanonical + File.separator)
                val children = runCatching { dir.listFiles() }.getOrNull() ?: return
                for (child in children) {
                    if (child.isFile && child.canRead()) {
                        val size = child.length()
                        if (isValidModelFileNameAndSize(child.name, size, isManagedDir = isManaged)) {
                            discovered += InstalledModel(
                                name = if (isManaged) child.nameWithoutExtension.replace('_', ' ') else prettyModelName(child.name),
                                filePath = child.absolutePath,
                                sizeBytes = size,
                                addedAt = child.lastModified(),
                                isManaged = isManaged,
                                sourceLabel = if (isManaged) "App Storage" else "Detected in $label"
                            )
                        }
                    } else if (child.isDirectory && depth < 2 && !child.name.startsWith(".")) {
                        // Only recurse into plausible model subfolders in shared storage
                        val lowerDir = child.name.lowercase()
                        if (isManaged || lowerDir.contains("model") || lowerDir.contains("llm") ||
                            lowerDir.contains("ai") || lowerDir.contains("turnedoff") || lowerDir.contains("jarvis")
                        ) {
                            scanDir(child, label, depth + 1)
                        }
                    }
                }
            }

            directories.forEach { (dir, label) -> scanDir(dir, label, 0) }
            return deduplicateModels(discovered)
        }

        fun deduplicateModels(models: List<InstalledModel>): List<InstalledModel> {
            // Prefer managed models first, then direct filesystem readable models, then MediaStore URI models
            val prioritized = models.sortedWith(
                compareByDescending<InstalledModel> { it.isManaged }
                    .thenByDescending { it.contentUri == null }
                    .thenByDescending { it.sizeBytes }
                    .thenByDescending { it.addedAt }
            )
            val seenPaths = HashSet<String>()
            val seenNameAndSize = HashSet<String>()
            val result = mutableListOf<InstalledModel>()

            for (model in prioritized) {
                val canonicalKey = if (model.contentUri == null) {
                    runCatching { File(model.filePath).canonicalPath }.getOrDefault(model.filePath)
                } else {
                    model.contentUri
                }
                val fileNameKey = "${File(model.filePath).name.lowercase()}|${model.sizeBytes}"
                if (seenPaths.add(canonicalKey) && seenNameAndSize.add(fileNameKey)) {
                    result += model
                }
            }
            return result
        }

        fun matchesCatalogItem(installed: InstalledModel, item: ModelCatalogItem): Boolean {
            val fileName = File(installed.filePath).name.lowercase()
            if (fileName == item.fileName.lowercase()) return true
            val combined = "$fileName ${installed.name.lowercase()}"
            return when (item.id) {
                "qwen25-0.5b" -> combined.contains("qwen2.5-0.5b") || combined.contains("qwen25-0.5b")
                "qwen25-1.5b" -> combined.contains("qwen2.5-1.5b") || combined.contains("qwen25-1.5b")
                else -> false
            }
        }

        fun pickBestModelForAutoActivation(models: List<InstalledModel>): InstalledModel? {
            return models
                .filter { it.contentUri == null }
                .sortedWith(
                    compareByDescending<InstalledModel> { it.filePath.endsWith(".task", ignoreCase = true) }
                        .thenByDescending { it.sizeBytes }
                        .thenByDescending { it.isManaged }
                )
                .firstOrNull()
        }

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
