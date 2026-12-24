package com.kokoro.reader.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.kokoro.reader.data.model.KokoroVoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import kotlin.math.pow

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "reader_settings")

data class ReaderSettings(
    val fontSizeSp: Float = 18f,
    val fontFamily: String = "SANS", // SANS, SERIF, MONO
    val lineSpacingMultiplier: Float = 1.55f,
    val horizontalPaddingDp: Int = 20,
    val themeMode: String = "SYSTEM", // SYSTEM, LIGHT, DARK, WARM_SEPIA, OLED_BLACK
    val highlightColor: String = "MINT", // MINT, BLUE, AMBER, YELLOW
    val highlightMode: String = "SENTENCE", // SENTENCE, PARAGRAPH, SENTENCE_AND_WORD, PARAGRAPH_AND_WORD, WORD, NONE
    val autoScrollEnabled: Boolean = true,
    val readerViewMode: String = "CLEAN", // CLEAN, ORIGINAL
    val includeFootnotes: Boolean = true,
    val includeCaptions: Boolean = true,
    val defaultVoiceId: String = KokoroVoice.DEFAULT_VOICE_ID,
    val defaultPlaybackSpeed: Float = 1.0f,
    val maxCacheSizeMb: Int = 250,
    val prefetchDurationSeconds: Int = 20,
    val inferenceThreads: Int = 2,
    val readingStartMode: String = "QUICK_START",
    val favouriteVoiceIds: Set<String> = emptySet(),
    val recentVoiceIds: List<String> = emptyList(),
    val voicePitchSemitones: Map<String, Float> = emptyMap(),
    val keepScreenOnReading: Boolean = false,
    val keepScreenOnPocketMode: Boolean = true,
    val dimPocketMode: Boolean = true,
    val skipCitationsAndRefs: Boolean = false,
    val explicitVoiceDocumentIds: Set<String> = emptySet(),
    val sleepFadeOutEnabled: Boolean = true,
    val sleepAllowScreenSleep: Boolean = true,
    val backgroundSoundMode: String = "OFF",
    val backgroundLocalUri: String? = null,
    val backgroundVolume: Float = 0.15f,
    val narrationVolume: Float = 1.0f
) {
    fun pitchForVoice(voiceId: String): Float =
        voicePitchSemitones[voiceId] ?: 0f
}

class ReaderPreferences(private val context: Context) {

    private object Keys {
        val FONT_SIZE = floatPreferencesKey("font_size_sp")
        val FONT_FAMILY = stringPreferencesKey("font_family")
        val LINE_SPACING = floatPreferencesKey("line_spacing_mult")
        val HORIZONTAL_PADDING = intPreferencesKey("horizontal_padding_dp")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val HIGHLIGHT_COLOR = stringPreferencesKey("highlight_color")
        val HIGHLIGHT_MODE = stringPreferencesKey("highlight_mode")
        val AUTO_SCROLL = booleanPreferencesKey("auto_scroll_enabled")
        val READER_VIEW_MODE = stringPreferencesKey("reader_view_mode")
        val INCLUDE_FOOTNOTES = booleanPreferencesKey("include_footnotes")
        val INCLUDE_CAPTIONS = booleanPreferencesKey("include_captions")
        val DEFAULT_VOICE_ID = stringPreferencesKey("default_voice_id")
        val DEFAULT_PLAYBACK_SPEED = floatPreferencesKey("default_playback_speed")
        val MAX_CACHE_SIZE_MB = intPreferencesKey("max_cache_size_mb")
        val PREFETCH_SECONDS = intPreferencesKey("prefetch_duration_seconds")
        val INFERENCE_THREADS = intPreferencesKey("inference_threads")
        val READING_START_MODE = stringPreferencesKey("reading_start_mode")
        val FAVOURITE_VOICES = stringSetPreferencesKey("favourite_voice_ids")
        val RECENT_VOICES = stringPreferencesKey("recent_voice_ids")
        val VOICE_PITCH_MAP = stringPreferencesKey("voice_pitch_semitones_json")
        val KEEP_SCREEN_ON_READING = booleanPreferencesKey("keep_screen_on_reading")
        val KEEP_SCREEN_ON_POCKET = booleanPreferencesKey("keep_screen_on_pocket")
        val DIM_POCKET_MODE = booleanPreferencesKey("dim_pocket_mode")
        val SKIP_CITATIONS_REFS = booleanPreferencesKey("skip_citations_and_refs")
        val EXPLICIT_VOICE_DOCS = stringSetPreferencesKey("explicit_voice_doc_ids")
        val SLEEP_FADE_OUT = booleanPreferencesKey("sleep_fade_out_enabled")
        val SLEEP_ALLOW_SCREEN_SLEEP = booleanPreferencesKey("sleep_allow_screen_sleep")
        val BG_SOUND_MODE = stringPreferencesKey("background_sound_mode")
        val BG_LOCAL_URI = stringPreferencesKey("background_local_uri")
        val BG_VOLUME = floatPreferencesKey("background_volume")
        val NARRATION_VOLUME = floatPreferencesKey("narration_volume")
    }

    val settingsFlow: Flow<ReaderSettings> = context.dataStore.data.map { prefs ->
        ReaderSettings(
            fontSizeSp = prefs[Keys.FONT_SIZE] ?: 18f,
            fontFamily = prefs[Keys.FONT_FAMILY] ?: "SANS",
            lineSpacingMultiplier = prefs[Keys.LINE_SPACING] ?: 1.55f,
            horizontalPaddingDp = prefs[Keys.HORIZONTAL_PADDING] ?: 20,
            themeMode = prefs[Keys.THEME_MODE] ?: "SYSTEM",
            highlightColor = prefs[Keys.HIGHLIGHT_COLOR] ?: "MINT",
            highlightMode = prefs[Keys.HIGHLIGHT_MODE] ?: "SENTENCE",
            autoScrollEnabled = prefs[Keys.AUTO_SCROLL] ?: true,
            readerViewMode = prefs[Keys.READER_VIEW_MODE] ?: "CLEAN",
            includeFootnotes = prefs[Keys.INCLUDE_FOOTNOTES] ?: true,
            includeCaptions = prefs[Keys.INCLUDE_CAPTIONS] ?: true,
            defaultVoiceId = prefs[Keys.DEFAULT_VOICE_ID] ?: KokoroVoice.DEFAULT_VOICE_ID,
            defaultPlaybackSpeed = prefs[Keys.DEFAULT_PLAYBACK_SPEED] ?: 1.0f,
            maxCacheSizeMb = prefs[Keys.MAX_CACHE_SIZE_MB] ?: 250,
            prefetchDurationSeconds = prefs[Keys.PREFETCH_SECONDS] ?: 20,
            inferenceThreads = prefs[Keys.INFERENCE_THREADS] ?: 2,
            readingStartMode = prefs[Keys.READING_START_MODE] ?: "QUICK_START",
            favouriteVoiceIds = prefs[Keys.FAVOURITE_VOICES] ?: emptySet(),
            recentVoiceIds = (prefs[Keys.RECENT_VOICES] ?: "")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() },
            voicePitchSemitones = parsePitchMap(prefs[Keys.VOICE_PITCH_MAP]),
            keepScreenOnReading = prefs[Keys.KEEP_SCREEN_ON_READING] ?: false,
            keepScreenOnPocketMode = prefs[Keys.KEEP_SCREEN_ON_POCKET] ?: true,
            dimPocketMode = prefs[Keys.DIM_POCKET_MODE] ?: true,
            skipCitationsAndRefs = prefs[Keys.SKIP_CITATIONS_REFS] ?: false,
            explicitVoiceDocumentIds = prefs[Keys.EXPLICIT_VOICE_DOCS] ?: emptySet(),
            sleepFadeOutEnabled = prefs[Keys.SLEEP_FADE_OUT] ?: true,
            sleepAllowScreenSleep = prefs[Keys.SLEEP_ALLOW_SCREEN_SLEEP] ?: true,
            backgroundSoundMode = prefs[Keys.BG_SOUND_MODE] ?: "OFF",
            backgroundLocalUri = prefs[Keys.BG_LOCAL_URI],
            backgroundVolume = prefs[Keys.BG_VOLUME] ?: 0.15f,
            narrationVolume = prefs[Keys.NARRATION_VOLUME] ?: 1.0f
        )
    }

    private fun parsePitchMap(json: String?): Map<String, Float> {
        if (json.isNullOrBlank()) return emptyMap()
        return try {
            val obj = JSONObject(json)
            val map = mutableMapOf<String, Float>()
            obj.keys().forEach { key ->
                map[key] = obj.optDouble(key, 0.0).toFloat().coerceIn(-3f, 2f)
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }

    companion object {
        fun semitonesToPitchRatio(semitones: Float): Float {
            val clamped = semitones.coerceIn(-3f, 2f)
            return 2.0.pow(clamped / 12.0).toFloat()
        }

        /**
         * Resolves a document's narrator conservatively:
         * - Explicit per-document selection always wins (even if equal to system default).
         * - Legacy non-default lastVoiceId is preserved so user choices aren't lost.
         * - Otherwise inherits the user's chosen global default narrator.
         */
        fun resolveInitialVoiceId(
            documentId: String,
            docLastVoiceId: String,
            globalDefaultVoiceId: String,
            explicitDocIds: Set<String>
        ): String = when {
            documentId in explicitDocIds && docLastVoiceId.isNotBlank() -> docLastVoiceId
            docLastVoiceId.isNotBlank() && docLastVoiceId != KokoroVoice.DEFAULT_VOICE_ID -> docLastVoiceId
            else -> globalDefaultVoiceId.ifBlank { KokoroVoice.DEFAULT_VOICE_ID }
        }
    }

    suspend fun updateFontSize(sizeSp: Float) {
        context.dataStore.edit { it[Keys.FONT_SIZE] = sizeSp }
    }

    suspend fun updateFontFamily(family: String) {
        context.dataStore.edit { it[Keys.FONT_FAMILY] = family }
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

    suspend fun updateReaderViewMode(mode: String) {
        context.dataStore.edit { it[Keys.READER_VIEW_MODE] = mode }
    }

    suspend fun updateIncludeFootnotes(include: Boolean) {
        context.dataStore.edit { it[Keys.INCLUDE_FOOTNOTES] = include }
    }

    suspend fun updateIncludeCaptions(include: Boolean) {
        context.dataStore.edit { it[Keys.INCLUDE_CAPTIONS] = include }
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

    suspend fun toggleFavouriteVoice(voiceId: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.FAVOURITE_VOICES]?.toMutableSet() ?: mutableSetOf()
            if (!current.add(voiceId)) {
                current.remove(voiceId)
            }
            prefs[Keys.FAVOURITE_VOICES] = current
        }
    }

    suspend fun recordRecentVoice(voiceId: String) {
        context.dataStore.edit { prefs ->
            val current = (prefs[Keys.RECENT_VOICES] ?: "")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            current.remove(voiceId)
            current.add(0, voiceId)
            prefs[Keys.RECENT_VOICES] = current.take(8).joinToString(",")
        }
    }

    suspend fun updateVoicePitch(voiceId: String, semitones: Float) {
        val clamped = ((semitones.coerceIn(-3f, 2f) * 2f).toInt() / 2f)
        context.dataStore.edit { prefs ->
            val map = parsePitchMap(prefs[Keys.VOICE_PITCH_MAP]).toMutableMap()
            if (clamped == 0f) {
                map.remove(voiceId)
            } else {
                map[voiceId] = clamped
            }
            val obj = JSONObject()
            map.forEach { (k, v) -> obj.put(k, v.toDouble()) }
            prefs[Keys.VOICE_PITCH_MAP] = obj.toString()
        }
    }

    suspend fun updateKeepScreenOnReading(enabled: Boolean) {
        context.dataStore.edit { it[Keys.KEEP_SCREEN_ON_READING] = enabled }
    }

    suspend fun updateKeepScreenOnPocketMode(enabled: Boolean) {
        context.dataStore.edit { it[Keys.KEEP_SCREEN_ON_POCKET] = enabled }
    }

    suspend fun updateDimPocketMode(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DIM_POCKET_MODE] = enabled }
    }

    suspend fun updateSkipCitationsAndRefs(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SKIP_CITATIONS_REFS] = enabled }
    }

    suspend fun markDocumentVoiceExplicit(documentId: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.EXPLICIT_VOICE_DOCS]?.toMutableSet() ?: mutableSetOf()
            current.add(documentId)
            prefs[Keys.EXPLICIT_VOICE_DOCS] = current
        }
    }

    suspend fun clearDocumentVoiceExplicit(documentId: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.EXPLICIT_VOICE_DOCS]?.toMutableSet() ?: return@edit
            if (current.remove(documentId)) {
                prefs[Keys.EXPLICIT_VOICE_DOCS] = current
            }
        }
    }

    suspend fun updateSleepFadeOut(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SLEEP_FADE_OUT] = enabled }
    }

    suspend fun updateSleepAllowScreenSleep(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SLEEP_ALLOW_SCREEN_SLEEP] = enabled }
    }

    suspend fun updateBackgroundSound(mode: String, localUri: String? = null) {
        context.dataStore.edit {
            it[Keys.BG_SOUND_MODE] = mode
            if (localUri != null) {
                it[Keys.BG_LOCAL_URI] = localUri
            } else if (mode != "LOCAL_FILE") {
                it.remove(Keys.BG_LOCAL_URI)
            }
        }
    }

    suspend fun updateBackgroundVolume(volume: Float) {
        context.dataStore.edit { it[Keys.BG_VOLUME] = volume.coerceIn(0f, 1f) }
    }

    suspend fun updateNarrationVolume(volume: Float) {
        context.dataStore.edit { it[Keys.NARRATION_VOLUME] = volume.coerceIn(0.1f, 1f) }
    }
}
