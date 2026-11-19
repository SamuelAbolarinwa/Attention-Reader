package com.kokoro.reader.data.model

data class KokoroVoice(
    val id: String,
    val name: String,
    val accent: String,
    val gender: String,
    val sid: Int,
    val description: String,
    val sampleSentence: String = "Kokoro Reader delivers natural neural speech completely offline on your device."
) {
    companion object {
        const val DEFAULT_VOICE_ID = "af_heart"
        const val DEFAULT_VOICE_ID_V1_1 = "af_maple"

        // v1.0 Voices (54-speaker voices.bin): Heart, Bella, Nicole, Emma, Fable, George
        val VOICES_V1_0 = listOf(
            KokoroVoice(
                id = "af_heart",
                name = "Heart",
                accent = "American English",
                gender = "Female",
                sid = 3,
                description = "Warm, balanced, natural conversational tone (Default)"
            ),
            KokoroVoice(
                id = "af_bella",
                name = "Bella",
                accent = "American English",
                gender = "Female",
                sid = 2,
                description = "Expressive, bright, articulate delivery"
            ),
            KokoroVoice(
                id = "af_nicole",
                name = "Nicole",
                accent = "American English",
                gender = "Female",
                sid = 8,
                description = "Calm, clear, ideal for long-form reading"
            ),
            KokoroVoice(
                id = "bf_emma",
                name = "Emma",
                accent = "British English",
                gender = "Female",
                sid = 21,
                description = "Refined, melodic British accent"
            ),
            KokoroVoice(
                id = "bm_fable",
                name = "Fable",
                accent = "British English",
                gender = "Male",
                sid = 25,
                description = "Narrative, rich, storyteller quality"
            ),
            KokoroVoice(
                id = "bm_george",
                name = "George",
                accent = "British English",
                gender = "Male",
                sid = 26,
                description = "Dignified, warm, scholarly cadence"
            )
        )

        // v1.1 Voices (103-speaker voices.bin): Official sherpa-onnx mapping
        val VOICES_V1_1 = listOf(
            KokoroVoice(
                id = "af_maple",
                name = "Maple",
                accent = "American English",
                gender = "Female",
                sid = 0,
                description = "Warm, natural delivery (Default v1.1)"
            ),
            KokoroVoice(
                id = "af_sol",
                name = "Sol",
                accent = "American English",
                gender = "Female",
                sid = 1,
                description = "Bright, articulate American accent"
            ),
            KokoroVoice(
                id = "bf_vale",
                name = "Vale",
                accent = "British English",
                gender = "Female",
                sid = 2,
                description = "Clear, melodic British English accent"
            ),
            KokoroVoice(
                id = "zf_001",
                name = "Zhi-Female 1",
                accent = "Chinese / Bilingual",
                gender = "Female",
                sid = 3,
                description = "Smooth bilingual delivery"
            ),
            KokoroVoice(
                id = "zm_009",
                name = "Zhi-Male 1",
                accent = "Chinese / Bilingual",
                gender = "Male",
                sid = 58,
                description = "Deep, clear male tone"
            )
        )

        val ALL_VOICES: List<KokoroVoice> = VOICES_V1_0

        fun getVoicesForModel(modelVariantId: String): List<KokoroVoice> {
            return if (modelVariantId.contains("v1_1")) VOICES_V1_1 else VOICES_V1_0
        }

        fun getDefaultVoiceId(modelVariantId: String): String {
            return if (modelVariantId.contains("v1_1")) DEFAULT_VOICE_ID_V1_1 else DEFAULT_VOICE_ID
        }

        fun findById(id: String, modelVariantId: String? = null): KokoroVoice {
            val voices = if (modelVariantId != null) getVoicesForModel(modelVariantId) else ALL_VOICES
            return voices.find { it.id == id }
                ?: ALL_VOICES.find { it.id == id }
                ?: VOICES_V1_1.find { it.id == id }
                ?: voices.first()
        }
    }
}
