package com.kokoro.reader.tts

data class KokoroModelVariant(
    val id: String,
    val name: String,
    val description: String,
    val precision: String, // Q4_K, Q8_0
    val downloadSizeBytes: Long,
    val baseUrl: String,
    val files: List<ModelFileEntry>
)

data class ModelFileEntry(
    val relativePath: String,
    val downloadUrl: String,
    val expectedSizeBytes: Long,
    val sha256: String? = null
)

enum class ModelStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    INSTALLED,
    ERROR
}

data class ModelDownloadProgress(
    val modelId: String,
    val currentFileName: String = "",
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val progressPercent: Int = 0,
    val isComplete: Boolean = false,
    val errorMessage: String? = null
)

object KokoroModelCatalog {

    private const val PHONON_BASE_URL = "https://huggingface.co/gradium/phonon-31m-en/resolve/main"

    // 1. Primary Recommended Model: Phonon 31M Q4_K (~55.1 MB weights + tokenizer/voice)
    val PHONON_31M_EN_Q4K = KokoroModelVariant(
        id = "phonon_31m_en_q4k",
        name = "Phonon 31M English (Q4_K - Recommended)",
        description = "Ultra-fast native Rust ARM64 streaming TTS (~55.1 MB). Sub-real-time synthesis with natural 24 kHz prosody.",
        precision = "Q4_K",
        downloadSizeBytes = 58L * 1024 * 1024,
        baseUrl = PHONON_BASE_URL,
        files = listOf(
            ModelFileEntry(
                relativePath = "config.json",
                downloadUrl = "$PHONON_BASE_URL/config.json",
                expectedSizeBytes = 100L
            ),
            ModelFileEntry(
                relativePath = "tokenizer.json",
                downloadUrl = "$PHONON_BASE_URL/tokenizer.json",
                expectedSizeBytes = 1000L
            ),
            ModelFileEntry(
                relativePath = "default-voice.safetensors",
                downloadUrl = "$PHONON_BASE_URL/default-voice.safetensors",
                expectedSizeBytes = 1000L
            ),
            ModelFileEntry(
                relativePath = "model.q4k.gguf",
                downloadUrl = "$PHONON_BASE_URL/model.q4k.gguf",
                expectedSizeBytes = 50_000_000L
            )
        )
    )

    // 2. Secondary Model: Phonon 31M Q8_0 (~64.5 MB weights)
    val PHONON_31M_EN_Q8 = KokoroModelVariant(
        id = "phonon_31m_en_q8",
        name = "Phonon 31M English (Q8_0)",
        description = "8-bit quantized Phonon 31M (~64.5 MB). Higher precision weights as secondary option.",
        precision = "Q8_0",
        downloadSizeBytes = 68L * 1024 * 1024,
        baseUrl = PHONON_BASE_URL,
        files = listOf(
            ModelFileEntry(
                relativePath = "config.json",
                downloadUrl = "$PHONON_BASE_URL/config.json",
                expectedSizeBytes = 100L
            ),
            ModelFileEntry(
                relativePath = "tokenizer.json",
                downloadUrl = "$PHONON_BASE_URL/tokenizer.json",
                expectedSizeBytes = 1000L
            ),
            ModelFileEntry(
                relativePath = "default-voice.safetensors",
                downloadUrl = "$PHONON_BASE_URL/default-voice.safetensors",
                expectedSizeBytes = 1000L
            ),
            ModelFileEntry(
                relativePath = "model.q8.gguf",
                downloadUrl = "$PHONON_BASE_URL/model.q8.gguf",
                expectedSizeBytes = 60_000_000L
            )
        )
    )

    val ALL_VARIANTS = listOf(
        PHONON_31M_EN_Q4K,
        PHONON_31M_EN_Q8
    )

    fun getVariant(id: String): KokoroModelVariant {
        return ALL_VARIANTS.find { it.id == id } ?: PHONON_31M_EN_Q4K
    }
}
