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
        private const val TAG = "PhononModelManager"
        const val BUNDLED_VARIANT_ID = "phonon_13m_en_q8"
        private const val ASSET_ROOT = "phonon_13m_en"
        private const val ASSET_VERSION = "phonon_13m_en_q8_v1_42voices"
    }

    private val installLock = Any()
    private val modelsRoot = File(context.filesDir, "phonon_models").apply { mkdirs() }
    private val legacyKokoroRoot = File(context.filesDir, "kokoro_models")

    /**
     * Ensures the bundled Phonon 31M Q4_K model, manifest, and all 42 English voice embeddings
     * are extracted from APK assets into app-owned internal storage once per asset version.
     * Embeddings are stored in `voice_bank/` and loaded lazily on demand so startup stays fast.
     */
    fun ensureBundledModelInstalled(): Result<File> = synchronized(installLock) {
        val targetDir = getModelDir(BUNDLED_VARIANT_ID)
        val versionFile = File(targetDir, ".asset_version")
        val voiceBankDir = File(targetDir, "voice_bank")

        if (versionFile.exists() && versionFile.readText().trim() == ASSET_VERSION &&
            isModelInstalled(BUNDLED_VARIANT_ID) &&
            File(targetDir, "voices_manifest.json").exists() &&
            (voiceBankDir.listFiles()?.count { it.name.endsWith(".safetensors") } ?: 0) >= 42
        ) {
            return Result.success(targetDir)
        }

        val stagingDir = File(modelsRoot, "${BUNDLED_VARIANT_ID}_bundled_staging")
        return try {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            File(stagingDir, "voice_bank").mkdirs()

            val requiredBytes = 42L * 1024 * 1024
            val avail = getAvailableStorageBytes()
            if (avail < requiredBytes) {
                return Result.failure(IllegalStateException("Insufficient storage to unpack bundled voice engine (${avail / (1024 * 1024)} MB free, need 42 MB)"))
            }

            val coreFiles = listOf(
                "config.json",
                "tokenizer.json",
                "model.q8.gguf",
                "default-voice.safetensors",
                "voices_manifest.json"
            )
            for (relPath in coreFiles) {
                val outFile = File(stagingDir, relPath)
                outFile.parentFile?.mkdirs()
                context.assets.open("$ASSET_ROOT/$relPath").use { input ->
                    FileOutputStream(outFile).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
            }

            val voiceAssets = context.assets.list("$ASSET_ROOT/voices")
                ?.filter { it.endsWith(".safetensors") }
                ?: emptyList()
            for (voiceFile in voiceAssets) {
                val outFile = File(stagingDir, "voice_bank/$voiceFile")
                context.assets.open("$ASSET_ROOT/voices/$voiceFile").use { input ->
                    FileOutputStream(outFile).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
            }

            File(stagingDir, ".asset_version").writeText(ASSET_VERSION)

            targetDir.mkdirs()
            // Remove legacy eager voices/ dir from v2 so ptts_new only loads default-voice at startup
            File(targetDir, "voices").deleteRecursively()
            voiceBankDir.mkdirs()
            for (relPath in coreFiles + ".asset_version") {
                File(stagingDir, relPath).copyTo(File(targetDir, relPath), overwrite = true)
            }
            for (voiceFile in voiceAssets) {
                File(stagingDir, "voice_bank/$voiceFile").copyTo(File(voiceBankDir, voiceFile), overwrite = true)
            }
            stagingDir.deleteRecursively()

            // Clean up legacy 31M model directory after 13.3M staging succeeds
            File(modelsRoot, "phonon_31m_en_q4k").deleteRecursively()
            Log.i(TAG, "Bundled Phonon 13.3M Q8 + ${voiceAssets.size} English voices unpacked to ${targetDir.absolutePath}")
            Result.success(targetDir)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unpack bundled Phonon model: ${e.message}", e)
            stagingDir.deleteRecursively()
            Result.failure(e)
        }
    }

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

        val hasConfig = File(modelDir, "config.json").let { it.exists() && it.length() > 50L }
        val hasTokenizer = File(modelDir, "tokenizer.json").let { it.exists() && it.length() > 500L }
        val hasVoice = File(modelDir, "default-voice.safetensors").let { it.exists() && it.length() > 500L } ||
                File(modelDir, "voices").let { it.exists() && it.isDirectory && (it.listFiles()?.isNotEmpty() == true) }

        val hasWeights = when (variantId) {
            "phonon_13m_en_q8" -> File(modelDir, "model.q8.gguf").let { it.exists() && it.length() > 15_000_000L }
            "phonon_31m_en_q4k" -> File(modelDir, "model.q4k.gguf").let { it.exists() && it.length() > 40_000_000L }
            "phonon_31m_en_q8" -> File(modelDir, "model.q8.gguf").let { it.exists() && it.length() > 50_000_000L }
            else -> File(modelDir, "model.q4k.gguf").exists() ||
                    File(modelDir, "model.q8.gguf").exists() ||
                    File(modelDir, "model.safetensors").exists()
        }

        return hasConfig && hasTokenizer && hasVoice && hasWeights
    }

    fun getInstalledModels(): List<KokoroModelVariant> {
        // Prioritize Q4_K primary model over Q8_0
        return KokoroModelCatalog.ALL_VARIANTS
            .filter { isModelInstalled(it.id) }
            .sortedBy { if (it.precision == "Q4_K") 0 else 1 }
    }

    fun getAvailableStorageBytes(): Long {
        val stat = StatFs(context.filesDir.absolutePath)
        return stat.availableBlocksLong * stat.blockSizeLong
    }

    /**
     * Safely removes obsolete Kokoro ONNX models, voices.bin, lexicons, and incomplete staging
     * directories once Phonon is installed and active. Does NOT touch documents, Room DB, or prefs.
     * Returns total bytes recovered.
     */
    suspend fun cleanObsoleteKokoroModels(): Long = withContext(Dispatchers.IO) {
        var recoveredBytes = 0L
        if (legacyKokoroRoot.exists()) {
            recoveredBytes += calculateDirSize(legacyKokoroRoot)
            val deleted = legacyKokoroRoot.deleteRecursively()
            Log.i(TAG, "Cleaned obsolete Kokoro models at ${legacyKokoroRoot.absolutePath}: deleted=$deleted, recovered=${recoveredBytes / (1024 * 1024)} MB")
        }
        // Also clean any leftover Kokoro staging folders if any exist
        context.filesDir.listFiles()?.forEach { file ->
            if (file.isDirectory && file.name.startsWith("kokoro_") && file.name != "phonon_models") {
                recoveredBytes += calculateDirSize(file)
                file.deleteRecursively()
            }
        }
        recoveredBytes
    }

    fun getObsoleteKokoroSizeBytes(): Long {
        return if (legacyKokoroRoot.exists()) calculateDirSize(legacyKokoroRoot) else 0L
    }

    private fun calculateDirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        return dir.listFiles()?.sumOf { calculateDirSize(it) } ?: 0L
    }

    suspend fun downloadModel(variantId: String): Result<File> = withContext(Dispatchers.IO) {
        val variant = KokoroModelCatalog.getVariant(variantId)
        val finalTargetDir = getModelDir(variantId)
        val stagingDir = File(modelsRoot, "${variantId}_staging").apply { mkdirs() }

        isCancelled = false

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

                val existingInFinal = File(finalTargetDir, fileEntry.relativePath)
                if (existingInFinal.exists() && existingInFinal.length() >= fileEntry.expectedSizeBytes) {
                    existingInFinal.copyTo(destFile, overwrite = true)
                    totalBytesDownloaded += destFile.length()
                    continue
                }

                if (destFile.exists() && destFile.length() >= fileEntry.expectedSizeBytes && fileEntry.expectedSizeBytes > 10_000L) {
                    totalBytesDownloaded += destFile.length()
                    continue
                }

                val tempFile = File(stagingDir, "${fileEntry.relativePath}.tmp")
                _downloadProgress.value = ModelDownloadProgress(
                    modelId = variantId,
                    currentFileName = fileEntry.relativePath,
                    bytesDownloaded = totalBytesDownloaded,
                    totalBytes = totalExpectedBytes,
                    progressPercent = if (totalExpectedBytes > 0) ((totalBytesDownloaded * 100) / totalExpectedBytes).toInt().coerceIn(0, 99) else 0
                )

                downloadFileWithProgress(
                    urlStr = fileEntry.downloadUrl,
                    tempFile = tempFile,
                    destFile = destFile,
                    minExpectedSize = fileEntry.expectedSizeBytes,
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

            // Verify all required files exist and meet minimum valid size before atomic commit
            for (fileEntry in variant.files) {
                val downloadedFile = File(stagingDir, fileEntry.relativePath)
                if (!downloadedFile.exists() || downloadedFile.length() < fileEntry.expectedSizeBytes) {
                    throw IllegalStateException("Downloaded file ${fileEntry.relativePath} is incomplete (${downloadedFile.length()} bytes, min expected ${fileEntry.expectedSizeBytes})")
                }
            }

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

            Log.i(TAG, "Phonon model $variantId successfully installed into ${finalTargetDir.absolutePath}")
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
        minExpectedSize: Long,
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

            val existingBytes = if (tempFile.exists()) tempFile.length() else 0L
            val isResuming = existingBytes > 100_000L && existingBytes < minExpectedSize
            if (isResuming) {
                connection.setRequestProperty("Range", "bytes=$existingBytes-")
            }

            connection.connect()

            val responseCode = connection.responseCode
            if (responseCode in listOf(HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, 307, 308)) {
                val newUrl = connection.getHeaderField("Location")
                if (!newUrl.isNullOrBlank()) {
                    connection.disconnect()
                    return downloadFileWithProgress(newUrl, tempFile, destFile, minExpectedSize, onProgress, redirectCount + 1)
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
