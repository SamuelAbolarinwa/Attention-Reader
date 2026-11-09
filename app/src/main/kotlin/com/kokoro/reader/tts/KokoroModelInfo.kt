package com.kokoro.reader.tts

data class KokoroModelVariant(
    val id: String,
    val name: String,
    val description: String,
    val precision: String, // INT8, FP32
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
    // Official Hugging Face repository releases for sherpa-onnx Kokoro
    val KOKORO_MULTI_LANG_V1 = KokoroModelVariant(
        id = "kokoro_multi_lang_v1",
        name = "Kokoro-82M Multi-Lang (Recommended)",
        description = "High-fidelity English neural voices (Heart, Bella, Nicole, Emma, Fable, George). Optimized for ARM64 CPU.",
        precision = "FP32/INT8",
        downloadSizeBytes = 360L * 1024 * 1024,
        baseUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main",
        files = listOf(
            ModelFileEntry(
                relativePath = "model.onnx",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/model.onnx",
                expectedSizeBytes = 342000000L
            ),
            ModelFileEntry(
                relativePath = "voices.bin",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/voices.bin",
                expectedSizeBytes = 29600000L
            ),
            ModelFileEntry(
                relativePath = "tokens.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/tokens.txt",
                expectedSizeBytes = 12000L
            ),
            ModelFileEntry(
                relativePath = "lexicon-us-en.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/lexicon-us-en.txt",
                expectedSizeBytes = 6200000L
            ),
            ModelFileEntry(
                relativePath = "lexicon-gb-en.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/lexicon-gb-en.txt",
                expectedSizeBytes = 6600000L
            )
        )
    )

    val KOKORO_EN_V0_19 = KokoroModelVariant(
        id = "kokoro_en_v0_19",
        name = "Kokoro-82M English Lightweight",
        description = "Compact English model with lower memory footprint for fast initial synthesis.",
        precision = "INT8",
        downloadSizeBytes = 290L * 1024 * 1024,
        baseUrl = "https://huggingface.co/csukuangfj/kokoro-en-v0_19/resolve/main",
        files = listOf(
            ModelFileEntry(
                relativePath = "model.onnx",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-en-v0_19/resolve/main/model.onnx",
                expectedSizeBytes = 280000000L
            ),
            ModelFileEntry(
                relativePath = "voices.bin",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-en-v0_19/resolve/main/voices.bin",
                expectedSizeBytes = 14000000L
            ),
            ModelFileEntry(
                relativePath = "tokens.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-en-v0_19/resolve/main/tokens.txt",
                expectedSizeBytes = 10000L
            )
        )
    )

    val ALL_VARIANTS = listOf(KOKORO_MULTI_LANG_V1, KOKORO_EN_V0_19)

    fun getVariant(id: String): KokoroModelVariant {
        return ALL_VARIANTS.find { it.id == id } ?: KOKORO_MULTI_LANG_V1
    }
}

