package com.kokoro.reader.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.kokoro.reader.data.model.KokoroVoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "reader_settings")

data class ReaderSettings(
    val fontSizeSp: Float = 18f,
    val lineSpacingMultiplier: Float = 1.4f,
    val horizontalPaddingDp: Int = 16,
    val themeMode: String = "SYSTEM", // SYSTEM, LIGHT, DARK, WARM_SEPIA, OLED_BLACK
    val highlightColor: String = "YELLOW", // YELLOW, GREEN, BLUE, ORANGE, PURPLE
    val highlightMode: String = "SENTENCE", // SENTENCE, WORD
    val autoScrollEnabled: Boolean = true,
    val defaultVoiceId: String = KokoroVoice.DEFAULT_VOICE_ID,
    val defaultPlaybackSpeed: Float = 1.0f,
    val maxCacheSizeMb: Int = 250,
    val prefetchDurationSeconds: Int = 25,
    val inferenceThreads: Int = 2,
    val readingStartMode: String = "SMOOTH_READING" // SMOOTH_READING (Default: pre-buffers 15-25s) or QUICK_START (starts on 1st chunk)
)

class ReaderPreferences(private val context: Context) {

    private object Keys {
        val FONT_SIZE = floatPreferencesKey("font_size_sp")
        val LINE_SPACING = floatPreferencesKey("line_spacing_mult")
        val HORIZONTAL_PADDING = intPreferencesKey("horizontal_padding_dp")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val HIGHLIGHT_COLOR = stringPreferencesKey("highlight_color")
        val HIGHLIGHT_MODE = stringPreferencesKey("highlight_mode")
        val AUTO_SCROLL = booleanPreferencesKey("auto_scroll_enabled")
        val DEFAULT_VOICE_ID = stringPreferencesKey("default_voice_id")
        val DEFAULT_PLAYBACK_SPEED = floatPreferencesKey("default_playback_speed")
        val MAX_CACHE_SIZE_MB = intPreferencesKey("max_cache_size_mb")
        val PREFETCH_SECONDS = intPreferencesKey("prefetch_duration_seconds")
        val INFERENCE_THREADS = intPreferencesKey("inference_threads")
        val READING_START_MODE = stringPreferencesKey("reading_start_mode")
    }

    val settingsFlow: Flow<ReaderSettings> = context.dataStore.data.map { prefs ->
        ReaderSettings(
            fontSizeSp = prefs[Keys.FONT_SIZE] ?: 18f,
            lineSpacingMultiplier = prefs[Keys.LINE_SPACING] ?: 1.4f,
            horizontalPaddingDp = prefs[Keys.HORIZONTAL_PADDING] ?: 16,
            themeMode = prefs[Keys.THEME_MODE] ?: "SYSTEM",
            highlightColor = prefs[Keys.HIGHLIGHT_COLOR] ?: "YELLOW",
            highlightMode = prefs[Keys.HIGHLIGHT_MODE] ?: "SENTENCE",
            autoScrollEnabled = prefs[Keys.AUTO_SCROLL] ?: true,
            defaultVoiceId = prefs[Keys.DEFAULT_VOICE_ID] ?: KokoroVoice.DEFAULT_VOICE_ID,
            defaultPlaybackSpeed = prefs[Keys.DEFAULT_PLAYBACK_SPEED] ?: 1.0f,
            maxCacheSizeMb = prefs[Keys.MAX_CACHE_SIZE_MB] ?: 250,
            prefetchDurationSeconds = prefs[Keys.PREFETCH_SECONDS] ?: 25,
            inferenceThreads = prefs[Keys.INFERENCE_THREADS] ?: 2,
            readingStartMode = prefs[Keys.READING_START_MODE] ?: "SMOOTH_READING"
        )
    }

    suspend fun updateFontSize(sizeSp: Float) {
        context.dataStore.edit { it[Keys.FONT_SIZE] = sizeSp }
    }

    suspend fun updateLineSpacing(multiplier: Float) {
        context.dataStore.edit { it[Keys.LINE_SPACING] = multiplier }
    }

    suspend fun updateHorizontalPadding(dp: Int) {
        context.dataStore.edit { it[Keys.HORIZONTAL_PADDING] = dp }
    }

    suspend fun updateThemeMode(theme: String) {
        context.dataStore.edit { it[Keys.THEME_MODE] = theme }
    }

    suspend fun updateHighlightColor(colorName: String) {
        context.dataStore.edit { it[Keys.HIGHLIGHT_COLOR] = colorName }
    }

    suspend fun updateHighlightMode(mode: String) {
        context.dataStore.edit { it[Keys.HIGHLIGHT_MODE] = mode }
    }

    suspend fun updateAutoScroll(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_SCROLL] = enabled }
    }

    suspend fun updateDefaultVoice(voiceId: String) {
        context.dataStore.edit { it[Keys.DEFAULT_VOICE_ID] = voiceId }
    }

    suspend fun updateDefaultSpeed(speed: Float) {
        context.dataStore.edit { it[Keys.DEFAULT_PLAYBACK_SPEED] = speed }
    }

    suspend fun updateMaxCacheSizeMb(mb: Int) {
        context.dataStore.edit { it[Keys.MAX_CACHE_SIZE_MB] = mb }
    }

    suspend fun updatePrefetchSeconds(seconds: Int) {
        context.dataStore.edit { it[Keys.PREFETCH_SECONDS] = seconds }
    }

    suspend fun updateInferenceThreads(threads: Int) {
        context.dataStore.edit { it[Keys.INFERENCE_THREADS] = threads }
    }

    suspend fun updateReadingStartMode(mode: String) {
        context.dataStore.edit { it[Keys.READING_START_MODE] = mode }
    }
}

