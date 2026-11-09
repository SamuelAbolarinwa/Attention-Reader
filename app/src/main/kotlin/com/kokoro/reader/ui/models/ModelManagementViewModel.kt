package com.kokoro.reader.ui.models

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.tts.KokoroModelCatalog
import com.kokoro.reader.tts.KokoroModelManager
import com.kokoro.reader.tts.KokoroModelVariant
import com.kokoro.reader.tts.ModelDownloadProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ModelManagementUiState(
    val availableModels: List<KokoroModelVariant> = KokoroModelCatalog.ALL_VARIANTS,
    val installedModelIds: Set<String> = emptySet(),
    val availableStorageFormatted: String = "",
    val error: String? = null
)

class ModelManagementViewModel(
    private val modelManager: KokoroModelManager
) : ViewModel() {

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
            val result = modelManager.downloadModel(variantId)
            refreshStatus()
            result.onFailure {
                _uiState.value = _uiState.value.copy(error = it.localizedMessage ?: "Download failed")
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

    fun dismissError() {
        _uiState.value = _uiState.value.copy(error = null)
    }
}

