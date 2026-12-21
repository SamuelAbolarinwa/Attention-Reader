package com.kokoro.reader.data.cache

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.data.model.SourceAnchor
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.data.model.WordToken
import com.kokoro.reader.document.ChapterEntry
import com.kokoro.reader.document.ChapterExtractor
import com.kokoro.reader.document.TextSegmenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32

class ProcessedDocumentCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makeSegment(
        docId: String,
        idx: Int,
        paraIdx: Int = idx / 3,
        pageIdx: Int = idx / 60,
        blockType: BlockType = BlockType.PARAGRAPH,
        words: Int = 5
    ): TextSegment {
        val tokens = (0 until words).map { w ->
            WordToken(w, "word${idx}_$w", w * 8, w * 8 + 6)
        }
        val text = tokens.joinToString(" ") { it.word }
        val startChar = idx * 60
        return TextSegment(
            id = "${docId}_seg_$idx",
            documentId = docId,
            index = idx,
            paragraphIndex = paraIdx,
            text = text,
            normalizedText = text.lowercase(),
            startCharOffset = startChar,
            endCharOffset = startChar + text.length,
            wordTokens = tokens,
            blockId = "${docId}_blk_$paraIdx",
            pageIndex = pageIdx,
            rects = listOf(NormalizedRect(0.1f, 0.2f, 0.9f, 0.25f)),
            blockType = blockType,
            isHeading = blockType == BlockType.HEADING,
            isListItem = blockType == BlockType.LIST_ITEM
        )
    }

    private fun makeBlocks(docId: String, count: Int, pages: Int = 1): List<DocumentBlock> =
        (0 until count).map { i ->
            val isHeading = i % 20 == 0
            DocumentBlock(
                id = "${docId}_blk_$i",
                documentId = docId,
                orderIndex = i,
                type = if (isHeading) BlockType.HEADING else BlockType.PARAGRAPH,
                headingLevel = if (isHeading) 1 else 0,
                displayText = if (isHeading) "Chapter ${(i / 20) + 1}" else "Body paragraph $i.",
                speakableText = if (isHeading) "Chapter ${(i / 20) + 1}" else "Body paragraph $i.",
                anchor = SourceAnchor(pageIndex = if (pages > 1) (i * pages) / count else 0)
            )
        }

    @Test
    fun manifestAndChunkRoundTripPreservesAllFields() {
        val cache = ProcessedDocumentCache(tempFolder.newFolder("idx_rt"))
        val docId = "doc_rt"
        val blocks = listOf(
            DocumentBlock(
                id = "b0",
                documentId = docId,
                orderIndex = 0,
                type = BlockType.HEADING,
                headingLevel = 2,
                displayText = "Chapter 1: Opening",
                speakableText = "Chapter 1: Opening",
                anchor = SourceAnchor(pageIndex = 0)
            ),
            DocumentBlock(
                id = "b1",
                documentId = docId,
                orderIndex = 1,
                type = BlockType.LIST_ITEM,
                headingLevel = 0,
                displayText = "First list item here.",
                speakableText = "First list item here.",
                anchor = SourceAnchor(pageIndex = 1)
            )
        )
        val segs = listOf(
            TextSegment(
                id = "${docId}_seg_0",
                documentId = docId,
                index = 0,
                paragraphIndex = 0,
                text = "Chapter 1: Opening",
                normalizedText = "chapter one opening",
                startCharOffset = 0,
                endCharOffset = 18,
                wordTokens = listOf(WordToken(0, "Chapter", 0, 7), WordToken(1, "1:", 8, 10), WordToken(2, "Opening", 11, 18)),
                blockId = "b0",
                pageIndex = 0,
                rects = listOf(NormalizedRect(0.05f, 0.1f, 0.85f, 0.14f)),
                blockType = BlockType.HEADING,
                isHeading = true,
                isListItem = false
            ),
            TextSegment(
                id = "${docId}_seg_1",
                documentId = docId,
                index = 1,
                paragraphIndex = 1,
                text = "First list item here.",
                normalizedText = "first list item here",
                startCharOffset = 20,
                endCharOffset = 41,
                wordTokens = listOf(WordToken(0, "First", 20, 25), WordToken(1, "list", 26, 30)),
                blockId = "b1",
                pageIndex = 1,
                rects = listOf(NormalizedRect(0.1f, 0.3f, 0.9f, 0.35f)),
                blockType = BlockType.LIST_ITEM,
                isHeading = false,
                isListItem = true
            )
        )
        val chapters = listOf(
            ChapterEntry("Chapter 1: Opening", 2, 0, 0),
            ChapterEntry("Chapter 2: Next", 1, 1, 1)
        )

        val written = cache.writeFullIndex(docId, "rev_1", blocks, segs, chapters, chunkSize = 1)
        assertEquals(2, written.chunkCount)
        assertEquals(2, written.totalSegments)
        assertEquals(5, written.totalWords)
        assertEquals(2, written.pageCount)

        val loadedManifest = cache.readManifest(docId, "rev_1")
        assertNotNull(loadedManifest)
        assertEquals(BlockType.HEADING, loadedManifest!!.blockTypesById["b0"])
        assertEquals(2, loadedManifest.headingLevelsById["b0"])
        assertEquals(BlockType.LIST_ITEM, loadedManifest.blockTypesById["b1"])
        assertEquals(chapters, loadedManifest.chapters)
        assertEquals(listOf(0 to 0, 1 to 1), loadedManifest.pageStartSegments)

        val loadedSegs = cache.readAllSegments(loadedManifest)
        assertNotNull(loadedSegs)
        assertEquals(segs, loadedSegs)
    }

    @Test
    fun priorityWindowPreservesGlobalTotalsAndNeverSignalsFalseCompletion() {
        val cache = ProcessedDocumentCache(tempFolder.newFolder("idx_win"))
        val docId = "doc_1200"
        val segs = (0 until 1200).map { makeSegment(docId, it, pageIdx = 0, words = 10) }
        val blocks = makeBlocks(docId, 400, pages = 1)
        val manifest = cache.writeFullIndex(docId, "rev_big", blocks, segs, emptyList(), chunkSize = 64)

        // Anchor at segment 600 (50%)
        val midRange = cache.computePriorityWindowRange(manifest, 600)
        assertEquals(585..655, midRange)
        val midSegs = cache.readSegmentRange(manifest, midRange.first, midRange.last)!!
        assertEquals(71, midSegs.size)
        assertEquals(585, midSegs.first().index)
        assertEquals(655, midSegs.last().index)
        assertTrue(midSegs.size < manifest.totalSegments)
        assertEquals(1200, manifest.totalSegments)
        assertEquals(12000, manifest.totalWords)
        val progressAtMid = 600f / manifest.totalSegments
        assertEquals(0.50f, progressAtMid, 0.001f)

        // Anchor near end (1195)
        val endRange = cache.computePriorityWindowRange(manifest, 1195)
        assertEquals(1180..1199, endRange)
        val endSegs = cache.readSegmentRange(manifest, endRange.first, endRange.last)!!
        assertEquals(1180, endSegs.first().index)
        assertEquals(1199, endSegs.last().index)
        assertTrue(endSegs.size < manifest.totalSegments)
    }

    @Test
    fun paginatedPriorityWindowCoversMinusTwoToPlusFivePages() {
        val cache = ProcessedDocumentCache(tempFolder.newFolder("idx_pg"))
        val docId = "doc_pdf"
        // 20 pages, 10 segments each = 200 segments
        val segs = (0 until 200).map { makeSegment(docId, it, pageIdx = it / 10, words = 6) }
        val blocks = makeBlocks(docId, 100, pages = 20)
        val manifest = cache.writeFullIndex(docId, "rev_pdf", blocks, segs, emptyList(), chunkSize = 32)

        assertEquals(20, manifest.pageCount)
        assertEquals(10, manifest.resolvePageForSegment(104))

        val range = cache.computePriorityWindowRange(manifest, 104)
        // Page 10 -> pages 8..15 -> segments 80..159
        assertEquals(80, range.first)
        assertEquals(159, range.last)
    }

    @Test
    fun corruptChunkAndTruncatedManifestFailSafeReturningNull() {
        val baseDir = tempFolder.newFolder("idx_corrupt")
        val cache = ProcessedDocumentCache(baseDir)
        val docId = "doc_bad"
        val segs = (0 until 100).map { makeSegment(docId, it) }
        val manifest = cache.writeFullIndex(docId, "rev_c", emptyList(), segs, emptyList(), chunkSize = 32)

        // Flip 1 byte in chunk 1
        val chunk1 = File(File(baseDir, docId), "seg_0001.bin")
        val bytes = chunk1.readBytes()
        bytes[10] = (bytes[10].toInt() xor 0xFF).toByte()
        chunk1.writeBytes(bytes)

        assertNull(cache.readSegmentRange(manifest, 0, 60))
        assertNull(cache.readAllSegments(manifest))
        // Uncorrupted chunk 0 is still readable
        assertNotNull(cache.readSegmentRange(manifest, 0, 10))

        // Truncate manifest
        val mf = File(File(baseDir, docId), "manifest.bin")
        mf.writeBytes(mf.readBytes().copyOf(12))
        assertNull(cache.readManifest(docId, "rev_c"))
    }

    @Test
    fun versionAndContentRevisionMismatchInvalidateCache() {
        val baseDir = tempFolder.newFolder("idx_ver")
        val cache = ProcessedDocumentCache(baseDir)
        val docId = "doc_ver"
        val segs = (0 until 10).map { makeSegment(docId, it) }
        cache.writeFullIndex(docId, "rev_A", emptyList(), segs, emptyList())

        // Revision mismatch rejected
        assertNull(cache.readManifest(docId, "rev_B"))
        // Matching revision accepted
        assertNotNull(cache.readManifest(docId, "rev_A"))

        // Write a manifest with an outdated PARSER_VERSION and valid CRC32
        val mf = File(File(baseDir, docId), "manifest.bin")
        val baos = java.io.ByteArrayOutputStream()
        DataOutputStream(baos).use { d ->
            d.writeInt(ProcessedDocumentCache.MAGIC)
            d.writeInt(ProcessedDocumentCache.FORMAT_VERSION)
            d.writeInt(ProcessedDocumentCache.PARSER_VERSION - 1)
            d.writeInt(ProcessedDocumentCache.SEGMENTATION_VERSION)
            d.writeUTF("rev_A")
        }
        val payload = baos.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        FileOutputStream(mf).use { out ->
            out.write(payload)
            out.write((crc ushr 24) and 0xFF)
            out.write((crc ushr 16) and 0xFF)
            out.write((crc ushr 8) and 0xFF)
            out.write(crc and 0xFF)
        }
        assertNull(cache.readManifest(docId, "rev_A"))
    }

    @Test
    fun incrementalWebContinuationPreservesEarlierChunksAndSegmentIds() {
        val baseDir = tempFolder.newFolder("idx_web")
        val cache = ProcessedDocumentCache(baseDir)
        val docId = "doc_web"

        val initialBlocks = listOf(
            DocumentBlock("s1_b0", docId, 0, BlockType.HEADING, 1, "Part One", "Part One", SourceAnchor(pageIndex = 0)),
            DocumentBlock("s1_b1", docId, 1, BlockType.PARAGRAPH, 0, "First page content sentence one.", "First page content sentence one.", SourceAnchor(pageIndex = 0))
        )
        val initialSegs = TextSegmenter.segmentBlocks(docId, initialBlocks)
        val initialChapters = ChapterExtractor.extractChapters(initialBlocks, initialSegs, minChapters = 1)
        val manifest1 = cache.writeFullIndex(docId, "rev_1", initialBlocks, initialSegs, initialChapters, chunkSize = 2)

        val chunk0Before = File(File(baseDir, docId), "seg_0000.bin").readBytes()
        assertEquals(2, initialSegs.size)

        val newBlocks = listOf(
            DocumentBlock("s2_b0", docId, 2, BlockType.HEADING, 1, "Part Two", "Part Two", SourceAnchor(pageIndex = 1)),
            DocumentBlock("s2_b1", docId, 3, BlockType.PARAGRAPH, 0, "Second page continues seamlessly here.", "Second page continues seamlessly here.", SourceAnchor(pageIndex = 1))
        )
        val appendedSegs = TextSegmenter.segmentBlocks(
            documentId = docId,
            blocks = newBlocks,
            startSegmentIndex = manifest1.totalSegments,
            startParagraphIndex = initialSegs.last().paragraphIndex + 1,
            startCharOffset = manifest1.totalCharLength + 2
        )
        assertEquals("${docId}_seg_2", appendedSegs[0].id)
        assertEquals(2, appendedSegs[0].index)
        assertTrue(appendedSegs[0].startCharOffset > initialSegs.last().endCharOffset)

        val newChapters = ChapterExtractor.extractChapters(newBlocks, appendedSegs, minChapters = 1)
        assertEquals(2, newChapters.single().segmentIndex)

        val manifest2 = cache.appendSegmentsIncremental(
            existing = manifest1,
            newBlocks = newBlocks,
            appendedSegments = appendedSegs,
            appendedChapters = newChapters,
            newContentRevision = "rev_2"
        )

        // Chunk 0 (segments 0 and 1) MUST be completely untouched byte-for-byte
        val chunk0After = File(File(baseDir, docId), "seg_0000.bin").readBytes()
        assertTrue(chunk0Before.contentEquals(chunk0After))

        assertEquals("rev_2", manifest2.contentRevision)
        assertEquals(4, manifest2.totalSegments)
        assertEquals(initialSegs.sumOf { it.wordCount } + appendedSegs.sumOf { it.wordCount }, manifest2.totalWords)
        assertEquals(2, manifest2.chapters.size)

        val all = cache.readAllSegments(manifest2)!!
        assertEquals(initialSegs.map { it.id } + appendedSegs.map { it.id }, all.map { it.id })
        assertNull(cache.readManifest(docId, "rev_1"))
        assertNotNull(cache.readManifest(docId, "rev_2"))
    }

    @Test
    fun memoryCacheRespectsByteBudgetAndProtectsPinnedDocument() {
        val mem = DocumentMemoryCache(maxBytes = 2500L)

        fun fakeDoc(id: String, bytes: Long): ProcessedDocument {
            val manifest = DocumentIndexManifest(
                documentId = id,
                contentRevision = "r1",
                parserVersion = ProcessedDocumentCache.PARSER_VERSION,
                segmentationVersion = ProcessedDocumentCache.SEGMENTATION_VERSION,
                totalSegments = 1,
                totalWords = 1,
                pageCount = 1,
                chunkSize = 64,
                chunkCount = 1,
                chapters = emptyList(),
                pageStartSegments = emptyList(),
                blockTypesById = emptyMap(),
                headingLevelsById = emptyMap(),
                totalCharLength = 10
            )
            return ProcessedDocument(id, "r1", manifest, emptyList(), emptyMap(), bytes)
        }

        mem.pin("active")
        mem.put(fakeDoc("active", 1200L))
        mem.put(fakeDoc("docB", 1000L))
        mem.put(fakeDoc("docC", 1000L)) // Total would be 3200 -> docB evicted, pinned "active" kept!

        assertNotNull(mem.get("active"))
        assertNull(mem.get("docB"))
        assertNotNull(mem.get("docC"))
        assertFalse(mem.totalCachedBytes() > 2500L)

        // trimUnpinned evicts docC but retains pinned "active"
        mem.trimUnpinned()
        assertNotNull(mem.get("active"))
        assertNull(mem.get("docC"))

        mem.unpin("active")
        mem.trimUnpinned()
        assertNull(mem.get("active"))
        assertEquals(0L, mem.totalCachedBytes())
    }

    @Test
    fun chunkBackedSegmentListAndStreamingSearchWorkAcrossManyChunks() {
        val cache = ProcessedDocumentCache(tempFolder.newFolder("idx_paged"))
        val docId = "doc_huge_sim"
        val segs = (0 until 500).map { i ->
            val base = makeSegment(docId, i, pageIdx = i / 25, words = 5)
            if (i == 412) base.copy(text = "Unique needle phrase inside chapter seventeen.") else base
        }
        val manifest = cache.writeFullIndex(docId, "rev_p", emptyList(), segs, emptyList(), chunkSize = 32)
        val paged = cache.createPagedSegmentList(manifest, maxCachedChunks = 3)
        val pagedSame = cache.createPagedSegmentList(manifest, maxCachedChunks = 3)

        assertEquals(500, paged.size)
        assertEquals(paged, pagedSame) // O(1) equality
        assertEquals(412, paged[412].index)
        assertEquals("Unique needle phrase inside chapter seventeen.", paged[412].text)
        assertEquals(0, paged[0].index)
        assertEquals(499, paged[499].index)

        // Streaming search finds exact global segment index without retaining all chunks
        val found = mutableListOf<com.kokoro.reader.document.SearchMatch>()
        cache.forEachChunk(manifest) { chunk ->
            for (s in chunk) {
                com.kokoro.reader.document.DocumentSearchEngine.appendMatchesForSegment(s, "unique needle", found, 20)
            }
            true
        }
        assertEquals(1, found.size)
        assertEquals(412, found[0].segmentIndex)
    }

    @Test
    fun imageMapSidecarRoundTripsAndHandlesMissingGracefully() {
        val cache = ProcessedDocumentCache(tempFolder.newFolder("idx_img"))
        assertTrue(cache.readImageMap("missing_doc").isEmpty())

        val imgBlock = DocumentBlock(
            id = "img_1",
            documentId = "doc_img",
            orderIndex = 3,
            type = BlockType.FIGURE,
            headingLevel = 0,
            displayText = "",
            speakableText = "",
            anchor = SourceAnchor(pageIndex = 2, rects = listOf(NormalizedRect(0.1f, 0.2f, 0.8f, 0.6f))),
            imagePath = "/tmp/fig1.png",
            captionText = "Figure 1",
            confidence = 0.95f,
            includeInSpeech = false
        )
        cache.writeImageMap("doc_img", mapOf("blk_2" to listOf(imgBlock)))
        val loaded = cache.readImageMap("doc_img")
        assertEquals(1, loaded.size)
        assertEquals(imgBlock, loaded["blk_2"]?.single())
    }
}
