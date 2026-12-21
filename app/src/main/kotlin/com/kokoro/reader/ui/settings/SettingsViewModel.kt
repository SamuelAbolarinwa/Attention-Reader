package com.kokoro.reader.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.preferences.ReaderPreferences
import com.kokoro.reader.data.preferences.ReaderSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val preferences: ReaderPreferences,
    private val cacheManager: AudioCacheManager
) : ViewModel() {

    val settings: StateFlow<ReaderSettings> = preferences.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ReaderSettings()
    )

    private val _cacheSizeFormatted = MutableStateFlow("0.0 MB")
    val cacheSizeFormatted: StateFlow<String> = _cacheSizeFormatted.asStateFlow()

    private val _previewCacheSizeFormatted = MutableStateFlow("0.0 MB")
    val previewCacheSizeFormatted: StateFlow<String> = _previewCacheSizeFormatted.asStateFlow()

    init {
        refreshCacheSize()
    }

    fun refreshCacheSize() {
        viewModelScope.launch {
            _cacheSizeFormatted.value = cacheManager.getCacheSizeFormatted()
            _previewCacheSizeFormatted.value = cacheManager.getPreviewCacheSizeFormatted()
        }
    }

    fun clearPreviewCache(onCleared: () -> Unit) {
        viewModelScope.launch {
            cacheManager.clearPreviewCache()
            refreshCacheSize()
            onCleared()
        }
    }

    fun clearDocumentCache(onCleared: () -> Unit) {
        viewModelScope.launch {
            cacheManager.clearDocumentCache()
            refreshCacheSize()
            onCleared()
        }
    }

    fun updateThemeMode(theme: String) = viewModelScope.launch { preferences.updateThemeMode(theme) }
    fun updateFontSize(sizeSp: Float) = viewModelScope.launch { preferences.updateFontSize(sizeSp) }
    fun updateFontFamily(family: String) = viewModelScope.launch { preferences.updateFontFamily(family) }
    fun updateLineSpacing(mult: Float) = viewModelScope.launch { preferences.updateLineSpacing(mult) }
    fun updateHorizontalPadding(dp: Int) = viewModelScope.launch { preferences.updateHorizontalPadding(dp) }
    fun updateHighlightColor(colorName: String) = viewModelScope.launch { preferences.updateHighlightColor(colorName) }
    fun updateHighlightMode(mode: String) = viewModelScope.launch { preferences.updateHighlightMode(mode) }
    fun updateAutoScroll(enabled: Boolean) = viewModelScope.launch { preferences.updateAutoScroll(enabled) }
    fun updateIncludeFootnotes(include: Boolean) = viewModelScope.launch { preferences.updateIncludeFootnotes(include) }
    fun updateIncludeCaptions(include: Boolean) = viewModelScope.launch { preferences.updateIncludeCaptions(include) }
    fun updateDefaultVoice(voiceId: String) = viewModelScope.launch { preferences.updateDefaultVoice(voiceId) }
    fun updateDefaultSpeed(speed: Float) = viewModelScope.launch { preferences.updateDefaultSpeed(speed) }
    fun updateMaxCacheSizeMb(mb: Int) = viewModelScope.launch { preferences.updateMaxCacheSizeMb(mb) }
    fun updateInferenceThreads(threads: Int) = viewModelScope.launch { preferences.updateInferenceThreads(threads) }
    fun updateKeepScreenOnReading(enabled: Boolean) = viewModelScope.launch { preferences.updateKeepScreenOnReading(enabled) }
    fun updateKeepScreenOnPocketMode(enabled: Boolean) = viewModelScope.launch { preferences.updateKeepScreenOnPocketMode(enabled) }
    fun updateDimPocketMode(enabled: Boolean) = viewModelScope.launch { preferences.updateDimPocketMode(enabled) }
    fun updateSkipCitationsAndRefs(enabled: Boolean) = viewModelScope.launch { preferences.updateSkipCitationsAndRefs(enabled) }

    fun clearAllAudioCache(onCleared: () -> Unit) {
        viewModelScope.launch {
            cacheManager.clearAllCache()
            refreshCacheSize()
            onCleared()
        }
    }
}
