package com.kokoro.reader.tts

import android.content.Context
import android.os.StatFs
import android.util.Log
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

    companion object {
        private const val TAG = "KokoroModelManager"
    }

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
        if (!modelDir.exists() || !modelDir.isDirectory) return false

        val hasOnnx = (File(modelDir, "model.int8.onnx").exists() && File(modelDir, "model.int8.onnx").length() > 10_000_000L) ||
                (File(modelDir, "model.onnx").exists() && File(modelDir, "model.onnx").length() > 10_000_000L)
        val hasVoices = File(modelDir, "voices.bin").exists() && File(modelDir, "voices.bin").length() > 1_000_000L
        val hasTokens = File(modelDir, "tokens.txt").exists() && File(modelDir, "tokens.txt").length() > 100L

        return hasOnnx && hasVoices && hasTokens
    }

    fun getInstalledModels(): List<KokoroModelVariant> {
        // Return installed models; prioritize INT8 fast model if installed
        return KokoroModelCatalog.ALL_VARIANTS
            .filter { isModelInstalled(it.id) }
            .sortedBy { if (it.precision == "INT8") 0 else 1 }
    }

    fun getAvailableStorageBytes(): Long {
        val stat = StatFs(context.filesDir.absolutePath)
        return stat.availableBlocksLong * stat.blockSizeLong
    }

    suspend fun downloadModel(variantId: String): Result<File> = withContext(Dispatchers.IO) {
        val variant = KokoroModelCatalog.getVariant(variantId)
        val finalTargetDir = getModelDir(variantId)
        // Use a staging directory for atomic installation so existing working models are never corrupted
        val stagingDir = File(modelsRoot, "${variantId}_staging").apply { mkdirs() }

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

                val destFile = File(stagingDir, fileEntry.relativePath)
                destFile.parentFile?.mkdirs()

                // If already downloaded in final dir or staging, reuse
                val existingInFinal = File(finalTargetDir, fileEntry.relativePath)
                if (existingInFinal.exists() && existingInFinal.length() >= fileEntry.expectedSizeBytes * 0.95) {
                    existingInFinal.copyTo(destFile, overwrite = true)
                    totalBytesDownloaded += destFile.length()
                    continue
                }

                if (destFile.exists() && destFile.length() >= fileEntry.expectedSizeBytes * 0.95) {
                    totalBytesDownloaded += destFile.length()
                    continue
                }

                val tempFile = File(stagingDir, "${fileEntry.relativePath}.tmp")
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
                    expectedSize = fileEntry.expectedSizeBytes,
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

            // Verify all required files exist and are valid before committing to final targetDir
            for (fileEntry in variant.files) {
                val downloadedFile = File(stagingDir, fileEntry.relativePath)
                if (!downloadedFile.exists() || downloadedFile.length() < fileEntry.expectedSizeBytes * 0.90) {
                    throw IllegalStateException("Downloaded file ${fileEntry.relativePath} is incomplete (${downloadedFile.length()} vs expected ${fileEntry.expectedSizeBytes})")
                }
            }

            // Atomic commit: move staging directory files into final target directory
            finalTargetDir.mkdirs()
            stagingDir.listFiles()?.forEach { file ->
                file.copyRecursively(File(finalTargetDir, file.name), overwrite = true)
            }
            stagingDir.deleteRecursively()

            _downloadProgress.value = ModelDownloadProgress(
                modelId = variantId,
                bytesDownloaded = totalExpectedBytes,
                totalBytes = totalExpectedBytes,
                progressPercent = 100,
                isComplete = true
            )

            Log.i(TAG, "Model $variantId successfully installed into ${finalTargetDir.absolutePath}")
            Result.success(finalTargetDir)
        } catch (e: Exception) {
            Log.e(TAG, "Download failed for model $variantId: ${e.message}", e)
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
        expectedSize: Long,
        onProgress: (Long) -> Unit,
        redirectCount: Int = 0
    ) {
        if (redirectCount > 6) {
            throw IllegalStateException("Too many redirects while downloading $urlStr")
        }

        var connection: HttpURLConnection? = null
        try {
            val url = URL(urlStr)
            connection = url.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 30000
            connection.readTimeout = 60000

            // Check if we can resume partial download
            val existingBytes = if (tempFile.exists()) tempFile.length() else 0L
            val isResuming = existingBytes > 0 && existingBytes < expectedSize
            if (isResuming) {
                connection.setRequestProperty("Range", "bytes=$existingBytes-")
            }

            connection.connect()

            val responseCode = connection.responseCode
            // Follow redirects manually if needed
            if (responseCode in listOf(HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, 307, 308)) {
                val newUrl = connection.getHeaderField("Location")
                if (!newUrl.isNullOrBlank()) {
                    connection.disconnect()
                    return downloadFileWithProgress(newUrl, tempFile, destFile, expectedSize, onProgress, redirectCount + 1)
                }
            }

            val isPartial = (responseCode == HttpURLConnection.HTTP_PARTIAL)
            if (responseCode !in 200..299 && !isPartial) {
                throw IllegalStateException("HTTP server returned error code $responseCode for $urlStr")
            }

            val append = isPartial && isResuming
            var totalFileBytes = if (append) existingBytes else 0L

            connection.inputStream.use { input ->
                FileOutputStream(tempFile, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var bytesRead: Int
                    var lastUpdate = System.currentTimeMillis()

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        totalFileBytes += bytesRead
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 150) {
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
            try {
                connection?.disconnect()
            } catch (_: Exception) {}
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
