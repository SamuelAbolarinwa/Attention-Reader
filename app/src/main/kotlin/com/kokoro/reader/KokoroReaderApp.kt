package com.kokoro.reader

import android.app.Application
import com.kokoro.reader.audio.AudioPlayerEngine
import com.kokoro.reader.audio.AudioProgressiveQueue
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.db.AppDatabase
import com.kokoro.reader.data.preferences.ReaderPreferences
import com.kokoro.reader.data.repository.DocumentRepository
import com.kokoro.reader.tts.KokoroModelCatalog
import com.kokoro.reader.tts.KokoroModelManager
import com.kokoro.reader.tts.KokoroSherpaBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class KokoroReaderApp : Application() {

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
        progressiveQueue = AudioProgressiveQueue(this, ttsEngine, cacheManager, playerEngine)

        // Warm up model early if already installed
        appScope.launch {
            val installed = modelManager.getInstalledModels()
            if (installed.isNotEmpty()) {
                val modelVariant = installed.first()
                val threads = preferences.settingsFlow.first().inferenceThreads
                ttsEngine.initialize(modelManager.getModelDir(modelVariant.id), threads)
            }
        }
    }
}

