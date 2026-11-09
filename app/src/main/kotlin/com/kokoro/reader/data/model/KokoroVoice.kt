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
        val DEFAULT_VOICE_ID = "af_heart"

        val ALL_VOICES = listOf(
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

        fun findById(id: String): KokoroVoice {
            return ALL_VOICES.find { it.id == id } ?: ALL_VOICES.first()
        }
    }
}

