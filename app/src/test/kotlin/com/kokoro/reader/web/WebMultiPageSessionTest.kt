package com.kokoro.reader.web

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.SourceAnchor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebMultiPageSessionTest {

    private fun article(url: String, title: String, body: String, canonical: String? = url): ExtractedWebArticle =
        ExtractedWebArticle(
            title = title,
            author = "Ada",
            websiteName = "Example",
            publicationDate = "2026-12-01",
            canonicalUrl = canonical,
            sourceUrl = url,
            blocks = listOf(
                DocumentBlock("tmp_0", "tmp", 0, BlockType.HEADING, 1, title, title, SourceAnchor()),
                DocumentBlock("tmp_1", "tmp", 1, BlockType.PARAGRAPH, 0, body, body, SourceAnchor())
            ),
            plainText = "$title\n\n$body",
            isAcademicPaper = false,
            quality = ExtractionQuality.GOOD,
            qualityMessage = null,
            coverCandidates = emptyList()
        )

    @Test
    fun classifiesPaginationContinuationDuplicateAmbiguousAndUnrelated() {
        val page1 = article("https://example.com/guide/page/1", "Robotics Guide - Page 1", "First page content.")
        val sections = WebReadingSessionManager.appendSectionPreservingOrder("doc1", emptyList(), page1)
        assertEquals(1, sections.size)

        // Exact duplicate (even with tracking params)
        val dup = article("https://example.com/guide/page/1?utm_source=x", "Robotics Guide - Page 1", "First page content.")
        assertTrue(WebReadingSessionManager.classifyRelation(sections, dup) is ContinuationDecision.Duplicate)

        // Pagination stem continuation
        val page2 = article("https://example.com/guide/page/2", "Robotics Guide - Page 2", "Second page content.")
        assertTrue(WebReadingSessionManager.classifyRelation(sections, page2) is ContinuationDecision.Continuation)

        // Explicit rel="next" continuation
        val relNext = article("https://example.com/guide/next-section", "Next Section", "Continued content.")
        assertTrue(
            WebReadingSessionManager.classifyRelation(sections, relNext, hasRelNextOrPrev = true)
                is ContinuationDecision.Continuation
        )

        // Same host unclear relation -> Ambiguous (asks user)
        val otherSameHost = article("https://example.com/cooking/pasta", "Pasta Recipe", "Boil salted water.")
        assertTrue(WebReadingSessionManager.classifyRelation(sections, otherSameHost) is ContinuationDecision.Ambiguous)

        // Different host -> Unrelated
        val diffHost = article("https://other.org/news", "Other News", "Different site.")
        assertTrue(WebReadingSessionManager.classifyRelation(sections, diffHost) is ContinuationDecision.Unrelated)
    }

    @Test
    fun appendsSectionsPreservingEarlierPagesAndBlockingDuplicates() {
        val page1 = article("https://example.com/book?page=1", "Online Book", "Chapter one prose.")
        val page2 = article("https://example.com/book?page=2", "Online Book - Page 2", "Chapter two prose.")

        val s1 = WebReadingSessionManager.appendSectionPreservingOrder("doc1", emptyList(), page1)
        val s1Dup = WebReadingSessionManager.appendSectionPreservingOrder("doc1", s1, page1)
        assertEquals(1, s1Dup.size)

        val s2 = WebReadingSessionManager.appendSectionPreservingOrder("doc1", s1, page2)
        assertEquals(2, s2.size)
        // Original section untouched
        assertEquals(s1[0].blocks.map { it.id }, s2[0].blocks.map { it.id })
        // Second section carries its own URL and page index
        assertEquals(2, s2[1].pageNumber)
        assertEquals("https://example.com/book?page=2", s2[1].url)
        assertTrue(s2[1].plainText.contains("Chapter two prose."))
    }

    @Test
    fun sessionGuardRejectsStaleExtractionAfterNavigation() {
        val guard = WebSessionGuard()
        val req1 = guard.beginExtraction("https://example.com/article/page/1")
        assertTrue(guard.isStillCurrent(req1))

        // User navigates to page 2 while page 1 extraction is still running
        guard.onNavigate("https://example.com/article/page/2")
        assertFalse(guard.isStillCurrent(req1))

        val req2 = guard.beginExtraction("https://example.com/article/page/2?utm_medium=share")
        assertTrue(guard.isStillCurrent(req2))
    }

    @Test
    fun safeUrlHandlingBlocksUnsafeNavigationTargets() {
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("file:///data/user/0/secret").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("content://settings/secure").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("javascript:fetch('/')").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("http://192.168.0.1/router").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("https://admin:pw@example.com").isFailure)
        assertTrue(WebUrlSafety.normalizeAndValidateUrl("https://example.com/page/2").isSuccess)
    }

    @Test
    fun repeatedContinuationAppendsOnlyOnceAndLocatesCorrectSection() {
        val page1 = article("https://example.com/series/page/1", "Series", "Page one prose.")
        val page2 = article("https://example.com/series/page/2", "Series - Page 2", "Page two prose.")
        val s1 = WebReadingSessionManager.appendSectionPreservingOrder("docX", emptyList(), page1)
        val s2 = WebReadingSessionManager.appendSectionPreservingOrder("docX", s1, page2)
        val s2Dup = WebReadingSessionManager.appendSectionPreservingOrder("docX", s2, page2)
        assertEquals(2, s2.size)
        assertEquals(2, s2Dup.size)
        val dupCheck = WebReadingSessionManager.classifyRelation(s2, page2)
        assertTrue(dupCheck is ContinuationDecision.Duplicate)
        assertEquals(s2[1].sectionId, (dupCheck as ContinuationDecision.Duplicate).existingSection.sectionId)
    }
}
