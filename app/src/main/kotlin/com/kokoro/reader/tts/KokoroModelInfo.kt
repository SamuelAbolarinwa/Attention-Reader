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
    // 1. FP32 Model: Original High-Fidelity Kokoro multi-lang v1.0
    val KOKORO_MULTI_LANG_V1 = KokoroModelVariant(
        id = "kokoro_multi_lang_v1",
        name = "Kokoro-82M Multi-Lang (Original FP32)",
        description = "High-fidelity English neural voices (Heart, Bella, Nicole, Emma, Fable, George). Unquantized FP32 weights.",
        precision = "FP32",
        downloadSizeBytes = 360L * 1024 * 1024,
        baseUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main",
        files = listOf(
            ModelFileEntry(
                relativePath = "model.onnx",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/model.onnx",
                expectedSizeBytes = 325560556L
            ),
            ModelFileEntry(
                relativePath = "voices.bin",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/voices.bin",
                expectedSizeBytes = 28200960L
            ),
            ModelFileEntry(
                relativePath = "tokens.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/tokens.txt",
                expectedSizeBytes = 687L
            ),
            ModelFileEntry(
                relativePath = "lexicon-us-en.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/lexicon-us-en.txt",
                expectedSizeBytes = 5956885L
            ),
            ModelFileEntry(
                relativePath = "lexicon-gb-en.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main/lexicon-gb-en.txt",
                expectedSizeBytes = 6366635L
            )
        )
    )

    // 2. INT8 Model (Recommended): Quantized Kokoro multi-lang v1.0 with identical voices (Heart, Bella, etc.)
    val KOKORO_INT8_MULTI_LANG_V1_0 = KokoroModelVariant(
        id = "kokoro_int8_multi_lang_v1_0",
        name = "Kokoro-82M Multi-Lang Fast (INT8 - Recommended)",
        description = "Quantized INT8 model for ARM64 CPU. ~3x faster inference, ultra-low latency, compatible with Heart and all English voices.",
        precision = "INT8",
        downloadSizeBytes = 150L * 1024 * 1024,
        baseUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/main",
        files = listOf(
            ModelFileEntry(
                relativePath = "model.int8.onnx",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/main/model.int8.onnx",
                expectedSizeBytes = 114202993L
            ),
            ModelFileEntry(
                relativePath = "voices.bin",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/main/voices.bin",
                expectedSizeBytes = 28200960L
            ),
            ModelFileEntry(
                relativePath = "tokens.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/main/tokens.txt",
                expectedSizeBytes = 687L
            ),
            ModelFileEntry(
                relativePath = "lexicon-us-en.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/main/lexicon-us-en.txt",
                expectedSizeBytes = 5956885L
            ),
            ModelFileEntry(
                relativePath = "lexicon-gb-en.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/main/lexicon-gb-en.txt",
                expectedSizeBytes = 6366635L
            )
        )
    )

    // 3. INT8 Model v1.1: Official Sherpa-ONNX 103-speaker multi-language release
    val KOKORO_INT8_MULTI_LANG_V1_1 = KokoroModelVariant(
        id = "kokoro_int8_multi_lang_v1_1",
        name = "Kokoro-82M Multi-Lang v1.1 (INT8 - 103 Voices)",
        description = "Official Sherpa-ONNX v1.1 release with 103 speakers (Maple, Sol, Vale, etc.). Fast INT8 quantization.",
        precision = "INT8",
        downloadSizeBytes = 180L * 1024 * 1024,
        baseUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_1/resolve/main",
        files = listOf(
            ModelFileEntry(
                relativePath = "model.int8.onnx",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_1/resolve/main/model.int8.onnx",
                expectedSizeBytes = 114203914L
            ),
            ModelFileEntry(
                relativePath = "voices.bin",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_1/resolve/main/voices.bin",
                expectedSizeBytes = 53790720L
            ),
            ModelFileEntry(
                relativePath = "tokens.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_1/resolve/main/tokens.txt",
                expectedSizeBytes = 1111L
            ),
            ModelFileEntry(
                relativePath = "lexicon-us-en.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_1/resolve/main/lexicon-us-en.txt",
                expectedSizeBytes = 5956885L
            ),
            ModelFileEntry(
                relativePath = "lexicon-gb-en.txt",
                downloadUrl = "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_1/resolve/main/lexicon-gb-en.txt",
                expectedSizeBytes = 6366635L
            )
        )
    )

    val ALL_VARIANTS = listOf(
        KOKORO_INT8_MULTI_LANG_V1_0,
        KOKORO_MULTI_LANG_V1,
        KOKORO_INT8_MULTI_LANG_V1_1
    )

    fun getVariant(id: String): KokoroModelVariant {
        return ALL_VARIANTS.find { it.id == id } ?: KOKORO_MULTI_LANG_V1
    }
}
