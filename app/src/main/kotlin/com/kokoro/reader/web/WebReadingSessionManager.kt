package com.kokoro.reader.web

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.SourceAnchor
import java.net.URI
import java.util.concurrent.atomic.AtomicLong

data class WebPageSection(
    val sectionId: String,
    val url: String,
    val canonicalUrl: String?,
    val title: String,
    val pageNumber: Int,
    val blocks: List<DocumentBlock>,
    val plainText: String,
    val isAcademicPaper: Boolean = false,
    val addedAtMs: Long = System.currentTimeMillis()
)

sealed class ContinuationDecision {
    data class Duplicate(val existingSection: WebPageSection) : ContinuationDecision()
    data class Continuation(val reason: String) : ContinuationDecision()
    data class Ambiguous(val reason: String) : ContinuationDecision()
    data class Unrelated(val reason: String) : ContinuationDecision()
}

data class ExtractionRequestToken(
    val generationId: Long,
    val requestedUrl: String
)

/**
 * Tracks browser navigation generations so an extraction that completes after the user
 * has moved to another page is discarded and never interrupts active narration.
 */
class WebSessionGuard {
    private val navGen = AtomicLong(0L)
    @Volatile var currentUrl: String = ""
        private set

    fun onNavigate(url: String): Long {
        currentUrl = url
        return navGen.incrementAndGet()
    }

    fun beginExtraction(url: String): ExtractionRequestToken {
        currentUrl = url
        return ExtractionRequestToken(generationId = navGen.get(), requestedUrl = url)
    }

    fun isStillCurrent(token: ExtractionRequestToken): Boolean =
        token.generationId == navGen.get() &&
            WebUrlSafety.stripTrackingParameters(token.requestedUrl) ==
            WebUrlSafety.stripTrackingParameters(currentUrl)
}

/**
 * Pure JVM multi-page article continuation detector and section assembler.
 * Preserves existing sections, block IDs, bookmarks, and reading order without
 * silently merging unrelated articles or duplicating already-imported pages.
 */
object WebReadingSessionManager {

    private val PAGE_PATH_REGEX = Regex("""(?i)(?:/page/(\d+)|/p/(\d+)|[?&](?:page|p)=(\d+)|[-_]part[-_](\d+)|[-_]page[-_](\d+))""")
    private val PAGE_SUFFIX_TITLE_REGEX = Regex("""(?i)\s*(?:[-–—|:]\s*)?(?:page|part|chapter)\s*\d+\s*$""")

    fun classifyRelation(
        existingSections: List<WebPageSection>,
        candidate: ExtractedWebArticle,
        hasRelNextOrPrev: Boolean = false
    ): ContinuationDecision {
        if (existingSections.isEmpty()) return ContinuationDecision.Continuation("first_page")

        val candUrl = WebUrlSafety.stripTrackingParameters(candidate.canonicalUrl ?: candidate.sourceUrl)
        val candSrc = WebUrlSafety.stripTrackingParameters(candidate.sourceUrl)

        // 1. Exact duplicate URL or canonical URL
        for (sec in existingSections) {
            val secUrl = WebUrlSafety.stripTrackingParameters(sec.canonicalUrl ?: sec.url)
            val secSrc = WebUrlSafety.stripTrackingParameters(sec.url)
            if (candUrl == secUrl || candUrl == secSrc || candSrc == secUrl || candSrc == secSrc) {
                return ContinuationDecision.Duplicate(sec)
            }
        }

        val last = existingSections.last()
        val lastHost = hostOf(last.canonicalUrl ?: last.url)
        val candHost = hostOf(candUrl)
        if (lastHost == null || candHost == null || lastHost != candHost) {
            return ContinuationDecision.Unrelated("different_host")
        }

        // 2. Explicit rel=next / rel=prev link relation on same host
        if (hasRelNextOrPrev) {
            return ContinuationDecision.Continuation("rel_next_prev")
        }

        // 3. Matching pagination stem (/page/2, ?page=2, -part-2)
        val lastStem = stripPagination(last.canonicalUrl ?: last.url)
        val candStem = stripPagination(candUrl)
        if (lastStem == candStem && lastStem.isNotBlank()) {
            return ContinuationDecision.Continuation("pagination_stem")
        }

        // 4. Matching base title (ignoring trailing "Page 2" / "Part 2" suffix)
        val baseTitleA = normalizeTitleStem(last.title)
        val baseTitleB = normalizeTitleStem(candidate.title)
        if (baseTitleA.length >= 8 && baseTitleA == baseTitleB) {
            return ContinuationDecision.Continuation("matching_title_stem")
        }

        // 5. Same host but unclear relationship -> ask user cleanly
        return ContinuationDecision.Ambiguous("same_host_unclear_relation")
    }

    /**
     * Appends a new section to an existing multi-page session without rewriting earlier
     * block IDs or losing previously imported pages. Deduplicates repeated top heading if identical.
     */
    fun appendSectionPreservingOrder(
        documentId: String,
        existingSections: List<WebPageSection>,
        candidate: ExtractedWebArticle
    ): List<WebPageSection> {
        // Prevent duplicates
        val dup = classifyRelation(existingSections, candidate)
        if (dup is ContinuationDecision.Duplicate) {
            return existingSections
        }

        val nextPageNum = (existingSections.maxOfOrNull { it.pageNumber } ?: 0) + 1
        val sectionId = "${documentId}_sec_$nextPageNum"
        val prevOrderEnd = existingSections.sumOf { it.blocks.size }
        val prevTitleNorm = existingSections.firstOrNull()?.title?.let(::normalizeTitleStem).orEmpty()

        val filteredBlocks = candidate.blocks.filterIndexed { idx, b ->
            // Skip repeated top-level title heading if identical to page 1 title
            !(idx == 0 && b.type == BlockType.HEADING &&
                prevTitleNorm.isNotEmpty() && normalizeTitleStem(b.displayText) == prevTitleNorm)
        }

        val prefixedBlocks = mutableListOf<DocumentBlock>()
        var order = prevOrderEnd

        // Add lightweight section divider heading for chapter navigation
        val sectionTitle = candidate.title.ifBlank { "Page $nextPageNum" }
        prefixedBlocks.add(
            DocumentBlock(
                id = "${sectionId}_hdr",
                documentId = documentId,
                orderIndex = order++,
                type = BlockType.HEADING,
                headingLevel = 2,
                displayText = sectionTitle,
                speakableText = sectionTitle,
                anchor = SourceAnchor(pageIndex = nextPageNum - 1, resourceHref = candidate.sourceUrl),
                includeInSpeech = true
            )
        )

        filteredBlocks.forEachIndexed { i, b ->
            prefixedBlocks.add(
                b.copy(
                    id = "${sectionId}_b$i",
                    documentId = documentId,
                    orderIndex = order++,
                    anchor = b.anchor.copy(
                        pageIndex = nextPageNum - 1,
                        resourceHref = candidate.sourceUrl
                    )
                )
            )
        }

        val newSection = WebPageSection(
            sectionId = sectionId,
            url = candidate.sourceUrl,
            canonicalUrl = candidate.canonicalUrl,
            title = sectionTitle,
            pageNumber = nextPageNum,
            blocks = prefixedBlocks,
            plainText = prefixedBlocks.filter { it.includeInSpeech }.joinToString("\n\n") { it.displayText },
            isAcademicPaper = candidate.isAcademicPaper
        )
        return existingSections + newSection
    }

    private fun hostOf(url: String): String? =
        runCatching { URI(url).host?.lowercase()?.removePrefix("www.") }.getOrNull()

    private fun stripPagination(url: String): String =
        url.substringBefore('#').replace(PAGE_PATH_REGEX, "").trimEnd('/')

    private fun normalizeTitleStem(title: String): String =
        title.replace(PAGE_SUFFIX_TITLE_REGEX, "")
            .lowercase()
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
}
