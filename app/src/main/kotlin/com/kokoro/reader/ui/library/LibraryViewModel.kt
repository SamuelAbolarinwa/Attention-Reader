package com.kokoro.reader.ui.library

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.repository.DocumentRepository
import com.kokoro.reader.web.ExtractedWebArticle
import com.kokoro.reader.web.WebFetcher
import com.kokoro.reader.web.WebImportResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

enum class LibraryTab { SAVED, COLLECTIONS, ARCHIVE }
enum class LibrarySort { RECENT, TITLE, PROGRESS }

sealed class WebImportDialogState {
    data object Hidden : WebImportDialogState()
    data class Input(val initialUrl: String = "", val error: String? = null) : WebImportDialogState()
    data class Loading(val url: String, val message: String = "Fetching webpage…") : WebImportDialogState()
    data class LowQuality(val article: ExtractedWebArticle, val reason: String) : WebImportDialogState()
    data class OfferPdf(
        val url: String,
        val pdfUrl: String,
        val suggestedName: String,
        val reason: String,
        val tempPdf: File? = null
    ) : WebImportDialogState()
    data class Error(val url: String, val message: String) : WebImportDialogState()
}

data class LibraryUiState(
    val searchQuery: String = "",
    val selectedTab: LibraryTab = LibraryTab.SAVED,
    val selectedSort: LibrarySort = LibrarySort.RECENT,
    val isImporting: Boolean = false,
    val importError: String? = null,
    val webImportState: WebImportDialogState = WebImportDialogState.Hidden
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

    private var webImportJob: Job? = null
    private val webImportCancelled = AtomicBoolean(false)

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

    fun openWebImportDialog(initialUrl: String = "") {
        _uiState.value = _uiState.value.copy(
            webImportState = WebImportDialogState.Input(initialUrl = initialUrl)
        )
    }

    fun cancelWebImport() {
        webImportCancelled.set(true)
        webImportJob?.cancel()
        webImportJob = null
        val st = _uiState.value.webImportState
        if (st is WebImportDialogState.OfferPdf) {
            st.tempPdf?.delete()
        }
        _uiState.value = _uiState.value.copy(webImportState = WebImportDialogState.Hidden)
    }

    fun startWebImport(rawUrl: String, onImportSuccess: (String) -> Unit) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            _uiState.value = _uiState.value.copy(
                webImportState = WebImportDialogState.Input(trimmed, error = "Please enter a webpage link.")
            )
            return
        }
        webImportCancelled.set(false)
        webImportJob?.cancel()
        webImportJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                webImportState = WebImportDialogState.Loading(trimmed, "Fetching webpage…")
            )
            val result = documentRepository.importWebUrl(trimmed) { webImportCancelled.get() }
            if (webImportCancelled.get()) return@launch

            when (result) {
                is WebImportResult.Success -> {
                    _uiState.value = _uiState.value.copy(
                        webImportState = WebImportDialogState.Loading(trimmed, "Saving article offline…")
                    )
                    val doc = documentRepository.saveExtractedWebArticle(result.article)
                    _uiState.value = _uiState.value.copy(webImportState = WebImportDialogState.Hidden)
                    onImportSuccess(doc.id)
                }
                is WebImportResult.LowQuality -> {
                    _uiState.value = _uiState.value.copy(
                        webImportState = WebImportDialogState.LowQuality(result.article, result.reason)
                    )
                }
                is WebImportResult.PdfResponse -> {
                    _uiState.value = _uiState.value.copy(
                        webImportState = WebImportDialogState.OfferPdf(
                            url = trimmed,
                            pdfUrl = result.finalUrl,
                            suggestedName = result.suggestedName,
                            reason = "This link points to a PDF document. Would you like to import it offline?",
                            tempPdf = result.tempPdf
                        )
                    )
                }
                is WebImportResult.OfferArxivPdf -> {
                    _uiState.value = _uiState.value.copy(
                        webImportState = WebImportDialogState.OfferPdf(
                            url = trimmed,
                            pdfUrl = result.pdfUrl,
                            suggestedName = "${result.paperId}.pdf",
                            reason = result.reason,
                            tempPdf = null
                        )
                    )
                }
                is WebImportResult.Failure -> {
                    _uiState.value = _uiState.value.copy(
                        webImportState = WebImportDialogState.Error(trimmed, result.message)
                    )
                }
            }
        }
    }

    fun confirmImportLowQuality(article: ExtractedWebArticle, onImportSuccess: (String) -> Unit) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                webImportState = WebImportDialogState.Loading(article.sourceUrl, "Saving available text…")
            )
            val doc = documentRepository.saveExtractedWebArticle(article)
            _uiState.value = _uiState.value.copy(webImportState = WebImportDialogState.Hidden)
            onImportSuccess(doc.id)
        }
    }

    fun confirmImportPdfFallback(
        state: WebImportDialogState.OfferPdf,
        tempDir: File,
        onImportSuccess: (String) -> Unit
    ) {
        webImportCancelled.set(false)
        webImportJob?.cancel()
        webImportJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                webImportState = WebImportDialogState.Loading(state.pdfUrl, "Downloading PDF…")
            )
            val pdfFile = state.tempPdf ?: withContext(Dispatchers.IO) {
                when (val fetched = WebFetcher.fetchPage(state.pdfUrl, tempDir) { webImportCancelled.get() }) {
                    is com.kokoro.reader.web.FetchResult.Pdf -> fetched.tempFile
                    is com.kokoro.reader.web.FetchResult.Failure -> {
                        _uiState.value = _uiState.value.copy(
                            webImportState = WebImportDialogState.Error(state.pdfUrl, fetched.message)
                        )
                        null
                    }
                    else -> {
                        _uiState.value = _uiState.value.copy(
                            webImportState = WebImportDialogState.Error(state.pdfUrl, "Expected a PDF file from this link.")
                        )
                        null
                    }
                }
            } ?: return@launch

            _uiState.value = _uiState.value.copy(
                webImportState = WebImportDialogState.Loading(state.pdfUrl, "Extracting PDF structure…")
            )
            val res = documentRepository.importDownloadedPdf(pdfFile, state.suggestedName, state.url)
            res.fold(
                onSuccess = { doc ->
                    _uiState.value = _uiState.value.copy(webImportState = WebImportDialogState.Hidden)
                    onImportSuccess(doc.id)
                },
                onFailure = { err ->
                    _uiState.value = _uiState.value.copy(
                        webImportState = WebImportDialogState.Error(
                            state.pdfUrl,
                            err.localizedMessage ?: "Failed to extract PDF."
                        )
                    )
                }
            )
        }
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
