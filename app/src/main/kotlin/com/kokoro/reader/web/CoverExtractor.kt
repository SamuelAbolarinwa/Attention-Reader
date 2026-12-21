package com.kokoro.reader.web

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.io.FileOutputStream

/**
 * Selects, ranks, downloads, validates, downsamples, and permanently stores representative
 * webpage cover images inside app-private persistent storage (filesDir/doc_covers).
 * Never fails an article import if no suitable cover exists or image fetching fails.
 */
object CoverExtractor {

    private val BAD_IMAGE_KEYWORDS = Regex(
        """(?i)(logo|favicon|avatar|profile|author|icon|emoji|badge|pixel|tracker|tracking|beacon|sprite|spacer|blank|placeholder|cookie|consent|banner-ad|doubleclick|googlesyndication|adserver|subscribe|newsletter|social|facebook|twitter|linkedin|github-mark|gravatar|1x1)"""
    )
    private val BAD_EXT_REGEX = Regex("""(?i)\.(svg|ico|gif)(?:[?#]|$)""")

    private const val MIN_WIDTH_PX = 180
    private const val MIN_HEIGHT_PX = 120
    private const val MAX_OUTPUT_DIM_PX = 720

    /**
     * Pure JVM ranked candidate URL discovery (safe for unit tests).
     */
    fun selectCoverCandidates(
        doc: Document,
        baseUrl: String,
        articleRoot: Element?
    ): List<String> {
        val ranked = mutableListOf<String>()
        fun addIfSuitable(raw: String?, altOrMeta: String = "", widthAttr: Int? = null, heightAttr: Int? = null) {
            if (raw.isNullOrBlank()) return
            val resolved = WebUrlSafety.resolveRelativeUrl(baseUrl, raw) ?: return
            if (BAD_EXT_REGEX.containsMatchIn(resolved)) return
            val combinedHints = "$resolved $altOrMeta"
            if (BAD_IMAGE_KEYWORDS.containsMatchIn(combinedHints)) return
            if (widthAttr != null && widthAttr in 1 until MIN_WIDTH_PX) return
            if (heightAttr != null && heightAttr in 1 until MIN_HEIGHT_PX) return
            if (resolved !in ranked) ranked.add(resolved)
        }

        // 1. og:image:secure_url
        doc.select("meta[property=og:image:secure_url]").forEach {
            addIfSuitable(it.attr("content"), doc.selectFirst("meta[property=og:image:alt]")?.attr("content").orEmpty())
        }
        // 2. og:image
        doc.select("meta[property=og:image]").forEach {
            addIfSuitable(it.attr("content"), doc.selectFirst("meta[property=og:image:alt]")?.attr("content").orEmpty())
        }
        // 3. twitter:image
        doc.select("meta[name=twitter:image], meta[property=twitter:image], meta[name=twitter:image:src]").forEach {
            addIfSuitable(it.attr("content"), it.attr("alt"))
        }
        // 4. Article / NewsArticle / ScholarlyArticle / BlogPosting JSON-LD image
        val articleTypes = setOf("article", "newsarticle", "blogposting", "scholarlyarticle", "techarticle")
        for (obj in WebArticleExtractor.parseJsonLdObjects(doc)) {
            val typeStr = obj.optString("@type").lowercase()
            if (typeStr.isNotEmpty() && articleTypes.none { typeStr.contains(it) }) continue
            val imgField = obj.opt("image") ?: continue
            extractJsonLdImageUrls(imgField).forEach { addIfSuitable(it) }
        }
        // 5. Other image metadata
        doc.select("meta[itemprop=image], link[rel=image_src]").forEach {
            addIfSuitable(it.attr("content").ifBlank { it.attr("href") })
        }
        // 6 & 7. Primary image and substantial figures inside extracted article
        if (articleRoot != null) {
            val imgs = articleRoot.select("figure img, img")
            for (img in imgs) {
                val w = img.attr("width").filter { it.isDigit() }.toIntOrNull()
                val h = img.attr("height").filter { it.isDigit() }.toIntOrNull()
                val hints = "${img.attr("alt")} ${img.attr("class")} ${img.attr("id")}"
                val src = pickBestImageSrc(img)
                addIfSuitable(src, hints, w, h)
                if (ranked.size >= 8) break
            }
        }
        return ranked.take(6)
    }

    private fun extractJsonLdImageUrls(value: Any): List<String> = when (value) {
        is String -> listOf(value)
        is JSONObject -> listOfNotNull(value.optString("url").takeIf { it.isNotBlank() })
        is JSONArray -> (0 until value.length()).flatMap { idx ->
            value.opt(idx)?.let(::extractJsonLdImageUrls).orEmpty()
        }
        else -> emptyList()
    }

    private fun pickBestImageSrc(img: Element): String? {
        val srcset = img.attr("srcset").ifBlank { img.attr("data-srcset") }
        if (srcset.isNotBlank()) {
            val best = srcset.split(',')
                .mapNotNull { entry ->
                    val parts = entry.trim().split(Regex("""\s+"""))
                    val url = parts.firstOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val width = parts.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 600
                    url to width
                }
                .filter { it.second in MIN_WIDTH_PX..2400 }
                .maxByOrNull { it.second }
                ?.first
            if (!best.isNullOrBlank()) return best
        }
        return listOf("data-src", "data-original", "data-lazy-src", "src")
            .firstNotNullOfOrNull { attr -> img.attr(attr).takeIf { it.isNotBlank() && !it.startsWith("data:", true) } }
    }

    /**
     * Downloads up to top 3 candidates, validates decoded dimensions/aspect ratio,
     * downsamples cleanly, and saves persistent JPEG cover artwork.
     */
    fun downloadAndSaveCover(
        candidates: List<String>,
        coversDir: File,
        documentId: String,
        isCancelled: () -> Boolean = { false }
    ): String? {
        if (candidates.isEmpty()) return null
        coversDir.mkdirs()

        for (candidate in candidates.take(3)) {
            if (isCancelled()) return null
            val bytes = WebFetcher.fetchImageBytes(candidate, isCancelled) ?: continue
            val saved = decodeAndPersist(bytes, coversDir, documentId)
            if (saved != null) return saved
        }
        return null
    }

    private fun decodeAndPersist(bytes: ByteArray, coversDir: File, documentId: String): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW < MIN_WIDTH_PX || rawH < MIN_HEIGHT_PX) return null
        val aspect = rawW.toFloat() / rawH.toFloat()
        if (aspect > 3.5f || aspect < 0.28f) return null

        var sample = 1
        while ((rawW / sample) > MAX_OUTPUT_DIM_PX * 2 || (rawH / sample) > MAX_OUTPUT_DIM_PX * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val scaled = try {
            val scale = minOf(
                MAX_OUTPUT_DIM_PX.toFloat() / decoded.width.coerceAtLeast(1),
                MAX_OUTPUT_DIM_PX.toFloat() / decoded.height.coerceAtLeast(1),
                1.0f
            )
            if (scale < 0.99f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else decoded
        } catch (_: Exception) {
            decoded.recycle()
            return null
        }

        val target = File(coversDir, "$documentId.jpg")
        val tmp = File(coversDir, "$documentId.jpg.tmp")
        return try {
            FileOutputStream(tmp).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            tmp.renameTo(target)
            target.absolutePath
        } catch (_: Exception) {
            tmp.delete()
            null
        } finally {
            if (scaled !== decoded) decoded.recycle()
            scaled.recycle()
        }
    }
}
