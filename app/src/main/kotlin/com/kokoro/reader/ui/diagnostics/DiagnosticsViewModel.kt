package com.kokoro.reader.ui.diagnostics

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.tts.DiagnosticSnapshot
import com.kokoro.reader.tts.TtsDiagnosticsTracker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

data class DiagnosticsUiState(
    val exportSuccessMessage: String? = null,
    val exportErrorMessage: String? = null
)

class DiagnosticsViewModel(private val context: Context) : ViewModel() {

    val snapshot: StateFlow<DiagnosticSnapshot> = TtsDiagnosticsTracker.snapshot

    private val _uiState = MutableStateFlow(DiagnosticsUiState())
    val uiState: StateFlow<DiagnosticsUiState> = _uiState.asStateFlow()

    fun exportToCsv() {
        viewModelScope.launch {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val file = File(exportDir, "kokoro_diagnostics_${System.currentTimeMillis() / 1000}.csv")
            val result = TtsDiagnosticsTracker.exportDiagnosticsToCsv(file)
            result.fold(
                onSuccess = {
                    _uiState.value = _uiState.value.copy(
                        exportSuccessMessage = "Exported to ${it.name} (${it.length()} bytes)"
                    )
                },
                onFailure = {
                    _uiState.value = _uiState.value.copy(
                        exportErrorMessage = "Export failed: ${it.localizedMessage}"
                    )
                }
            )
        }
    }

    fun dismissMessage() {
        _uiState.value = DiagnosticsUiState()
    }
}

