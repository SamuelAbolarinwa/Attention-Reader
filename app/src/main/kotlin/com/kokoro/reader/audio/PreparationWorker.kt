package com.kokoro.reader.audio

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.data.model.KokoroVoice
import kotlinx.coroutines.flow.Flow

/**
 * Persistent, checkpointed background preparation worker for:
 * 1. Document reconstruction pre-indexing ("Prepare document")
 * 2. Bounded offline narration pre-synthesis (5 / 15 / 30 min) into AudioCacheManager
 */
class PreparationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "PreparationWorker"
        const val KEY_DOC_ID = "doc_id"
        const val KEY_VOICE_ID = "voice_id"
        const val KEY_MINUTES = "minutes"
        const val KEY_START_SEG = "start_seg"
        const val KEY_PROGRESS_PCT = "progress_pct"
        const val KEY_STATUS = "status"

        private fun workName(docId: String) = "prep_$docId"

        fun enqueueNarrationPrep(
            context: Context,
            documentId: String,
            voiceId: String,
            startSegment: Int,
            minutes: Int
        ) {
            val req = OneTimeWorkRequestBuilder<PreparationWorker>()
                .setInputData(
                    workDataOf(
                        KEY_DOC_ID to documentId,
                        KEY_VOICE_ID to voiceId,
                        KEY_START_SEG to startSegment,
                        KEY_MINUTES to minutes
                    )
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                workName(documentId),
                ExistingWorkPolicy.REPLACE,
                req
            )
        }

        fun cancel(context: Context, documentId: String) {
            WorkManager.getInstance(context).cancelUniqueWork(workName(documentId))
        }

        fun observeWork(context: Context, documentId: String): Flow<List<WorkInfo>> =
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(workName(documentId))
    }

    override suspend fun doWork(): Result {
        val docId = inputData.getString(KEY_DOC_ID) ?: return Result.failure()
        val voiceId = inputData.getString(KEY_VOICE_ID) ?: KokoroVoice.DEFAULT_VOICE_ID
        val startSeg = inputData.getInt(KEY_START_SEG, 0)
        val minutes = inputData.getInt(KEY_MINUTES, 15).coerceIn(1, 60)

        val app = applicationContext as? KokoroReaderApp ?: return Result.failure()
        setProgress(workDataOf(KEY_PROGRESS_PCT to 2, KEY_STATUS to "Loading document…"))

        val segments = app.documentRepository.loadDocumentSegments(docId)
        if (segments.isEmpty()) return Result.failure()

        if (minutes <= 0) {
            setProgress(workDataOf(KEY_PROGRESS_PCT to 100, KEY_STATUS to "Document prepared"))
            return Result.success()
        }

        if (!app.ensureTtsInitialized()) {
            return Result.retry()
        }

        val voice = KokoroVoice.findById(voiceId)
        val targetMs = minutes * 60_000L
        var accumulatedMs = 0L
        var idx = startSeg.coerceIn(0, segments.lastIndex)

        while (idx < segments.size && accumulatedMs < targetMs && !isStopped) {
            // Never starve active live narration on PhononBackend's single-thread lock
            while (!isStopped && app.narrationCoordinator.isActivelyPlayingOrBuffering()) {
                kotlinx.coroutines.delay(500)
            }
            if (isStopped) break

            val seg = segments[idx]
            val speechText = seg.normalizedText.ifBlank { seg.text }
            if (speechText.isNotBlank()) {
                val existing = app.cacheManager.getCachedAudio(docId, idx, speechText, voice.id)
                if (existing != null) {
                    accumulatedMs += existing.durationMs
                } else {
                    val res = app.ttsEngine.generate(speechText, voice, 1.0f, seg.wordTokens)
                    val audio = res.getOrNull()
                    if (audio != null && audio.samples.isNotEmpty()) {
                        app.cacheManager.putCachedAudio(
                            documentId = docId,
                            segmentIndex = idx,
                            text = speechText,
                            voiceId = voice.id,
                            pcmBytes = audio.pcm16Bytes,
                            durationMs = audio.durationMs
                        )
                        accumulatedMs += audio.durationMs
                    } else {
                        Log.w(TAG, "Prep skipped segment $idx due to synthesis error")
                    }
                }
            }
            val pct = ((accumulatedMs.toFloat() / targetMs.toFloat()) * 100f).toInt().coerceIn(5, 99)
            setProgress(
                workDataOf(
                    KEY_PROGRESS_PCT to pct,
                    KEY_STATUS to "Prepared ${accumulatedMs / 60_000} / $minutes min"
                )
            )
            idx++
        }

        return if (isStopped) Result.failure() else Result.success(
            Data.Builder()
                .putInt(KEY_PROGRESS_PCT, 100)
                .putString(KEY_STATUS, "Preparation complete")
                .build()
        )
    }
}
