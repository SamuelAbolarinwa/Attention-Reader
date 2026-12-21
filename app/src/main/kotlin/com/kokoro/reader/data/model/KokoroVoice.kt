package com.kokoro.reader.data.model

import android.content.Context
import org.json.JSONObject

enum class VoiceCategory {
    MALE,
    FEMALE,
    CHARACTER
}

data class KokoroVoice(
    val id: String,
    val name: String,
    val accent: String,
    val gender: String,
    val category: VoiceCategory,
    val sid: Int,
    val description: String,
    val age: String = "",
    val assetFileName: String = "$id.safetensors",
    val isRecommended: Boolean = false,
    val sampleSentence: String = PREVIEW_SAMPLE_TEXT
) {
    companion object {
        const val DEFAULT_VOICE_ID = "default"
        const val LEGACY_ZOEY_ID = "zoey"
        const val ZOEY_VOICE_ID = "NbpkqMVS3CJeq2j8"
        const val PREVIEW_SAMPLE_TEXT =
            "Sometimes, the best way to understand something is to slow down, pay attention, and listen. Every idea becomes clearer when you give it time."

        val DEFAULT_FALLBACK_VOICE = KokoroVoice(
            id = DEFAULT_VOICE_ID,
            name = "Gradium Default",
            accent = "American",
            gender = "Male",
            category = VoiceCategory.MALE,
            sid = 0,
            description = "Balanced bundled default narrator from Phonon 31M",
            assetFileName = "../default-voice.safetensors",
            isRecommended = false
        )

        private val RECOMMENDED_KEYWORDS = listOf(
            "deep", "warm", "calm", "mature", "relaxed", "resonant", "settled", "even-toned", "low"
        )

        @Volatile
        private var cachedCatalog: List<KokoroVoice>? = null

        @Volatile
        var manifestRevision: String = ""
            private set

        fun loadCatalog(context: Context): List<KokoroVoice> {
            cachedCatalog?.let { return it }
            return synchronized(this) {
                cachedCatalog?.let { return@synchronized it }
                val parsed = try {
                    val jsonStr = context.assets.open("phonon_13m_en/voices_manifest.json")
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                    parseManifestJson(jsonStr)
                } catch (_: Exception) {
                    listOf(DEFAULT_FALLBACK_VOICE)
                }
                cachedCatalog = parsed
                parsed
            }
        }

        fun parseManifestJson(jsonStr: String): List<KokoroVoice> {
            val root = JSONObject(jsonStr)
            manifestRevision = root.optString("revision", "")
            val arr = root.getJSONArray("voices")
            val list = ArrayList<KokoroVoice>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val vid = obj.getString("voice_id")
                val name = obj.getString("name")
                val catStr = obj.optString("category", "character").lowercase()
                val category = when (catStr) {
                    "male" -> VoiceCategory.MALE
                    "female" -> VoiceCategory.FEMALE
                    else -> VoiceCategory.CHARACTER
                }
                val locale = obj.optString("locale", "").lowercase()
                val accent = if (category == VoiceCategory.CHARACTER) {
                    ""
                } else when (locale) {
                    "en-us" -> "American"
                    "en-gb" -> "British"
                    else -> ""
                }
                val genderLabel = when (category) {
                    VoiceCategory.MALE -> "Male"
                    VoiceCategory.FEMALE -> "Female"
                    VoiceCategory.CHARACTER -> "Character"
                }
                val desc = obj.optString("description", "")
                val age = obj.optString("age", "")
                val descLower = desc.lowercase()
                val isRec = category != VoiceCategory.CHARACTER &&
                    RECOMMENDED_KEYWORDS.any { descLower.contains(it) }

                list.add(
                    KokoroVoice(
                        id = vid,
                        name = name,
                        accent = accent,
                        gender = genderLabel,
                        category = category,
                        sid = i + 1,
                        description = desc,
                        age = age,
                        assetFileName = "$vid.safetensors",
                        isRecommended = isRec
                    )
                )
            }
            return list
        }

        val ALL_VOICES: List<KokoroVoice>
            get() = cachedCatalog ?: listOf(DEFAULT_FALLBACK_VOICE)

        fun getVoicesForModel(modelVariantId: String): List<KokoroVoice> = ALL_VOICES

        fun fromDynamicNames(names: List<String>): List<KokoroVoice> = ALL_VOICES

        fun findById(id: String, modelVariantId: String? = null): KokoroVoice {
            val resolvedId = if (id == LEGACY_ZOEY_ID) ZOEY_VOICE_ID else id
            if (resolvedId == DEFAULT_VOICE_ID) return DEFAULT_FALLBACK_VOICE
            val catalog = ALL_VOICES
            return catalog.find { it.id == resolvedId }
                ?: catalog.firstOrNull()
                ?: DEFAULT_FALLBACK_VOICE
        }
    }
}
