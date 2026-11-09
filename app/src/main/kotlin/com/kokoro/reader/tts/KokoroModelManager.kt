package com.kokoro.reader.tts

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class KokoroModelManager(private val context: Context) {

    private val modelsRoot = File(context.filesDir, "kokoro_models").apply { mkdirs() }

    private val _downloadProgress = MutableStateFlow<ModelDownloadProgress?>(null)
    val downloadProgress: StateFlow<ModelDownloadProgress?> = _downloadProgress.asStateFlow()

    @Volatile
    private var isCancelled = false

    fun getModelDir(variantId: String): File {
        return File(modelsRoot, variantId)
    }

    fun isModelInstalled(variantId: String): Boolean {
        val modelDir = getModelDir(variantId)
        val variant = KokoroModelCatalog.getVariant(variantId)

        if (!modelDir.exists() || !modelDir.isDirectory) return false

        // Check required files
        val requiredFiles = listOf("model.onnx", "voices.bin", "tokens.txt")
        for (f in requiredFiles) {
            val file = File(modelDir, f)
            if (!file.exists() || file.length() < 100) return false
        }
        return true
    }

    fun getInstalledModels(): List<KokoroModelVariant> {
        return KokoroModelCatalog.ALL_VARIANTS.filter { isModelInstalled(it.id) }
    }

    fun getAvailableStorageBytes(): Long {
        val stat = StatFs(context.filesDir.absolutePath)
        return stat.availableBlocksLong * stat.blockSizeLong
    }

    suspend fun downloadModel(variantId: String): Result<File> = withContext(Dispatchers.IO) {
        val variant = KokoroModelCatalog.getVariant(variantId)
        val targetDir = getModelDir(variantId).apply { mkdirs() }

        isCancelled = false

        // Storage check: ensure at least (modelSize + 100MB) free
        val requiredBytes = variant.downloadSizeBytes + 100L * 1024 * 1024
        val availableBytes = getAvailableStorageBytes()
        if (availableBytes < requiredBytes) {
            val err = "Insufficient storage space. Required: ${requiredBytes / (1024 * 1024)}MB, Available: ${availableBytes / (1024 * 1024)}MB"
            _downloadProgress.value = ModelDownloadProgress(
                modelId = variantId,
                errorMessage = err
            )
            return@withContext Result.failure(IllegalStateException(err))
        }

        var totalBytesDownloaded = 0L
        val totalExpectedBytes = variant.downloadSizeBytes

        try {
            for (fileEntry in variant.files) {
                if (isCancelled) {
                    return@withContext Result.failure(InterruptedException("Download was cancelled by user."))
                }

                val destFile = File(targetDir, fileEntry.relativePath)
                destFile.parentFile?.mkdirs()

                // If file is already completely downloaded, reuse it
                if (destFile.exists() && destFile.length() >= fileEntry.expectedSizeBytes * 0.95) {
                    totalBytesDownloaded += destFile.length()
                    continue
                }

                val tempFile = File(targetDir, "${fileEntry.relativePath}.tmp")
                _downloadProgress.value = ModelDownloadProgress(
                    modelId = variantId,
                    currentFileName = fileEntry.relativePath,
                    bytesDownloaded = totalBytesDownloaded,
                    totalBytes = totalExpectedBytes,
                    progressPercent = if (totalExpectedBytes > 0) ((totalBytesDownloaded * 100) / totalExpectedBytes).toInt() else 0
                )

                downloadFileWithProgress(
                    urlStr = fileEntry.downloadUrl,
                    tempFile = tempFile,
                    destFile = destFile,
                    onProgress = { bytesInFile ->
                        if (isCancelled) throw InterruptedException("Download cancelled.")
                        val currentTotal = totalBytesDownloaded + bytesInFile
                        val percent = if (totalExpectedBytes > 0) ((currentTotal * 100) / totalExpectedBytes).toInt().coerceIn(0, 99) else 0
                        _downloadProgress.value = ModelDownloadProgress(
                            modelId = variantId,
                            currentFileName = fileEntry.relativePath,
                            bytesDownloaded = currentTotal,
                            totalBytes = totalExpectedBytes,
                            progressPercent = percent
                        )
                    }
                )

                totalBytesDownloaded += destFile.length()
            }

            _downloadProgress.value = ModelDownloadProgress(
                modelId = variantId,
                bytesDownloaded = totalExpectedBytes,
                totalBytes = totalExpectedBytes,
                progressPercent = 100,
                isComplete = true
            )

            Result.success(targetDir)
        } catch (e: Exception) {
            _downloadProgress.value = ModelDownloadProgress(
                modelId = variantId,
                errorMessage = e.localizedMessage ?: "Download failed"
            )
            Result.failure(e)
        }
    }

    private fun downloadFileWithProgress(
        urlStr: String,
        tempFile: File,
        destFile: File,
        onProgress: (Long) -> Unit
    ) {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(urlStr)
            connection = url.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 30000
            connection.readTimeout = 30000
            connection.connect()

            val responseCode = connection.responseCode
            // Handle redirects explicitly if needed
            if (responseCode == HttpURLConnection.HTTP_MOVED_PERM ||
                responseCode == HttpURLConnection.HTTP_MOVED_TEMP ||
                responseCode == 307 || responseCode == 308) {
                val newUrl = connection.getHeaderField("Location")
                return downloadFileWithProgress(newUrl, tempFile, destFile, onProgress)
            }

            if (responseCode !in 200..299) {
                throw IllegalStateException("HTTP server returned error code $responseCode for $urlStr")
            }

            connection.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var bytesRead: Int
                    var totalFileBytes = 0L
                    var lastUpdate = System.currentTimeMillis()

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        totalFileBytes += bytesRead
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 200) {
                            onProgress(totalFileBytes)
                            lastUpdate = now
                        }
                    }
                }
            }

            // Atomic rename from temp file to destination
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
        } finally {
            connection?.disconnect()
        }
    }

    fun cancelDownload() {
        isCancelled = true
    }

    suspend fun deleteModel(variantId: String): Boolean = withContext(Dispatchers.IO) {
        val dir = getModelDir(variantId)
        if (dir.exists()) {
            dir.deleteRecursively()
        } else {
            true
        }
    }
}

