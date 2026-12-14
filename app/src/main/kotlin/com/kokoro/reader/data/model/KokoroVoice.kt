package com.kokoro.reader.data.model

data class KokoroVoice(
    val id: String,
    val name: String,
    val accent: String,
    val gender: String,
    val sid: Int,
    val description: String,
    val sampleSentence: String = "Personal Reader delivers natural neural speech completely offline on your device."
) {
    companion object {
        const val DEFAULT_VOICE_ID = "default"

        val PHONON_VOICES = listOf(
            KokoroVoice(
                id = "default",
                name = "Phonon Default",
                accent = "English",
                gender = "Neutral",
                sid = 0,
                description = "Official Phonon 31M default voice (default-voice.safetensors)"
            )
        )

        val ALL_VOICES: List<KokoroVoice> = PHONON_VOICES

        fun getVoicesForModel(modelVariantId: String): List<KokoroVoice> {
            return PHONON_VOICES
        }

        fun fromDynamicNames(names: List<String>): List<KokoroVoice> {
            if (names.isEmpty()) return PHONON_VOICES
            return names.mapIndexed { idx, name ->
                val known = PHONON_VOICES.find { it.id == name }
                known ?: KokoroVoice(
                    id = name,
                    name = name.replaceFirstChar { it.uppercase() },
                    accent = "English",
                    gender = "Voice",
                    sid = idx,
                    description = "On-device Phonon 31M neural voice"
                )
            }
        }

        fun findById(id: String, modelVariantId: String? = null): KokoroVoice {
            return PHONON_VOICES.find { it.id == id } ?: KokoroVoice(
                id = id.ifBlank { DEFAULT_VOICE_ID },
                name = if (id.isBlank() || id == DEFAULT_VOICE_ID) "Phonon Default" else id.replaceFirstChar { it.uppercase() },
                accent = "English",
                gender = "Voice",
                sid = 0,
                description = "On-device Phonon 31M neural voice"
            )
        }
    }
}
