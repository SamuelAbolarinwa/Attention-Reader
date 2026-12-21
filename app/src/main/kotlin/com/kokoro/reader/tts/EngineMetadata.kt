package com.kokoro.reader.tts

import com.kokoro.reader.BuildConfig
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.document.PPDocLayoutS

/**
 * Single source of truth for bundled engine, voice, and layout model metadata.
 * Eliminates conflicting hardcoded strings across Settings, About, and Logs.
 */
object EngineMetadata {
    const val APP_NAME = "Attention Reader"
    val appVersion: String get() = BuildConfig.VERSION_NAME
    val appVersionCode: Int get() = BuildConfig.VERSION_CODE

    const val MODEL_NAME = "Phonon 13.3M EN"
    const val MODEL_PRECISION = "Q8_0"
    const val MODEL_ASSET_FILE = "model.q8.gguf"
    const val MODEL_LICENSE = "CC BY-NC 4.0 (personal, non-commercial use)"
    const val SAMPLE_RATE_HZ = 24000
    const val CHANNELS_LABEL = "Mono"

    const val LAYOUT_MODEL_NAME = "PP-DocLayout-S"
    const val LAYOUT_MODEL_ASSET = PPDocLayoutS.ASSET_PATH
    const val LAYOUT_CLASS_COUNT = 23

    val voiceCount: Int get() = KokoroVoice.ALL_VOICES.size.takeIf { it > 1 } ?: 42
    val engineSummaryLine: String
        get() = "$MODEL_NAME $MODEL_PRECISION • $voiceCount English voices • ${SAMPLE_RATE_HZ / 1000} kHz $CHANNELS_LABEL"
}
