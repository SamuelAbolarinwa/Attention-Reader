package com.kokoro.reader

import android.app.Application
import android.util.Log
import com.kokoro.reader.audio.AudioPlayerEngine
import com.kokoro.reader.audio.AudioProgressiveQueue
import com.kokoro.reader.audio.BackgroundAudioManager
import com.kokoro.reader.audio.BackgroundSoundMode
import com.kokoro.reader.audio.NarrationCoordinator
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.db.AppDatabase
import com.kokoro.reader.data.preferences.ReaderPreferences
import com.kokoro.reader.data.repository.DocumentRepository
import com.kokoro.reader.tts.EngineMetadata
import com.kokoro.reader.tts.KokoroEngine
import com.kokoro.reader.tts.KokoroModelManager
import com.kokoro.reader.tts.PhononBackend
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

    lateinit var ttsEngine: KokoroEngine
        private set

    lateinit var playerEngine: AudioPlayerEngine
        private set

    lateinit var backgroundAudioManager: BackgroundAudioManager
        private set

    lateinit var narrationCoordinator: NarrationCoordinator
        private set

    lateinit var progressiveQueue: AudioProgressiveQueue
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        com.kokoro.reader.document.PdfExtractor.init(this)
        com.kokoro.reader.data.model.KokoroVoice.loadCatalog(this)

        database = AppDatabase.getInstance(this)
        preferences = ReaderPreferences(this)
        cacheManager = AudioCacheManager(this, database)
        documentRepository = DocumentRepository(
            context = this,
            database = database,
            defaultVoiceIdProvider = { preferences.settingsFlow.first().defaultVoiceId }
        )
        modelManager = KokoroModelManager(this)
        ttsEngine = PhononBackend(this)
        playerEngine = AudioPlayerEngine(this)
        backgroundAudioManager = BackgroundAudioManager(this)
        narrationCoordinator = NarrationCoordinator(this, ttsEngine, cacheManager, playerEngine, documentRepository, preferences, backgroundAudioManager)
        progressiveQueue = AudioProgressiveQueue(this, ttsEngine, cacheManager, playerEngine)

        // Hydrate persisted sleep-timer & background sound defaults without blocking startup
        appScope.launch(Dispatchers.IO) {
            try {
                val s = preferences.settingsFlow.first()
                narrationCoordinator.sleepTimer.fadeOutEnabled = s.sleepFadeOutEnabled
                narrationCoordinator.sleepTimer.allowScreenSleepOnExpire = s.sleepAllowScreenSleep
                narrationCoordinator.setNarrationVolume(s.narrationVolume)
                narrationCoordinator.setBackgroundVolume(s.backgroundVolume)
                narrationCoordinator.setBackgroundSound(
                    BackgroundSoundMode.fromId(s.backgroundSoundMode),
                    s.backgroundLocalUri
                )
            } catch (_: Exception) {}
        }

        // Warm up model early if already installed
        appScope.launch {
            ensureTtsInitialized()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            documentRepository.trimMemoryCache()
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

            val unpackResult = modelManager.ensureBundledModelInstalled()
            if (unpackResult.isFailure) {
                Log.e(LOGCAT_TAG, "ensureTtsInitialized: Failed to unpack bundled Phonon model", unpackResult.exceptionOrNull())
                return false
            }

            val modelDir = unpackResult.getOrThrow()
            val threads = runBlocking(Dispatchers.IO) {
                preferences.settingsFlow.first().inferenceThreads
            }
            Log.i(LOGCAT_TAG, "ensureTtsInitialized: Loading bundled ${EngineMetadata.MODEL_NAME} ${EngineMetadata.MODEL_PRECISION} from ${modelDir.absolutePath} with $threads threads...")

            val result = ttsEngine.initialize(modelDir, threads)
            return if (result.isSuccess) {
                Log.i(LOGCAT_TAG, "ensureTtsInitialized: ${EngineMetadata.MODEL_NAME} initialized and ready for streaming synthesis!")
                appScope.launch(Dispatchers.IO) {
                    val recovered = modelManager.cleanObsoleteKokoroModels()
                    if (recovered > 0L) {
                        Log.i(LOGCAT_TAG, "Recovered ${recovered / (1024 * 1024)} MB by removing obsolete Kokoro models.")
                    }
                }
                true
            } else {
                Log.e(LOGCAT_TAG, "ensureTtsInitialized: Engine initialization failed", result.exceptionOrNull())
                false
            }
        }
    }
}
