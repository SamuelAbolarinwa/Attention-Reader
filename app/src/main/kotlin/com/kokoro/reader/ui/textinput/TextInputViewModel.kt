package com.kokoro.reader.ui.textinput

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.data.repository.DocumentRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class TextInputUiState(
    val title: String = "",
    val text: String = "",
    val isSaving: Boolean = false,
    val error: String? = null
)

class TextInputViewModel(
    private val documentRepository: DocumentRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(TextInputUiState())
    val uiState: StateFlow<TextInputUiState> = _uiState.asStateFlow()

    fun onTitleChanged(newTitle: String) {
        _uiState.value = _uiState.value.copy(title = newTitle)
    }

    fun onTextChanged(newText: String) {
        _uiState.value = _uiState.value.copy(text = newText)
    }

    fun clearText() {
        _uiState.value = _uiState.value.copy(text = "", title = "")
    }

    fun saveAndRead(onSaved: (String) -> Unit) {
        val currentText = _uiState.value.text.trim()
        if (currentText.isBlank()) {
            _uiState.value = _uiState.value.copy(error = "Please enter or paste some text first.")
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSaving = true, error = null)
            val title = _uiState.value.title.trim().ifBlank {
                currentText.lines().firstOrNull()?.take(40) ?: "Pasted Text"
            }

            try {
                val document = documentRepository.savePastedText(title, currentText)
                _uiState.value = _uiState.value.copy(isSaving = false)
                onSaved(document.id)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    error = e.localizedMessage ?: "Failed to save text"
                )
            }
        }
    }

    fun dismissError() {
        _uiState.value = _uiState.value.copy(error = null)
    }
}

