package com.kokoro.reader.data.cache

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.data.model.SourceAnchor
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.data.model.WordToken
import com.kokoro.reader.document.ChapterEntry
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.AbstractList
import java.util.Collections
import java.util.LinkedHashMap
import java.util.RandomAccess
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

data class DocumentIndexManifest(
    val documentId: String,
    val contentRevision: String,
    val parserVersion: Int,
    val segmentationVersion: Int,
    val totalSegments: Int,
    val totalWords: Int,
    val pageCount: Int,
    val chunkSize: Int,
    val chunkCount: Int,
    val chapters: List<ChapterEntry>,
    val pageStartSegments: List<Pair<Int, Int>>, // (pageIndex -> firstSegmentIndex)
    val blockTypesById: Map<String, BlockType>,
    val headingLevelsById: Map<String, Int>,
    val totalCharLength: Int
) {
    fun resolvePageForSegment(segmentIndex: Int): Int =
        pageStartSegments.lastOrNull { it.second <= segmentIndex }?.first ?: 0
}

data class ProcessedDocument(
    val documentId: String,
    val contentRevision: String,
    val manifest: DocumentIndexManifest,
    val segments: List<TextSegment>,
    val imageBlocksAfterBlockId: Map<String, List<DocumentBlock>>,
    val estimatedBytes: Long,
    val isWindowOnly: Boolean = false,
    val windowStartIndex: Int = 0
)

/**
 * Byte-aware bounded in-memory LRU cache for recently opened processed documents.
 * Pinned document IDs (currently narrated / currently visible) are protected from eviction.
 */
class DocumentMemoryCache(
    private val maxBytes: Long = 16L * 1024L * 1024L // 16 MB budget
) {
    private val lock = Any()
    private val map = LinkedHashMap<String, ProcessedDocument>(8, 0.75f, true)
    private val pinnedIds = HashSet<String>()
    private var currentBytes: Long = 0L

    fun pin(documentId: String) = synchronized(lock) {
        pinnedIds.add(documentId)
    }

    fun unpin(documentId: String) = synchronized(lock) {
        pinnedIds.remove(documentId)
        evictIfNeeded()
    }

    fun get(documentId: String, expectedRevision: String? = null): ProcessedDocument? = synchronized(lock) {
        val doc = map[documentId] ?: return@synchronized null
        if (expectedRevision != null && doc.contentRevision != expectedRevision) {
            return@synchronized null
        }
        doc
    }

    fun put(doc: ProcessedDocument) = synchronized(lock) {
        val prev = map.remove(doc.documentId)
        if (prev != null) currentBytes -= prev.estimatedBytes
        if (doc.estimatedBytes <= maxBytes || pinnedIds.contains(doc.documentId)) {
            map[doc.documentId] = doc
            currentBytes += doc.estimatedBytes
            evictIfNeeded()
        }
    }

    fun remove(documentId: String) = synchronized(lock) {
        val prev = map.remove(documentId)
        if (prev != null) currentBytes -= prev.estimatedBytes
    }

    fun trimUnpinned() = synchronized(lock) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key !in pinnedIds) {
                currentBytes -= e.value.estimatedBytes
                it.remove()
            }
        }
    }

    fun totalCachedBytes(): Long = synchronized(lock) { currentBytes }

    private fun evictIfNeeded() {
        val it = map.entries.iterator()
        while (currentBytes > maxBytes && it.hasNext()) {
            val e = it.next()
            if (e.key !in pinnedIds) {
                currentBytes -= e.value.estimatedBytes
                it.remove()
            }
        }
    }
}

/**
 * Chunk-addressable, CRC32-verified binary processed-document cache.
 * - Independent of voice, pitch, speed, font, theme, or margin settings.
 * - Supports reading ONLY the priority window around a saved segment/page without
 *   deserializing the entire document.
 * - Uses atomic temp-file writes so interrupted writes never corrupt valid caches.
 * - Pure JVM (no Android dependency) for deterministic unit testing.
 */
class ProcessedDocumentCache(private val baseDir: File) {

    companion object {
        const val FORMAT_VERSION = 1
        const val MAGIC = 0x41524958 // "ARIX"
        const val PARSER_VERSION = 4
        const val SEGMENTATION_VERSION = 2
        const val DEFAULT_CHUNK_SIZE = 64

        fun estimateBytes(segments: List<TextSegment>): Long {
            var total = 1024L
            for (seg in segments) {
                total += 160L + (seg.text.length + seg.normalizedText.length) * 2L + seg.wordTokens.size * 48L + seg.rects.size * 24L
            }
            return total
        }
    }

    private val failedBuildKeys = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private fun docDir(docId: String): File = File(baseDir, docId)
    private fun manifestFile(docId: String): File = File(docDir(docId), "manifest.bin")
    private fun imageMapFile(docId: String): File = File(docDir(docId), "images.bin")
    private fun chunkFile(docId: String, chunkIdx: Int): File = File(docDir(docId), "seg_%04d.bin".format(chunkIdx))

    fun shouldSkipRebuild(docId: String, contentRevision: String): Boolean =
        failedBuildKeys.contains("$docId|$contentRevision")

    fun markBuildFailed(docId: String, contentRevision: String) {
        failedBuildKeys.add("$docId|$contentRevision")
    }

    fun clearFailedFlag(docId: String) {
        failedBuildKeys.removeIf { it.startsWith("$docId|") }
    }

    fun delete(docId: String) {
        clearFailedFlag(docId)
        docDir(docId).deleteRecursively()
    }

    fun readManifest(docId: String, expectedRevision: String? = null): DocumentIndexManifest? {
        val file = manifestFile(docId)
        if (!file.exists()) return null
        return try {
            val allBytes = file.readBytes()
            if (allBytes.size < 16) return null
            val storedCrc = readIntBE(allBytes, allBytes.size - 4).toLong() and 0xFFFFFFFFL
            val crc = CRC32().apply { update(allBytes, 0, allBytes.size - 4) }.value
            if (storedCrc != crc) return null

            DataInputStream(allBytes.inputStream(0, allBytes.size - 4)).use { d ->
                val magic = d.readInt()
                val fmt = d.readInt()
                if (magic != MAGIC || fmt != FORMAT_VERSION) return null
                val parserVer = d.readInt()
                val segVer = d.readInt()
                if (parserVer != PARSER_VERSION || segVer != SEGMENTATION_VERSION) return null
                val rev = d.readUTF()
                if (expectedRevision != null && rev != expectedRevision) return null

                val totalSegs = d.readInt()
                val totalWords = d.readInt()
                val pageCount = d.readInt()
                val chunkSize = d.readInt()
                val chunkCount = d.readInt()
                val totalChars = d.readInt()

                val chCount = d.readInt()
                val chapters = ArrayList<ChapterEntry>(chCount)
                repeat(chCount) {
                    val title = d.readUTF()
                    val level = d.readInt()
                    val segIdx = d.readInt()
                    val pageIdx = d.readInt()
                    chapters.add(ChapterEntry(title, level, segIdx, if (pageIdx >= 0) pageIdx else null))
                }

                val pgCount = d.readInt()
                val pageStarts = ArrayList<Pair<Int, Int>>(pgCount)
                repeat(pgCount) {
                    pageStarts.add(d.readInt() to d.readInt())
                }

                val btCount = d.readInt()
                val blockTypes = HashMap<String, BlockType>(btCount)
                val headingLevels = HashMap<String, Int>(btCount / 4 + 1)
                repeat(btCount) {
                    val bid = d.readUTF()
                    val typeOrd = d.readByte().toInt().coerceIn(0, BlockType.entries.lastIndex)
                    val lvl = d.readByte().toInt()
                    blockTypes[bid] = BlockType.entries[typeOrd]
                    if (lvl > 0) headingLevels[bid] = lvl
                }

                DocumentIndexManifest(
                    documentId = docId,
                    contentRevision = rev,
                    parserVersion = parserVer,
                    segmentationVersion = segVer,
                    totalSegments = totalSegs,
                    totalWords = totalWords,
                    pageCount = pageCount,
                    chunkSize = chunkSize,
                    chunkCount = chunkCount,
                    chapters = chapters,
                    pageStartSegments = pageStarts,
                    blockTypesById = blockTypes,
                    headingLevelsById = headingLevels,
                    totalCharLength = totalChars
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun writeFullIndex(
        docId: String,
        contentRevision: String,
        blocks: List<DocumentBlock>,
        segments: List<TextSegment>,
        chapters: List<ChapterEntry>,
        chunkSize: Int = DEFAULT_CHUNK_SIZE
    ): DocumentIndexManifest {
        val dir = docDir(docId).apply { mkdirs() }
        val chunkCount = if (segments.isEmpty()) 0 else ((segments.size + chunkSize - 1) / chunkSize)

        // Write chunk files atomically first
        for (c in 0 until chunkCount) {
            val from = c * chunkSize
            val to = minOf(segments.size, from + chunkSize)
            writeChunk(docId, c, segments.subList(from, to))
        }

        // Remove stale trailing chunks if document shrank
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith("seg_") && f.name.endsWith(".bin")) {
                val idx = f.name.removePrefix("seg_").removeSuffix(".bin").toIntOrNull()
                if (idx != null && idx >= chunkCount) f.delete()
            }
        }

        val pageStarts = LinkedHashMap<Int, Int>()
        var totalWords = 0
        var maxPage = -1
        for (seg in segments) {
            totalWords += seg.wordCount
            if (seg.pageIndex >= 0 && !pageStarts.containsKey(seg.pageIndex)) {
                pageStarts[seg.pageIndex] = seg.index
            }
            if (seg.pageIndex > maxPage) maxPage = seg.pageIndex
        }

        val blockTypes = HashMap<String, BlockType>(blocks.size)
        val headingLevels = HashMap<String, Int>()
        for (b in blocks) {
            blockTypes[b.id] = b.type
            if (b.headingLevel > 0) headingLevels[b.id] = b.headingLevel
        }

        val totalChars = segments.lastOrNull()?.endCharOffset ?: 0
        val manifest = DocumentIndexManifest(
            documentId = docId,
            contentRevision = contentRevision,
            parserVersion = PARSER_VERSION,
            segmentationVersion = SEGMENTATION_VERSION,
            totalSegments = segments.size,
            totalWords = totalWords,
            pageCount = (maxPage + 1).coerceAtLeast(0),
            chunkSize = chunkSize,
            chunkCount = chunkCount,
            chapters = chapters,
            pageStartSegments = pageStarts.entries.map { it.key to it.value },
            blockTypesById = blockTypes,
            headingLevelsById = headingLevels,
            totalCharLength = totalChars
        )
        writeManifest(manifest)
        clearFailedFlag(docId)
        return manifest
    }

    /**
     * Incrementally appends newly segmented webpage continuation segments without rewriting
     * unaffected earlier chunks, keeping prior segment IDs and audio cache keys intact.
     */
    fun appendSegmentsIncremental(
        existing: DocumentIndexManifest,
        newBlocks: List<DocumentBlock>,
        appendedSegments: List<TextSegment>,
        appendedChapters: List<ChapterEntry>,
        newContentRevision: String = existing.contentRevision
    ): DocumentIndexManifest {
        val docId = existing.documentId
        val chunkSize = existing.chunkSize
        val startGlobalIdx = existing.totalSegments
        val newTotal = startGlobalIdx + appendedSegments.size
        val newChunkCount = if (newTotal == 0) 0 else ((newTotal + chunkSize - 1) / chunkSize)

        if (appendedSegments.isNotEmpty()) {
            val firstTouchedChunk = startGlobalIdx / chunkSize
            val boundaryExisting = if (startGlobalIdx % chunkSize != 0 && firstTouchedChunk < existing.chunkCount) {
                readChunk(docId, firstTouchedChunk) ?: emptyList()
            } else emptyList()

            val combined = boundaryExisting + appendedSegments
            var offset = 0
            var chunkIdx = firstTouchedChunk
            while (offset < combined.size) {
                val end = minOf(combined.size, offset + chunkSize)
                writeChunk(docId, chunkIdx, combined.subList(offset, end))
                offset = end
                chunkIdx++
            }
        }

        val updatedPageStarts = LinkedHashMap<Int, Int>()
        existing.pageStartSegments.forEach { updatedPageStarts[it.first] = it.second }
        var addedWords = 0
        var maxPage = existing.pageCount - 1
        for (seg in appendedSegments) {
            addedWords += seg.wordCount
            if (seg.pageIndex >= 0 && !updatedPageStarts.containsKey(seg.pageIndex)) {
                updatedPageStarts[seg.pageIndex] = seg.index
            }
            if (seg.pageIndex > maxPage) maxPage = seg.pageIndex
        }

        val updatedTypes = HashMap(existing.blockTypesById)
        val updatedLevels = HashMap(existing.headingLevelsById)
        for (b in newBlocks) {
            updatedTypes[b.id] = b.type
            if (b.headingLevel > 0) updatedLevels[b.id] = b.headingLevel
        }

        val updated = existing.copy(
            contentRevision = newContentRevision,
            totalSegments = newTotal,
            totalWords = existing.totalWords + addedWords,
            pageCount = (maxPage + 1).coerceAtLeast(0),
            chunkCount = newChunkCount,
            chapters = existing.chapters + appendedChapters,
            pageStartSegments = updatedPageStarts.entries.map { it.key to it.value },
            blockTypesById = updatedTypes,
            headingLevelsById = updatedLevels,
            totalCharLength = appendedSegments.lastOrNull()?.endCharOffset ?: existing.totalCharLength
        )
        writeManifest(updated)
        return updated
    }

    /** Reads only the chunk files overlapping global segment range [startIdx, endIdxInclusive]. */
    fun readSegmentRange(
        manifest: DocumentIndexManifest,
        startIdx: Int,
        endIdxInclusive: Int
    ): List<TextSegment>? {
        if (manifest.totalSegments == 0) return emptyList()
        val safeStart = startIdx.coerceIn(0, manifest.totalSegments - 1)
        val safeEnd = endIdxInclusive.coerceIn(safeStart, manifest.totalSegments - 1)
        val firstChunk = safeStart / manifest.chunkSize
        val lastChunk = safeEnd / manifest.chunkSize

        val out = ArrayList<TextSegment>(safeEnd - safeStart + 1)
        for (c in firstChunk..lastChunk) {
            val chunk = readChunk(manifest.documentId, c) ?: return null
            for (seg in chunk) {
                if (seg.index in safeStart..safeEnd) {
                    out.add(seg)
                }
            }
        }
        return out
    }

    /** Reads all indexed segments sequentially in binary (zero regexes, zero JSON). */
    fun readAllSegments(manifest: DocumentIndexManifest): List<TextSegment>? {
        if (manifest.totalSegments == 0) return emptyList()
        val out = ArrayList<TextSegment>(manifest.totalSegments)
        for (c in 0 until manifest.chunkCount) {
            val chunk = readChunk(manifest.documentId, c) ?: return null
            out.addAll(chunk)
        }
        return if (out.size == manifest.totalSegments) out else null
    }

    /** Computes an adaptive priority window around [anchorSegment]. */
    fun computePriorityWindowRange(
        manifest: DocumentIndexManifest,
        anchorSegment: Int
    ): IntRange {
        if (manifest.totalSegments == 0) return IntRange.EMPTY
        val anchor = anchorSegment.coerceIn(0, manifest.totalSegments - 1)
        if (manifest.pageCount > 1 && manifest.pageStartSegments.isNotEmpty()) {
            val currentPage = manifest.pageStartSegments
                .lastOrNull { it.second <= anchor }?.first ?: 0
            val minPage = (currentPage - 2).coerceAtLeast(0)
            val maxPage = (currentPage + 5).coerceAtMost(manifest.pageCount - 1)
            val startSeg = manifest.pageStartSegments.firstOrNull { it.first >= minPage }?.second ?: 0
            val endExclusive = manifest.pageStartSegments.firstOrNull { it.first > maxPage }?.second ?: manifest.totalSegments
            val clampedEnd = (endExclusive - 1).coerceIn(startSeg, manifest.totalSegments - 1)
            // Cap excessively large single-page windows safely
            return maxOf(startSeg, anchor - 30)..minOf(clampedEnd, anchor + 140)
        }
        val start = (anchor - 15).coerceAtLeast(0)
        val end = (anchor + 55).coerceAtMost(manifest.totalSegments - 1)
        return start..end
    }

    private fun writeChunk(docId: String, chunkIdx: Int, segs: List<TextSegment>) {
        val target = chunkFile(docId, chunkIdx)
        val tmp = File(docDir(docId), "seg_%04d.bin.tmp".format(chunkIdx))
        val baos = java.io.ByteArrayOutputStream(8192)
        DataOutputStream(baos).use { d ->
            d.writeInt(MAGIC)
            d.writeInt(segs.size)
            for (s in segs) {
                d.writeUTF(s.id)
                d.writeInt(s.index)
                d.writeInt(s.paragraphIndex)
                d.writeUTF(s.text)
                d.writeUTF(s.normalizedText)
                d.writeInt(s.startCharOffset)
                d.writeInt(s.endCharOffset)
                d.writeUTF(s.blockId.orEmpty())
                d.writeInt(s.pageIndex)
                d.writeByte(s.blockType.ordinal)
                d.writeBoolean(s.isHeading)
                d.writeBoolean(s.isListItem)
                d.writeInt(s.wordTokens.size)
                for (wt in s.wordTokens) {
                    d.writeInt(wt.index)
                    d.writeUTF(wt.word)
                    d.writeInt(wt.startChar)
                    d.writeInt(wt.endChar)
                }
                d.writeInt(s.rects.size)
                for (r in s.rects) {
                    d.writeFloat(r.left)
                    d.writeFloat(r.top)
                    d.writeFloat(r.right)
                    d.writeFloat(r.bottom)
                }
            }
        }
        val payload = baos.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        BufferedOutputStream(FileOutputStream(tmp)).use { out ->
            out.write(payload)
            out.write((crc ushr 24) and 0xFF)
            out.write((crc ushr 16) and 0xFF)
            out.write((crc ushr 8) and 0xFF)
            out.write(crc and 0xFF)
        }
        tmp.renameTo(target)
    }

    private fun readChunk(docId: String, chunkIdx: Int): List<TextSegment>? {
        val file = chunkFile(docId, chunkIdx)
        if (!file.exists()) return null
        return try {
            val allBytes = BufferedInputStream(FileInputStream(file)).use { it.readBytes() }
            if (allBytes.size < 12) return null
            val storedCrc = readIntBE(allBytes, allBytes.size - 4).toLong() and 0xFFFFFFFFL
            val crc = CRC32().apply { update(allBytes, 0, allBytes.size - 4) }.value
            if (storedCrc != crc) return null

            DataInputStream(allBytes.inputStream(0, allBytes.size - 4)).use { d ->
                if (d.readInt() != MAGIC) return null
                val count = d.readInt()
                val out = ArrayList<TextSegment>(count)
                repeat(count) {
                    val id = d.readUTF()
                    val index = d.readInt()
                    val paraIdx = d.readInt()
                    val text = d.readUTF()
                    val norm = d.readUTF()
                    val startChar = d.readInt()
                    val endChar = d.readInt()
                    val blockId = d.readUTF().takeIf { it.isNotEmpty() }
                    val pageIdx = d.readInt()
                    val typeOrd = d.readByte().toInt().coerceIn(0, BlockType.entries.lastIndex)
                    val isHeading = d.readBoolean()
                    val isListItem = d.readBoolean()
                    val tokCount = d.readInt()
                    val tokens = ArrayList<WordToken>(tokCount)
                    repeat(tokCount) {
                        tokens.add(WordToken(d.readInt(), d.readUTF(), d.readInt(), d.readInt()))
                    }
                    val rectCount = d.readInt()
                    val rects = ArrayList<NormalizedRect>(rectCount)
                    repeat(rectCount) {
                        rects.add(NormalizedRect(d.readFloat(), d.readFloat(), d.readFloat(), d.readFloat()))
                    }
                    out.add(
                        TextSegment(
                            id = id,
                            documentId = docId,
                            index = index,
                            paragraphIndex = paraIdx,
                            text = text,
                            normalizedText = norm,
                            startCharOffset = startChar,
                            endCharOffset = endChar,
                            wordTokens = tokens,
                            blockId = blockId,
                            pageIndex = pageIdx,
                            rects = rects,
                            blockType = BlockType.entries[typeOrd],
                            isHeading = isHeading,
                            isListItem = isListItem
                        )
                    )
                }
                out
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeManifest(m: DocumentIndexManifest) {
        val dir = docDir(m.documentId).apply { mkdirs() }
        val target = manifestFile(m.documentId)
        val tmp = File(dir, "manifest.bin.tmp")
        val baos = java.io.ByteArrayOutputStream(4096)
        DataOutputStream(baos).use { d ->
            d.writeInt(MAGIC)
            d.writeInt(FORMAT_VERSION)
            d.writeInt(m.parserVersion)
            d.writeInt(m.segmentationVersion)
            d.writeUTF(m.contentRevision)
            d.writeInt(m.totalSegments)
            d.writeInt(m.totalWords)
            d.writeInt(m.pageCount)
            d.writeInt(m.chunkSize)
            d.writeInt(m.chunkCount)
            d.writeInt(m.totalCharLength)

            d.writeInt(m.chapters.size)
            for (ch in m.chapters) {
                d.writeUTF(ch.title)
                d.writeInt(ch.level)
                d.writeInt(ch.segmentIndex)
                d.writeInt(ch.pageIndex ?: -1)
            }
            d.writeInt(m.pageStartSegments.size)
            for ((p, s) in m.pageStartSegments) {
                d.writeInt(p)
                d.writeInt(s)
            }
            d.writeInt(m.blockTypesById.size)
            for ((bid, bt) in m.blockTypesById) {
                d.writeUTF(bid)
                d.writeByte(bt.ordinal)
                d.writeByte(m.headingLevelsById[bid] ?: 0)
            }
        }
        val payload = baos.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        BufferedOutputStream(FileOutputStream(tmp)).use { out ->
            out.write(payload)
            out.write((crc ushr 24) and 0xFF)
            out.write((crc ushr 16) and 0xFF)
            out.write((crc ushr 8) and 0xFF)
            out.write(crc and 0xFF)
        }
        tmp.renameTo(target)
    }

    /** Reads a single 64-segment chunk file by index for paged lists and streaming search. */
    fun readChunkByIndex(docId: String, chunkIdx: Int): List<TextSegment>? = readChunk(docId, chunkIdx)

    /** Streams chunks one at a time without retaining the full document in memory. */
    fun forEachChunk(manifest: DocumentIndexManifest, visitor: (List<TextSegment>) -> Boolean) {
        for (c in 0 until manifest.chunkCount) {
            val chunk = readChunk(manifest.documentId, c) ?: continue
            if (!visitor(chunk)) break
        }
    }

    /** Creates a tiny, bounded-RAM RandomAccess list backed by on-disk binary chunks. */
    fun createPagedSegmentList(
        manifest: DocumentIndexManifest,
        maxCachedChunks: Int = 12
    ): List<TextSegment> = ChunkBackedSegmentList(this, manifest, maxCachedChunks)

    /** Persists only IMAGE/FIGURE anchor blocks in a tiny optional sidecar (never reads huge block JSON on open). */
    fun writeImageMap(docId: String, imageMap: Map<String, List<DocumentBlock>>) {
        val target = imageMapFile(docId)
        if (imageMap.isEmpty()) {
            target.delete()
            return
        }
        val dir = docDir(docId).apply { mkdirs() }
        val tmp = File(dir, "images.bin.tmp")
        val baos = java.io.ByteArrayOutputStream(2048)
        DataOutputStream(baos).use { d ->
            d.writeInt(MAGIC)
            d.writeInt(FORMAT_VERSION)
            d.writeInt(imageMap.size)
            for ((afterId, blocks) in imageMap) {
                d.writeUTF(afterId)
                d.writeInt(blocks.size)
                for (b in blocks) {
                    d.writeUTF(b.id)
                    d.writeUTF(b.documentId)
                    d.writeInt(b.orderIndex)
                    d.writeByte(b.type.ordinal)
                    d.writeInt(b.headingLevel)
                    d.writeUTF(b.displayText)
                    d.writeUTF(b.speakableText)
                    d.writeInt(b.anchor.pageIndex)
                    d.writeUTF(b.anchor.resourceHref.orEmpty())
                    d.writeInt(b.anchor.rects.size)
                    for (r in b.anchor.rects) {
                        d.writeFloat(r.left)
                        d.writeFloat(r.top)
                        d.writeFloat(r.right)
                        d.writeFloat(r.bottom)
                    }
                    d.writeUTF(b.imagePath.orEmpty())
                    d.writeUTF(b.captionText.orEmpty())
                    d.writeFloat(b.confidence)
                    d.writeBoolean(b.includeInSpeech)
                }
            }
        }
        val payload = baos.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        BufferedOutputStream(FileOutputStream(tmp)).use { out ->
            out.write(payload)
            out.write((crc ushr 24) and 0xFF)
            out.write((crc ushr 16) and 0xFF)
            out.write((crc ushr 8) and 0xFF)
            out.write(crc and 0xFF)
        }
        tmp.renameTo(target)
    }

    /** Reads the tiny optional images.bin sidecar. Returns emptyMap safely if absent or corrupt. */
    fun readImageMap(docId: String): Map<String, List<DocumentBlock>> {
        val file = imageMapFile(docId)
        if (!file.exists()) return emptyMap()
        return try {
            val allBytes = BufferedInputStream(FileInputStream(file)).use { it.readBytes() }
            if (allBytes.size < 16) return emptyMap()
            val storedCrc = readIntBE(allBytes, allBytes.size - 4).toLong() and 0xFFFFFFFFL
            val crc = CRC32().apply { update(allBytes, 0, allBytes.size - 4) }.value
            if (storedCrc != crc) return emptyMap()
            DataInputStream(allBytes.inputStream(0, allBytes.size - 4)).use { d ->
                if (d.readInt() != MAGIC || d.readInt() != FORMAT_VERSION) return emptyMap()
                val entryCount = d.readInt()
                val map = LinkedHashMap<String, List<DocumentBlock>>(entryCount)
                repeat(entryCount) {
                    val afterId = d.readUTF()
                    val listSize = d.readInt()
                    val list = ArrayList<DocumentBlock>(listSize)
                    repeat(listSize) {
                        val id = d.readUTF()
                        val dId = d.readUTF()
                        val orderIdx = d.readInt()
                        val typeOrd = d.readByte().toInt().coerceIn(0, BlockType.entries.lastIndex)
                        val hLevel = d.readInt()
                        val disp = d.readUTF()
                        val spk = d.readUTF()
                        val pageIdx = d.readInt()
                        val href = d.readUTF().takeIf { it.isNotEmpty() }
                        val rCount = d.readInt()
                        val rects = ArrayList<NormalizedRect>(rCount)
                        repeat(rCount) {
                            rects.add(NormalizedRect(d.readFloat(), d.readFloat(), d.readFloat(), d.readFloat()))
                        }
                        val imgPath = d.readUTF().takeIf { it.isNotEmpty() }
                        val cap = d.readUTF().takeIf { it.isNotEmpty() }
                        val conf = d.readFloat()
                        val inc = d.readBoolean()
                        list.add(
                            DocumentBlock(
                                id = id,
                                documentId = dId,
                                orderIndex = orderIdx,
                                type = BlockType.entries[typeOrd],
                                headingLevel = hLevel,
                                displayText = disp,
                                speakableText = spk,
                                anchor = SourceAnchor(pageIdx, rects, href),
                                imagePath = imgPath,
                                captionText = cap,
                                confidence = conf,
                                includeInSpeech = inc
                            )
                        )
                    }
                    map[afterId] = list
                }
                map
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun readIntBE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
}

/**
 * Immutable, thread-safe RandomAccess List backed by binary chunks on disk.
 * Keeps at most [maxCachedChunks] (default 12 * 64 = 768 segments, ~3 MB RAM) resident,
 * allowing narration and seeking over 40,000+ segment textbooks without OOM.
 */
class ChunkBackedSegmentList(
    private val cache: ProcessedDocumentCache,
    val manifest: DocumentIndexManifest,
    private val maxCachedChunks: Int = 12
) : AbstractList<TextSegment>(), RandomAccess {

    private val lock = Any()
    private val chunkLru = object : LinkedHashMap<Int, List<TextSegment>>(maxCachedChunks + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<TextSegment>>?): Boolean =
            size > maxCachedChunks
    }

    override val size: Int
        get() = manifest.totalSegments

    override fun get(index: Int): TextSegment {
        if (index < 0 || index >= manifest.totalSegments) {
            throw IndexOutOfBoundsException("Index $index out of bounds for length ${manifest.totalSegments}")
        }
        val chunkIdx = index / manifest.chunkSize
        val chunk = synchronized(lock) {
            chunkLru[chunkIdx]
        } ?: cache.readChunkByIndex(manifest.documentId, chunkIdx)?.also { loaded ->
            synchronized(lock) {
                chunkLru[chunkIdx] = loaded
            }
        }
        if (chunk != null) {
            val expectedLocal = index - chunkIdx * manifest.chunkSize
            val candidate = chunk.getOrNull(expectedLocal)
            if (candidate != null && candidate.index == index) return candidate
            chunk.firstOrNull { it.index == index }?.let { return it }
        }
        // Safe non-speakable placeholder prevents crash if a single chunk file is missing/corrupt
        return TextSegment(
            id = "${manifest.documentId}_seg_$index",
            documentId = manifest.documentId,
            index = index,
            paragraphIndex = index,
            text = "",
            normalizedText = "",
            startCharOffset = 0,
            endCharOffset = 0,
            wordTokens = emptyList(),
            pageIndex = manifest.resolvePageForSegment(index)
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other is ChunkBackedSegmentList) {
            return manifest.documentId == other.manifest.documentId &&
                manifest.contentRevision == other.manifest.contentRevision &&
                manifest.totalSegments == other.manifest.totalSegments &&
                manifest.chunkCount == other.manifest.chunkCount
        }
        return false
    }

    override fun hashCode(): Int {
        var r = manifest.documentId.hashCode()
        r = 31 * r + manifest.contentRevision.hashCode()
        r = 31 * r + manifest.totalSegments
        r = 31 * r + manifest.chunkCount
        return r
    }
}
