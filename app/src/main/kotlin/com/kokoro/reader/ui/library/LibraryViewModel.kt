package com.kokoro.reader.ui.library

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.repository.DocumentRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class LibraryUiState(
    val searchQuery: String = "",
    val isImporting: Boolean = false,
    val importError: String? = null
)

class LibraryViewModel(
    private val documentRepository: DocumentRepository,
    private val cacheManager: AudioCacheManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(LibraryUiState())
    val uiState: StateFlow<LibraryUiState> = _uiState.asStateFlow()

    private val searchQuery = MutableStateFlow("")

    @OptIn(ExperimentalCoroutinesApi::class)
    val documents: StateFlow<List<DocumentItem>> = searchQuery.flatMapLatest { query ->
        if (query.isBlank()) {
            documentRepository.allDocumentsFlow
        } else {
            documentRepository.searchDocumentsFlow(query)
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    fun onSearchQueryChanged(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
        searchQuery.value = query
    }

    fun importDocument(uri: Uri, onImportSuccess: (String) -> Unit) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isImporting = true, importError = null)
            val result = documentRepository.importDocumentFromUri(uri)
            _uiState.value = _uiState.value.copy(isImporting = false)

            result.fold(
                onSuccess = { doc ->
                    onImportSuccess(doc.id)
                },
                onFailure = { err ->
                    _uiState.value = _uiState.value.copy(
                        importError = err.localizedMessage ?: "Failed to import document"
                    )
                }
            )
        }
    }

    fun deleteDocument(documentId: String) {
        viewModelScope.launch {
            documentRepository.deleteDocument(documentId)
        }
    }

    fun clearDocumentAudioCache(documentId: String) {
        viewModelScope.launch {
            cacheManager.clearCacheForDocument(documentId)
        }
    }

    fun dismissError() {
        _uiState.value = _uiState.value.copy(importError = null)
    }
}

