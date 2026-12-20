package com.kokoro.reader.data.cache

import android.content.Context
import com.kokoro.reader.data.db.AppDatabase
import com.kokoro.reader.data.db.CachedAudioEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

class AudioCacheManager(
    private val context: Context,
    private val database: AppDatabase
) {
    private val cacheDir = File(context.cacheDir, "audio_cache").apply { mkdirs() }
    private val voicePreviewDir = File(context.cacheDir, "voice_previews").apply { mkdirs() }

    @Volatile
    private var currentlyPlayingKey: String? = null

    fun setCurrentlyPlayingKey(key: String?) {
        currentlyPlayingKey = key
    }

    fun generateCacheKey(
        documentId: String,
        segmentIndex: Int,
        text: String,
        voiceId: String,
        modelVersion: String = "phonon31m_q4k_v3"
    ): String {
        val hash = hashText(text)
        return "${documentId}_${segmentIndex}_${hash}_${voiceId}_${modelVersion}"
    }

    suspend fun getCachedAudio(
        documentId: String,
        segmentIndex: Int,
        text: String,
        voiceId: String,
        modelVersion: String = "kokoro_v1"
    ): CachedAudioEntity? = withContext(Dispatchers.IO) {
        val key = generateCacheKey(documentId, segmentIndex, text, voiceId, modelVersion)
        val cached = database.cachedAudioDao().getCachedAudio(key)
        if (cached != null) {
            val file = File(cached.audioFilePath)
            if (file.exists() && file.length() > 0) {
                database.cachedAudioDao().touchCachedAudio(key, System.currentTimeMillis())
                return@withContext cached
            } else {
                database.cachedAudioDao().deleteByKey(key)
            }
        }
        null
    }

    suspend fun putCachedAudio(
        documentId: String,
        segmentIndex: Int,
        text: String,
        voiceId: String,
        pcmBytes: ByteArray,
        durationMs: Long,
        timingsJson: String? = null,
        maxCacheSizeBytes: Long = 250L * 1024 * 1024,
        modelVersion: String = "kokoro_v1"
    ): CachedAudioEntity = withContext(Dispatchers.IO) {
        val key = generateCacheKey(documentId, segmentIndex, text, voiceId, modelVersion)
        val audioFile = File(cacheDir, "$key.pcm")

        // Write safely to temp file first then atomically rename
        val tempFile = File(cacheDir, "$key.tmp")
        tempFile.writeBytes(pcmBytes)
        tempFile.renameTo(audioFile)

        val entity = CachedAudioEntity(
            key,
            documentId,
            segmentIndex,
            hashText(text),
            voiceId,
            audioFile.absolutePath,
            durationMs,
            timingsJson,
            audioFile.length(),
            System.currentTimeMillis(),
            System.currentTimeMillis()
        )

        database.cachedAudioDao().insertCachedAudio(entity)

        // Perform LRU eviction if cache exceeds limit
        pruneLruIfNeeded(maxCacheSizeBytes)

        entity
    }

    private suspend fun pruneLruIfNeeded(maxCacheSizeBytes: Long) {
        val totalSize = database.cachedAudioDao().getTotalCacheSizeBytes() ?: 0L
        if (totalSize > maxCacheSizeBytes) {
            var currentSize = totalSize
            val lruEntries = database.cachedAudioDao().getAllLruOrdered()

            for (entry in lruEntries) {
                if (currentSize <= maxCacheSizeBytes) break
                // Never evict audio that is currently actively playing
                if (entry.cacheKey == currentlyPlayingKey) continue

                val file = File(entry.audioFilePath)
                if (file.exists()) {
                    val len = file.length()
                    file.delete()
                    currentSize -= len
                }
                database.cachedAudioDao().deleteByKey(entry.cacheKey)
            }
        }
    }

    suspend fun getCacheSizeFormatted(): String = withContext(Dispatchers.IO) {
        val bytes = database.cachedAudioDao().getTotalCacheSizeBytes() ?: 0L
        val mb = bytes.toDouble() / (1024 * 1024)
        String.format("%.1f MB", mb)
    }

    suspend fun clearCacheForDocument(documentId: String) = withContext(Dispatchers.IO) {
        val files = cacheDir.listFiles { _, name -> name.startsWith(documentId) }
        files?.forEach { it.delete() }
        database.cachedAudioDao().deleteByDocumentId(documentId)
    }

    suspend fun getPreviewCacheSizeFormatted(): String = withContext(Dispatchers.IO) {
        val bytes = voicePreviewDir.listFiles()?.sumOf { it.length() } ?: 0L
        String.format("%.1f MB", bytes.toDouble() / (1024 * 1024))
    }

    suspend fun clearPreviewCache() = withContext(Dispatchers.IO) {
        voicePreviewDir.listFiles()?.forEach { it.delete() }
    }

    suspend fun clearDocumentCache() = withContext(Dispatchers.IO) {
        cacheDir.listFiles()?.forEach { it.delete() }
        database.cachedAudioDao().clearAll()
    }

    suspend fun clearAllCache() = withContext(Dispatchers.IO) {
        clearDocumentCache()
        clearPreviewCache()
    }

    private fun previewFileName(voiceId: String): String {
        val sampleHash = hashText(com.kokoro.reader.data.model.KokoroVoice.PREVIEW_SAMPLE_TEXT)
        return "preview_${voiceId}_${sampleHash}_phonon31m_q4k.pcm"
    }

    suspend fun getCachedVoicePreview(voiceId: String): ByteArray? = withContext(Dispatchers.IO) {
        val file = File(voicePreviewDir, previewFileName(voiceId))
        if (file.exists() && file.length() > 0) {
            file.setLastModified(System.currentTimeMillis())
            file.readBytes()
        } else {
            null
        }
    }

    suspend fun putCachedVoicePreview(voiceId: String, pcmBytes: ByteArray) = withContext(Dispatchers.IO) {
        val file = File(voicePreviewDir, previewFileName(voiceId))
        val tmp = File(voicePreviewDir, "${previewFileName(voiceId)}.tmp")
        tmp.writeBytes(pcmBytes)
        tmp.renameTo(file)
        // Bounded LRU eviction for voice previews (max 20 cached samples)
        val allPreviews = voicePreviewDir.listFiles { _, name -> name.endsWith(".pcm") }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()
        if (allPreviews.size > 20) {
            allPreviews.take(allPreviews.size - 20).forEach { it.delete() }
        }
    }

    private fun hashText(text: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }.take(12)
    }
}

