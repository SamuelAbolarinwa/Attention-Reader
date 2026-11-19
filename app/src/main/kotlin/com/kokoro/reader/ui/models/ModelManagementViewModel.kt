package com.kokoro.reader.ui.models

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.tts.KokoroModelCatalog
import com.kokoro.reader.tts.KokoroModelManager
import com.kokoro.reader.tts.KokoroModelVariant
import com.kokoro.reader.tts.ModelDownloadProgress
import com.kokoro.reader.util.SingleFlightExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ModelManagementUiState(
    val availableModels: List<KokoroModelVariant> = KokoroModelCatalog.ALL_VARIANTS,
    val installedModelIds: Set<String> = emptySet(),
    val availableStorageFormatted: String = "",
    val isTestingAudio: Boolean = false,
    val testAudioMessage: String? = null,
    val error: String? = null
)

class ModelManagementViewModel(
    private val app: KokoroReaderApp
) : ViewModel() {

    private val modelManager: KokoroModelManager = app.modelManager
    private val singleFlight = SingleFlightExecutor()

    private val _uiState = MutableStateFlow(ModelManagementUiState())
    val uiState: StateFlow<ModelManagementUiState> = _uiState.asStateFlow()

    val downloadProgress: StateFlow<ModelDownloadProgress?> = modelManager.downloadProgress

    init {
        refreshStatus()
    }

    fun refreshStatus() {
        val installed = modelManager.getInstalledModels().map { it.id }.toSet()
        val availBytes = modelManager.getAvailableStorageBytes()
        val availGb = availBytes.toDouble() / (1024 * 1024 * 1024)

        _uiState.value = _uiState.value.copy(
            installedModelIds = installed,
            availableStorageFormatted = String.format("%.2f GB", availGb)
        )
    }

    fun downloadModel(variantId: String) {
        viewModelScope.launch {
            singleFlight.executeGuarded("download_$variantId") {
                val result = modelManager.downloadModel(variantId)
                refreshStatus()
                result.onSuccess {
                    app.ensureTtsInitialized()
                }
                result.onFailure {
                    _uiState.value = _uiState.value.copy(error = it.localizedMessage ?: "Download failed")
                }
            }
        }
    }

    fun cancelDownload() {
        modelManager.cancelDownload()
    }

    fun deleteModel(variantId: String) {
        viewModelScope.launch {
            modelManager.deleteModel(variantId)
            refreshStatus()
        }
    }

    fun playTestAudio(voice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID)) {
        if (_uiState.value.isTestingAudio) return
        viewModelScope.launch(Dispatchers.Default) {
            singleFlight.executeGuarded("test_audio_${voice.id}") {
                _uiState.value = _uiState.value.copy(isTestingAudio = true, testAudioMessage = "Synthesizing test audio...")
                try {
                    // Check cache first
                    val cachedPcm = app.cacheManager.getCachedVoicePreview("test_${voice.id}")
                    if (cachedPcm != null) {
                        Log.i("KokoroTTS", "Playing cached test audio (${cachedPcm.size} bytes)...")
                        _uiState.value = _uiState.value.copy(
                            isTestingAudio = false,
                            testAudioMessage = "Playing cached audio..."
                        )
                        app.playerEngine.playPcmChunk(
                            pcm16Bytes = cachedPcm,
                            segmentIndex = -1,
                            durationMs = (cachedPcm.size / 2 / 24).toLong()
                        )
                        return@executeGuarded
                    }

                    if (!app.ensureTtsInitialized()) {
                        _uiState.value = _uiState.value.copy(
                            isTestingAudio = false,
                            error = "Please wait: Kokoro model weights are not initialized."
                        )
                        return@executeGuarded
                    }

                    Log.i("KokoroTTS", "Generating test audio with voice ${voice.name}...")
                    val sampleText = "Hello! Kokoro neural text to speech is running locally on your TECNO Spark device."
                    val genResult = app.ttsEngine.generate(
                        text = sampleText,
                        voice = voice,
                        speed = 1.0f,
                        wordTokens = emptyList()
                    ).getOrThrow()

                    app.cacheManager.putCachedVoicePreview("test_${voice.id}", genResult.pcm16Bytes)

                    Log.i("KokoroTTS", "Playing test audio (${genResult.durationMs}ms)...")
                    _uiState.value = _uiState.value.copy(
                        isTestingAudio = false,
                        testAudioMessage = "Playing audio (${genResult.durationMs}ms)..."
                    )

                    app.playerEngine.playPcmChunk(
                        pcm16Bytes = genResult.pcm16Bytes,
                        segmentIndex = -1,
                        durationMs = genResult.durationMs
                    )
                } catch (e: Exception) {
                    Log.e("KokoroTTS", "Test audio playback failed", e)
                    _uiState.value = _uiState.value.copy(
                        isTestingAudio = false,
                        error = "Failed to play test audio: ${e.message}"
                    )
                }
            }
        }
    }

    fun dismissError() {
        _uiState.value = _uiState.value.copy(error = null, testAudioMessage = null)
    }
}
