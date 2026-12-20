package com.kokoro.reader.ui.library

import android.graphics.Bitmap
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class LibraryTab { SAVED, COLLECTIONS, ARCHIVE }
enum class LibrarySort { RECENT, TITLE, PROGRESS }

data class LibraryUiState(
    val searchQuery: String = "",
    val selectedTab: LibraryTab = LibraryTab.SAVED,
    val selectedSort: LibrarySort = LibrarySort.RECENT,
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
    private val selectedTab = MutableStateFlow(LibraryTab.SAVED)
    private val selectedSort = MutableStateFlow(LibrarySort.RECENT)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val rawDocuments = searchQuery.flatMapLatest { query ->
        if (query.isBlank()) {
            documentRepository.allDocumentsFlow
        } else {
            documentRepository.searchDocumentsFlow(query)
        }
    }

    val documents: StateFlow<List<DocumentItem>> = combine(
        rawDocuments,
        selectedTab,
        selectedSort
    ) { list, tab, sort ->
        val filtered = when (tab) {
            LibraryTab.SAVED -> list.filter { !it.isArchived }
            LibraryTab.COLLECTIONS -> list.filter { !it.isArchived && !it.collectionName.isNullOrBlank() }
            LibraryTab.ARCHIVE -> list.filter { it.isArchived }
        }
        when (sort) {
            LibrarySort.RECENT -> filtered.sortedByDescending { it.lastOpenedAt }
            LibrarySort.TITLE -> filtered.sortedBy { it.title.lowercase() }
            LibrarySort.PROGRESS -> filtered.sortedByDescending { it.progress }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val allDocuments: StateFlow<List<DocumentItem>> = documentRepository.allDocumentsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    fun onSearchQueryChanged(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
        searchQuery.value = query
    }

    fun selectTab(tab: LibraryTab) {
        _uiState.value = _uiState.value.copy(selectedTab = tab)
        selectedTab.value = tab
    }

    fun selectSort(sort: LibrarySort) {
        _uiState.value = _uiState.value.copy(selectedSort = sort)
        selectedSort.value = sort
    }

    fun importDocument(uri: Uri, onImportSuccess: (String) -> Unit) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isImporting = true, importError = null)
            val result = documentRepository.importDocumentFromUri(uri)
            _uiState.value = _uiState.value.copy(isImporting = false)

            result.fold(
                onSuccess = { doc -> onImportSuccess(doc.id) },
                onFailure = { err ->
                    _uiState.value = _uiState.value.copy(
                        importError = err.localizedMessage ?: "Failed to import document"
                    )
                }
            )
        }
    }

    fun importOcrImageUri(uri: Uri, onImportSuccess: (String) -> Unit) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isImporting = true, importError = null)
            val result = documentRepository.importOcrFromImageUri(uri)
            _uiState.value = _uiState.value.copy(isImporting = false)
            result.fold(
                onSuccess = { doc -> onImportSuccess(doc.id) },
                onFailure = { err ->
                    _uiState.value = _uiState.value.copy(
                        importError = err.localizedMessage ?: "Failed to scan text from image"
                    )
                }
            )
        }
    }

    fun importOcrBitmap(bitmap: Bitmap, onImportSuccess: (String) -> Unit) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isImporting = true, importError = null)
            val result = documentRepository.importOcrFromBitmap(bitmap)
            _uiState.value = _uiState.value.copy(isImporting = false)
            result.fold(
                onSuccess = { doc -> onImportSuccess(doc.id) },
                onFailure = { err ->
                    _uiState.value = _uiState.value.copy(
                        importError = err.localizedMessage ?: "Failed to scan text from camera"
                    )
                }
            )
        }
    }

    fun toggleArchive(document: DocumentItem) {
        viewModelScope.launch {
            documentRepository.setArchived(document.id, !document.isArchived)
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
