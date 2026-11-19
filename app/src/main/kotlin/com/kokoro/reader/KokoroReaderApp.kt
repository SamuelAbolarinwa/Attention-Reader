package com.kokoro.reader

import android.app.Application
import android.util.Log
import com.kokoro.reader.audio.AudioPlayerEngine
import com.kokoro.reader.audio.AudioProgressiveQueue
import com.kokoro.reader.audio.NarrationCoordinator
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.db.AppDatabase
import com.kokoro.reader.data.preferences.ReaderPreferences
import com.kokoro.reader.data.repository.DocumentRepository
import com.kokoro.reader.tts.KokoroModelManager
import com.kokoro.reader.tts.KokoroSherpaBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class KokoroReaderApp : Application() {

    companion object {
        private const val TAG = "KokoroReaderApp"
        private const val LOGCAT_TAG = "KokoroTTS"
    }

    lateinit var database: AppDatabase
        private set

    lateinit var preferences: ReaderPreferences
        private set

    lateinit var cacheManager: AudioCacheManager
        private set

    lateinit var documentRepository: DocumentRepository
        private set

    lateinit var modelManager: KokoroModelManager
        private set

    lateinit var ttsEngine: KokoroSherpaBackend
        private set

    lateinit var playerEngine: AudioPlayerEngine
        private set

    lateinit var narrationCoordinator: NarrationCoordinator
        private set

    lateinit var progressiveQueue: AudioProgressiveQueue
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()

        database = AppDatabase.getInstance(this)
        preferences = ReaderPreferences(this)
        cacheManager = AudioCacheManager(this, database)
        documentRepository = DocumentRepository(this, database)
        modelManager = KokoroModelManager(this)
        ttsEngine = KokoroSherpaBackend(this)
        playerEngine = AudioPlayerEngine(this)
        narrationCoordinator = NarrationCoordinator(this, ttsEngine, cacheManager, playerEngine, documentRepository, preferences)
        progressiveQueue = AudioProgressiveQueue(this, ttsEngine, cacheManager, playerEngine)

        // Warm up model early if already installed
        appScope.launch {
            ensureTtsInitialized()
        }
    }

    /**
     * Ensures the Kokoro TTS engine is initialized using the first available installed model.
     * Can be invoked from ViewModels, background synthesis queue, or immediately after a model download.
     */
    fun ensureTtsInitialized(): Boolean {
        if (ttsEngine.isInitialized()) return true
        synchronized(this) {
            if (ttsEngine.isInitialized()) return true

            val installed = modelManager.getInstalledModels()
            if (installed.isEmpty()) {
                Log.w(LOGCAT_TAG, "ensureTtsInitialized: No installed Kokoro models found.")
                return false
            }

            val modelVariant = installed.first()
            val threads = runBlocking(Dispatchers.IO) {
                preferences.settingsFlow.first().inferenceThreads
            }
            val modelDir = modelManager.getModelDir(modelVariant.id)
            Log.i(LOGCAT_TAG, "ensureTtsInitialized: Loading model '${modelVariant.name}' from ${modelDir.absolutePath} with $threads threads...")

            val result = ttsEngine.initialize(modelDir, threads)
            return if (result.isSuccess) {
                Log.i(LOGCAT_TAG, "ensureTtsInitialized: Engine initialized and ready for speech synthesis!")
                true
            } else {
                Log.e(LOGCAT_TAG, "ensureTtsInitialized: Engine initialization failed", result.exceptionOrNull())
                false
            }
        }
    }
}
