package com.kokoro.reader.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import com.kokoro.reader.BuildConfig
import com.kokoro.reader.data.cache.DocumentIndexManifest
import com.kokoro.reader.data.cache.DocumentMemoryCache
import com.kokoro.reader.data.cache.ProcessedDocument
import com.kokoro.reader.data.cache.ProcessedDocumentCache
import com.kokoro.reader.data.db.AppDatabase
import com.kokoro.reader.data.db.BookmarkEntity
import com.kokoro.reader.data.db.DocumentEntity
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.Bookmark
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.model.DocumentType
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.data.model.SourceAnchor
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.document.ChapterExtractor
import com.kokoro.reader.document.DocumentSearchEngine
import com.kokoro.reader.document.DocxExtractor
import com.kokoro.reader.document.EpubExtractor
import com.kokoro.reader.document.OcrProcessor
import com.kokoro.reader.document.ParagraphRepairer
import com.kokoro.reader.document.PdfExtractor
import com.kokoro.reader.document.SearchMatch
import com.kokoro.reader.document.TextSegmenter
import com.kokoro.reader.util.SingleFlightExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

class DocumentRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val defaultVoiceIdProvider: suspend () -> String = { KokoroVoice.DEFAULT_VOICE_ID }
) {
    private val documentsDir = File(context.filesDir, "documents").apply { mkdirs() }
    private val textDir = File(context.filesDir, "text_content").apply { mkdirs() }
    private val blocksDir = File(context.filesDir, "blocks").apply { mkdirs() }
    private val imagesDir = File(context.filesDir, "doc_images").apply { mkdirs() }
    private val coversDir = File(context.filesDir, "doc_covers").apply { mkdirs() }
    companion object {
        /** Documents above this segment count stay chunk-backed in RAM to prevent OOM on large books. */
        const val FULL_LOAD_SEGMENT_THRESHOLD = 4000
    }

    private val webSessionsDir = File(context.filesDir, "web_sessions").apply { mkdirs() }
    private val webTempDir = File(context.cacheDir, "web_temp").apply { mkdirs() }
    private val processedCache = ProcessedDocumentCache(File(context.filesDir, "doc_index").apply { mkdirs() })
    private val memoryCache = DocumentMemoryCache(maxBytes = 16L * 1024L * 1024L)
    private val openSingleFlight = SingleFlightExecutor()
    private val webContinuationMutex = Mutex()
    private val repositoryScope = CoroutineScope(Dispatchers.IO)

    fun pinActiveDocument(documentId: String) = memoryCache.pin(documentId)
    fun unpinDocument(documentId: String) = memoryCache.unpin(documentId)
    fun trimMemoryCache() = memoryCache.trimUnpinned()

    private fun openDiag(msg: String) {
        if (BuildConfig.DEBUG) {
            Log.d("OpenDiag", msg)
        }
    }

    private fun contentRevisionFor(doc: DocumentItem): String =
        "${doc.contentHash?.takeIf { it.isNotBlank() } ?: doc.id}_s${doc.totalSegments}_w${doc.wordCount}_b${doc.fileSizeBytes}"

    private fun buildImageMap(blocks: List<DocumentBlock>): Map<String, List<DocumentBlock>> {
        val map = mutableMapOf<String, MutableList<DocumentBlock>>()
        var lastSpeakableBlockId = ""
        for (b in blocks) {
            if (b.type == BlockType.IMAGE || b.type == BlockType.FIGURE) {
                map.getOrPut(lastSpeakableBlockId) { mutableListOf() }.add(b)
            } else if (b.includeInSpeech && b.speakableText.isNotBlank()) {
                lastSpeakableBlockId = b.id
            }
        }
        return map
    }

    private fun indexDocumentEagerly(
        doc: DocumentItem,
        blocks: List<DocumentBlock>,
        segments: List<TextSegment>
    ) {
        try {
            val chapters = ChapterExtractor.extractChapters(blocks, segments)
            val rev = contentRevisionFor(doc)
            val imageMap = buildImageMap(blocks)
            processedCache.writeFullIndex(doc.id, rev, blocks, segments, chapters)
            processedCache.writeImageMap(doc.id, imageMap)
            if (segments.size <= FULL_LOAD_SEGMENT_THRESHOLD) {
                val fullDoc = ProcessedDocument(
                    documentId = doc.id,
                    contentRevision = rev,
                    manifest = processedCache.readManifest(doc.id, rev) ?: return,
                    segments = segments,
                    imageBlocksAfterBlockId = imageMap,
                    estimatedBytes = ProcessedDocumentCache.estimateBytes(segments),
                    isWindowOnly = false,
                    windowStartIndex = 0
                )
                memoryCache.put(fullDoc)
            }
        } catch (_: Exception) {
            // Index persistence is a performance optimization; never block import on cache failure.
        }
    }

    /** Fast manifest-only lookup for Original PDF page positioning (<1 ms typical). */
    suspend fun readCachedManifest(doc: DocumentItem): DocumentIndexManifest? = withContext(Dispatchers.IO) {
        val rev = contentRevisionFor(doc)
        memoryCache.get(doc.id, rev)?.manifest ?: processedCache.readManifest(doc.id, rev)
    }

    /**
     * Opens the document's priority window around [anchorSegment] with TRUE global totals,
     * chapters, page mappings, and styling metadata. Never rebuilds unchanged documents.
     */
    suspend fun openDocumentPriorityWindow(
        doc: DocumentItem,
        anchorSegment: Int
    ): ProcessedDocument = withContext(Dispatchers.IO) {
        val t0 = SystemClock.elapsedRealtime()
        val rev = contentRevisionFor(doc)

        // 1. In-memory LRU hit (instant)
        memoryCache.get(doc.id, rev)?.let { cached ->
            openDiag("mem_hit id=${doc.id} segs=${cached.segments.size}/${cached.manifest.totalSegments} ms=${SystemClock.elapsedRealtime() - t0}")
            return@withContext cached
        }

        // 2. Single-flight disk manifest + priority chunk window read
        openSingleFlight.execute("open_win_${doc.id}_$rev") {
            memoryCache.get(doc.id, rev)?.let { return@execute it }

            val manifest = processedCache.readManifest(doc.id, rev)
            if (manifest != null) {
                val range = processedCache.computePriorityWindowRange(manifest, anchorSegment)
                val isWindowOnly = range.first > 0 || range.last < manifest.totalSegments - 1
                val segs = if (isWindowOnly) {
                    processedCache.readSegmentRange(manifest, range.first, range.last)
                } else {
                    processedCache.readAllSegments(manifest)
                }
                if (segs != null && (segs.isNotEmpty() || manifest.totalSegments == 0)) {
                    // NEVER parse the giant blocks/*.json file on open; use only the tiny optional images.bin sidecar!
                    val imageMap = processedCache.readImageMap(doc.id)
                    val result = ProcessedDocument(
                        documentId = doc.id,
                        contentRevision = rev,
                        manifest = manifest,
                        segments = segs,
                        imageBlocksAfterBlockId = imageMap,
                        estimatedBytes = ProcessedDocumentCache.estimateBytes(segs),
                        isWindowOnly = isWindowOnly,
                        windowStartIndex = if (segs.isEmpty()) 0 else segs.first().index
                    )
                    if (!isWindowOnly && manifest.totalSegments <= FULL_LOAD_SEGMENT_THRESHOLD) {
                        memoryCache.put(result)
                    }
                    openDiag(
                        "disk_hit id=${doc.id} win=${segs.size}/${manifest.totalSegments} " +
                            "chunks=${if (isWindowOnly) "partial" else "all"} ms=${SystemClock.elapsedRealtime() - t0}"
                    )
                    return@execute result
                }
            }

            // 3. Cache miss / corrupt / version mismatch: rebuild once safely
            buildAndPersistFullDocument(doc, rev, t0)
        }
    }

    /**
     * Loads the complete indexed segment list (from memory cache or sequential binary chunks),
     * guaranteed complete for NarrationCoordinator binding, full-document search, and page jumps.
     */
    suspend fun loadFullProcessedDocument(
        doc: DocumentItem,
        manifestHint: DocumentIndexManifest? = null
    ): ProcessedDocument = withContext(Dispatchers.IO) {
        val t0 = SystemClock.elapsedRealtime()
        val rev = contentRevisionFor(doc)
        memoryCache.get(doc.id, rev)?.takeIf { !it.isWindowOnly }?.let { return@withContext it }

        openSingleFlight.execute("open_full_${doc.id}_$rev") {
            memoryCache.get(doc.id, rev)?.takeIf { !it.isWindowOnly }?.let { return@execute it }

            val manifest = manifestHint?.takeIf { it.contentRevision == rev }
                ?: processedCache.readManifest(doc.id, rev)
            if (manifest != null) {
                val allSegs = processedCache.readAllSegments(manifest)
                if (allSegs != null) {
                    // Use only the tiny optional images.bin sidecar (avoids 25+ MB JSON parse OOM)
                    val imageMap = processedCache.readImageMap(doc.id)
                    val fullDoc = ProcessedDocument(
                        documentId = doc.id,
                        contentRevision = rev,
                        manifest = manifest,
                        segments = allSegs,
                        imageBlocksAfterBlockId = imageMap,
                        estimatedBytes = ProcessedDocumentCache.estimateBytes(allSegs),
                        isWindowOnly = false,
                        windowStartIndex = 0
                    )
                    if (manifest.totalSegments <= FULL_LOAD_SEGMENT_THRESHOLD) {
                        memoryCache.put(fullDoc)
                    }
                    openDiag("full_bin id=${doc.id} segs=${allSegs.size} ms=${SystemClock.elapsedRealtime() - t0}")
                    return@execute fullDoc
                }
            }

            buildAndPersistFullDocument(doc, rev, t0)
        }
    }

    /** Returns a bounded-memory chunk-backed List<TextSegment> for huge books. */
    fun createPagedSegmentList(manifest: DocumentIndexManifest): List<TextSegment> =
        processedCache.createPagedSegmentList(manifest, maxCachedChunks = 12)

    /** Streams binary chunks 64 segments at a time during search so huge books never OOM. */
    suspend fun searchIndexedDocument(
        manifest: DocumentIndexManifest,
        rawQuery: String,
        maxMatches: Int = 250
    ): List<SearchMatch> = withContext(Dispatchers.IO) {
        val qLower = DocumentSearchEngine.normalizeQuery(rawQuery)
        if (qLower.length < 2) return@withContext emptyList()
        val matches = mutableListOf<SearchMatch>()
        processedCache.forEachChunk(manifest) { chunk ->
            for (seg in chunk) {
                DocumentSearchEngine.appendMatchesForSegment(seg, qLower, matches, maxMatches)
                if (matches.size >= maxMatches) return@forEachChunk false
            }
            true
        }
        matches
    }

    suspend fun loadSegmentRange(
        manifest: DocumentIndexManifest,
        startIdx: Int,
        endIdxInclusive: Int
    ): List<TextSegment>? = withContext(Dispatchers.IO) {
        processedCache.readSegmentRange(manifest, startIdx, endIdxInclusive)
    }

    private suspend fun buildAndPersistFullDocument(
        doc: DocumentItem,
        rev: String,
        t0: Long
    ): ProcessedDocument {
        val blocks = loadBlocksRaw(doc.id, doc)
        val segments = if (blocks.isNotEmpty()) {
            TextSegmenter.segmentBlocks(doc.id, blocks)
        } else {
            val textFile = File(textDir, "${doc.id}.txt")
            if (textFile.exists()) TextSegmenter.segmentDocument(doc.id, textFile.readText(Charsets.UTF_8))
            else emptyList()
        }
        val chapters = ChapterExtractor.extractChapters(blocks, segments)
        val imageMap = buildImageMap(blocks)

        val manifest = if (!processedCache.shouldSkipRebuild(doc.id, rev)) {
            try {
                processedCache.writeFullIndex(doc.id, rev, blocks, segments, chapters).also {
                    processedCache.writeImageMap(doc.id, imageMap)
                }
            } catch (_: Exception) {
                processedCache.markBuildFailed(doc.id, rev)
                null
            }
        } else {
            null
        } ?: run {
            val pageStarts = LinkedHashMap<Int, Int>()
            var totalWords = 0
            var maxPage = -1
            for (s in segments) {
                totalWords += s.wordCount
                if (s.pageIndex >= 0 && !pageStarts.containsKey(s.pageIndex)) pageStarts[s.pageIndex] = s.index
                if (s.pageIndex > maxPage) maxPage = s.pageIndex
            }
            val blockTypes = HashMap<String, BlockType>(blocks.size)
            val headingLevels = HashMap<String, Int>()
            for (b in blocks) {
                blockTypes[b.id] = b.type
                if (b.headingLevel > 0) headingLevels[b.id] = b.headingLevel
            }
            DocumentIndexManifest(
                documentId = doc.id,
                contentRevision = rev,
                parserVersion = ProcessedDocumentCache.PARSER_VERSION,
                segmentationVersion = ProcessedDocumentCache.SEGMENTATION_VERSION,
                totalSegments = segments.size,
                totalWords = totalWords,
                pageCount = (maxPage + 1).coerceAtLeast(0),
                chunkSize = ProcessedDocumentCache.DEFAULT_CHUNK_SIZE,
                chunkCount = 0,
                chapters = chapters,
                pageStartSegments = pageStarts.entries.map { it.key to it.value },
                blockTypesById = blockTypes,
                headingLevelsById = headingLevels,
                totalCharLength = segments.lastOrNull()?.endCharOffset ?: 0
            )
        }

        val fullDoc = ProcessedDocument(
            documentId = doc.id,
            contentRevision = rev,
            manifest = manifest,
            segments = segments,
            imageBlocksAfterBlockId = imageMap,
            estimatedBytes = ProcessedDocumentCache.estimateBytes(segments),
            isWindowOnly = false,
            windowStartIndex = 0
        )
        memoryCache.put(fullDoc)
        openDiag("rebuilt id=${doc.id} segs=${segments.size} ms=${SystemClock.elapsedRealtime() - t0}")
        return fullDoc
    }

    private val _documents = MutableStateFlow<List<DocumentItem>>(emptyList())
    val allDocumentsFlow: Flow<List<DocumentItem>> = _documents.asStateFlow()

    private val _bookmarks = MutableStateFlow<Map<String, List<Bookmark>>>(emptyMap())

    init {
        repositoryScope.launch {
            refreshDocuments()
        }
    }

    suspend fun refreshDocuments() = withContext(Dispatchers.IO) {
        val entities = database.documentDao().allDocuments
        _documents.value = entities.map { it.toDomain() }
    }

    fun searchDocumentsFlow(query: String): Flow<List<DocumentItem>> =
        _documents.map { list ->
            if (query.isBlank()) list
            else list.filter {
                it.title.contains(query, ignoreCase = true) ||
                    (it.author?.contains(query, ignoreCase = true) == true)
            }
        }

    suspend fun getDocumentById(id: String): DocumentItem? = withContext(Dispatchers.IO) {
        database.documentDao().getDocumentById(id)?.toDomain()
    }

    suspend fun savePastedText(title: String, text: String): DocumentItem = withContext(Dispatchers.IO) {
        val contentHash = sha256(text.toByteArray(Charsets.UTF_8))
        val existing = database.documentDao().getDocumentByContentHash(contentHash)
        if (existing != null) {
            return@withContext existing.toDomain()
        }

        val id = UUID.randomUUID().toString()
        val textFile = File(textDir, "$id.txt")
        textFile.writeText(text, Charsets.UTF_8)

        val blocks = text.split(Regex("""\r?\n\s*\r?\n"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapIndexed { idx, para ->
                DocumentBlock(
                    id = "${id}_txt_$idx",
                    documentId = id,
                    orderIndex = idx,
                    type = BlockType.PARAGRAPH,
                    displayText = para,
                    speakableText = para,
                    anchor = SourceAnchor()
                )
            }
        saveBlocks(id, blocks)
        File(blocksDir, "$id.v3").writeText("3")

        val segments = TextSegmenter.segmentBlocks(id, blocks)
        val totalWords = segments.sumOf { it.wordCount }

        val document = DocumentItem(
            id = id,
            title = if (title.isNotBlank()) title.trim() else "Pasted Text",
            type = DocumentType.TEXT,
            filePath = textFile.absolutePath,
            uriString = null,
            totalSegments = segments.size,
            currentSegmentIndex = 0,
            progress = 0f,
            createdAt = System.currentTimeMillis(),
            lastOpenedAt = System.currentTimeMillis(),
            fileSizeBytes = textFile.length(),
            contentHash = contentHash,
            wordCount = totalWords,
            lastVoiceId = defaultVoiceIdProvider()
        )

        database.documentDao().insertDocument(DocumentEntity.fromDomain(document))
        indexDocumentEagerly(document, blocks, segments)
        refreshDocuments()
        document
    }

    suspend fun importOcrFromBitmap(bitmap: Bitmap, title: String = "Scanned Text"): Result<DocumentItem> =
        withContext(Dispatchers.IO) {
            try {
                val docId = UUID.randomUUID().toString()
                val blocks = OcrProcessor.recognizeBitmapBlocks(bitmap, docId, 0, 0)
                val extracted = blocks.joinToString("\n\n") { it.displayText }.trim()
                if (extracted.isBlank()) {
                    return@withContext Result.failure(IllegalStateException("No readable text found in scanned image."))
                }

                val textFile = File(textDir, "$docId.txt")
                textFile.writeText(extracted, Charsets.UTF_8)
                saveBlocks(docId, blocks)
                File(blocksDir, "$docId.v3").writeText("3")
                val segments = TextSegmenter.segmentBlocks(docId, blocks)
                val contentHash = sha256(extracted.toByteArray(Charsets.UTF_8))

                val doc = DocumentItem(
                    id = docId,
                    title = title,
                    type = DocumentType.TEXT,
                    filePath = textFile.absolutePath,
                    totalSegments = segments.size,
                    createdAt = System.currentTimeMillis(),
                    lastOpenedAt = System.currentTimeMillis(),
                    fileSizeBytes = textFile.length(),
                    contentHash = contentHash,
                    wordCount = segments.sumOf { it.wordCount },
                    lastVoiceId = defaultVoiceIdProvider()
                )
                database.documentDao().insertDocument(DocumentEntity.fromDomain(doc))
                indexDocumentEagerly(doc, blocks, segments)
                refreshDocuments()
                Result.success(doc)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun importOcrFromImageUri(uri: Uri): Result<DocumentItem> = withContext(Dispatchers.IO) {
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return@withContext Result.failure(IllegalStateException("Could not open image stream."))
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: return@withContext Result.failure(IllegalStateException("Could not decode image."))
            try {
                val name = queryDisplayName(uri)?.substringBeforeLast('.') ?: "Scanned Page"
                importOcrFromBitmap(bmp, name)
            } finally {
                bmp.recycle()
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun importDocumentFromUri(uri: Uri): Result<DocumentItem> = withContext(Dispatchers.IO) {
        try {
            val fileName = queryDisplayName(uri) ?: "Imported Document_${System.currentTimeMillis() / 1000}"
            val docId = UUID.randomUUID().toString()

            val type = when {
                fileName.endsWith(".pdf", ignoreCase = true) -> DocumentType.PDF
                fileName.endsWith(".docx", ignoreCase = true) -> DocumentType.DOCX
                fileName.endsWith(".epub", ignoreCase = true) -> DocumentType.EPUB
                fileName.endsWith(".doc", ignoreCase = true) -> {
                    return@withContext Result.failure(
                        IllegalArgumentException("Legacy binary .doc files are not supported. Please convert the document to .docx or .pdf.")
                    )
                }
                else -> DocumentType.TEXT
            }

            val ext = when (type) {
                DocumentType.PDF -> ".pdf"
                DocumentType.DOCX -> ".docx"
                DocumentType.EPUB -> ".epub"
                DocumentType.WEB -> ".txt"
                DocumentType.TEXT -> ".txt"
            }
            val privateFile = File(documentsDir, "$docId$ext")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(privateFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return@withContext Result.failure(IllegalStateException("Could not open stream for selected document."))

            // Content SHA-256 deduplication so re-opening the same file doesn't duplicate library rows
            val fileHash = sha256File(privateFile)
            val existing = database.documentDao().getDocumentByContentHash(fileHash)
            if (existing != null) {
                privateFile.delete()
                return@withContext Result.success(existing.toDomain())
            }

            if (type == DocumentType.DOCX) {
                val header = ByteArray(8)
                privateFile.inputStream().use { it.read(header) }
                if (DocxExtractor.isLegacyDocFormat(header)) {
                    privateFile.delete()
                    return@withContext Result.failure(
                        IllegalArgumentException("This file is in legacy binary .doc format (renamed to .docx). Please convert it to standard DOCX.")
                    )
                }
            }

            val docImageDir = File(imagesDir, docId)
            var extractedTitle: String? = null
            var extractedAuthor: String? = null
            val blocks: List<DocumentBlock>
            val extractedText: String

            when (type) {
                DocumentType.PDF -> {
                    PdfExtractor.init(context)
                    val res = PdfExtractor.extractBlocks(privateFile, docId, enableOcrFallback = true)
                    blocks = res.blocks
                    extractedText = res.plainText
                }
                DocumentType.DOCX -> {
                    val res = privateFile.inputStream().use { stream ->
                        DocxExtractor.extractBlocks(stream, docId, docImageDir)
                    }
                    blocks = res.blocks
                    extractedText = res.plainText
                }
                DocumentType.EPUB -> {
                    val res = privateFile.inputStream().use { stream ->
                        EpubExtractor.extract(stream, docId, docImageDir)
                    }
                    extractedTitle = res.title
                    extractedAuthor = res.author
                    blocks = res.blocks
                    extractedText = res.plainText
                }
                DocumentType.TEXT, DocumentType.WEB -> {
                    val raw = privateFile.readText(Charsets.UTF_8)
                    extractedText = raw
                    blocks = raw.split(Regex("""\r?\n\s*\r?\n"""))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .mapIndexed { idx, para ->
                            DocumentBlock(
                                id = "${docId}_txt_$idx",
                                documentId = docId,
                                orderIndex = idx,
                                type = BlockType.PARAGRAPH,
                                displayText = para,
                                speakableText = para,
                                anchor = SourceAnchor()
                            )
                        }
                }
            }

            if (extractedText.isBlank() && blocks.none { it.speakableText.isNotBlank() }) {
                privateFile.delete()
                return@withContext Result.failure(
                    IllegalStateException("No readable text could be extracted from this document.")
                )
            }

            val textFile = File(textDir, "$docId.txt")
            textFile.writeText(extractedText, Charsets.UTF_8)
            saveBlocks(docId, blocks)
            File(blocksDir, "$docId.v3").writeText("3")
            if (type == DocumentType.PDF) {
                File(blocksDir, "$docId.v4").writeText("4")
            }

            val segments = TextSegmenter.segmentBlocks(docId, blocks)
            val totalWords = segments.sumOf { it.wordCount }
            val cleanTitle = extractedTitle?.takeIf { it.isNotBlank() } ?: fileName.substringBeforeLast(".")

            val document = DocumentItem(
                id = docId,
                title = cleanTitle,
                type = type,
                filePath = privateFile.absolutePath,
                uriString = uri.toString(),
                totalSegments = segments.size,
                currentSegmentIndex = 0,
                progress = 0f,
                createdAt = System.currentTimeMillis(),
                lastOpenedAt = System.currentTimeMillis(),
                fileSizeBytes = privateFile.length(),
                author = extractedAuthor,
                contentHash = fileHash,
                wordCount = totalWords,
                lastVoiceId = defaultVoiceIdProvider()
            )

            database.documentDao().insertDocument(DocumentEntity.fromDomain(document))
            indexDocumentEagerly(document, blocks, segments)
            refreshDocuments()
            Result.success(document)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun loadDocumentBlocks(documentId: String): List<DocumentBlock> = withContext(Dispatchers.IO) {
        val doc = getDocumentById(documentId)
        loadBlocksRaw(documentId, doc)
    }

    private suspend fun loadBlocksRaw(documentId: String, doc: DocumentItem?): List<DocumentBlock> {
        val blocksFile = File(blocksDir, "$documentId.json")
        val v3Marker = File(blocksDir, "$documentId.v3")
        val v4Marker = File(blocksDir, "$documentId.v4")
        val isCacheFresh = if (doc?.type == DocumentType.PDF) {
            blocksFile.exists() && v4Marker.exists()
        } else {
            blocksFile.exists() && v3Marker.exists()
        }
        if (isCacheFresh) {
            try {
                return parseBlocksJson(blocksFile.readText(Charsets.UTF_8))
            } catch (_: Exception) {}
        }

        // Safe parser upgrade for previously imported PDFs when original file is still present
        if (doc?.type == DocumentType.PDF && doc.filePath.isNotBlank()) {
            val origPdf = File(doc.filePath)
            if (origPdf.exists()) {
                try {
                    val extracted = PdfExtractor.extractBlocks(origPdf, documentId, enableOcrFallback = true)
                    if (extracted.blocks.isNotEmpty()) {
                        saveBlocks(documentId, extracted.blocks)
                        v3Marker.writeText("3")
                        v4Marker.writeText("4")
                        return extracted.blocks
                    }
                } catch (_: Exception) {}
            }
        }

        if (blocksFile.exists()) {
            try {
                val raw = parseBlocksJson(blocksFile.readText(Charsets.UTF_8))
                val repaired = ParagraphRepairer.repairBlocks(raw)
                saveBlocks(documentId, repaired)
                v3Marker.writeText("3")
                return repaired
            } catch (_: Exception) {}
        }
        // Legacy fallback for documents imported before structured blocks were persisted
        val textFile = File(textDir, "$documentId.txt")
        if (!textFile.exists()) return emptyList()
        val text = textFile.readText(Charsets.UTF_8)
        val legacyBlocks = text.split(Regex("""\r?\n\s*\r?\n"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapIndexed { idx, para ->
                DocumentBlock(
                    id = "${documentId}_legacy_$idx",
                    documentId = documentId,
                    orderIndex = idx,
                    type = BlockType.PARAGRAPH,
                    displayText = para,
                    speakableText = para,
                    anchor = SourceAnchor()
                )
            }
        val repaired = ParagraphRepairer.repairBlocks(legacyBlocks)
        saveBlocks(documentId, repaired)
        v3Marker.writeText("3")
        return repaired
    }

    suspend fun loadDocumentSegments(documentId: String): List<TextSegment> = withContext(Dispatchers.IO) {
        val doc = getDocumentById(documentId)
        if (doc != null) {
            return@withContext loadFullProcessedDocument(doc).segments
        }
        val textFile = File(textDir, "$documentId.txt")
        if (!textFile.exists()) return@withContext emptyList()
        TextSegmenter.segmentDocument(documentId, textFile.readText(Charsets.UTF_8))
    }

    suspend fun updateReadingProgress(documentId: String, segmentIndex: Int, wordIndex: Int, totalSegments: Int) = withContext(Dispatchers.IO) {
        val progress = if (totalSegments > 0) (segmentIndex.toFloat() / totalSegments).coerceIn(0f, 1f) else 0f
        database.documentDao().updateReadingProgress(
            documentId,
            segmentIndex,
            wordIndex,
            progress,
            System.currentTimeMillis()
        )
        refreshDocuments()
    }

    suspend fun setArchived(documentId: String, archived: Boolean) = withContext(Dispatchers.IO) {
        database.documentDao().setArchived(documentId, archived)
        refreshDocuments()
    }

    suspend fun setCollection(documentId: String, collectionName: String?) = withContext(Dispatchers.IO) {
        database.documentDao().setCollection(documentId, collectionName)
        refreshDocuments()
    }

    suspend fun updateDocumentVoice(documentId: String, voiceId: String) = withContext(Dispatchers.IO) {
        database.documentDao().updateLastVoice(documentId, voiceId)
        refreshDocuments()
    }

    suspend fun saveExtractedWebArticle(
        article: com.kokoro.reader.web.ExtractedWebArticle
    ): DocumentItem = withContext(Dispatchers.IO) {
        val canonicalOrSource = article.canonicalUrl ?: article.sourceUrl
        val existingByUrl = database.documentDao().getDocumentBySourceUrl(canonicalOrSource)
            ?: database.documentDao().getDocumentBySourceUrl(article.sourceUrl)
        if (existingByUrl != null) {
            return@withContext existingByUrl.toDomain()
        }

        val contentHash = sha256(article.plainText.toByteArray(Charsets.UTF_8))
        val existingByHash = database.documentDao().getDocumentByContentHash(contentHash)
        if (existingByHash != null) {
            return@withContext existingByHash.toDomain()
        }

        val docId = article.blocks.firstOrNull()?.documentId?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val textFile = File(textDir, "$docId.txt")
        textFile.writeText(article.plainText, Charsets.UTF_8)
        saveBlocks(docId, article.blocks)
        File(blocksDir, "$docId.v3").writeText("3")

        val segments = TextSegmenter.segmentBlocks(docId, article.blocks)
        val totalWords = segments.sumOf { it.wordCount }

        val document = DocumentItem(
            id = docId,
            title = article.title,
            type = DocumentType.WEB,
            filePath = textFile.absolutePath,
            uriString = article.sourceUrl,
            totalSegments = segments.size,
            currentSegmentIndex = 0,
            progress = 0f,
            createdAt = System.currentTimeMillis(),
            lastOpenedAt = System.currentTimeMillis(),
            fileSizeBytes = textFile.length(),
            author = article.author,
            contentHash = contentHash,
            wordCount = totalWords,
            sourceUrl = article.sourceUrl,
            canonicalUrl = article.canonicalUrl,
            websiteName = article.websiteName,
            publicationDate = article.publicationDate,
            coverImagePath = null,
            isAcademicPaper = article.isAcademicPaper,
            lastVoiceId = defaultVoiceIdProvider()
        )

        database.documentDao().insertDocument(DocumentEntity.fromDomain(document))
        indexDocumentEagerly(document, article.blocks, segments)
        refreshDocuments()

        // Fetch and persist representative cover asynchronously so text import never blocks or fails
        if (article.coverCandidates.isNotEmpty()) {
            repositoryScope.launch {
                val savedCover = com.kokoro.reader.web.CoverExtractor.downloadAndSaveCover(
                    candidates = article.coverCandidates,
                    coversDir = coversDir,
                    documentId = docId
                )
                if (savedCover != null) {
                    database.documentDao().updateCoverImagePath(docId, savedCover)
                    refreshDocuments()
                }
            }
        }
        document
    }

    suspend fun importWebUrl(
        rawUrl: String,
        isCancelled: () -> Boolean = { false }
    ): com.kokoro.reader.web.WebImportResult = withContext(Dispatchers.IO) {
        val docId = UUID.randomUUID().toString()
        val result = com.kokoro.reader.web.WebImporter.fetchAndExtract(
            rawUrl = rawUrl,
            documentId = docId,
            tempPdfDir = webTempDir,
            isCancelled = isCancelled
        )
        result
    }

    suspend fun importDownloadedPdf(
        tempPdf: File,
        suggestedName: String,
        sourceUrl: String?
    ): Result<DocumentItem> = withContext(Dispatchers.IO) {
        try {
            val fileHash = sha256File(tempPdf)
            val existing = database.documentDao().getDocumentByContentHash(fileHash)
            if (existing != null) {
                tempPdf.delete()
                return@withContext Result.success(existing.toDomain())
            }
            val docId = UUID.randomUUID().toString()
            val privateFile = File(documentsDir, "$docId.pdf")
            tempPdf.copyTo(privateFile, overwrite = true)
            tempPdf.delete()

            PdfExtractor.init(context)
            val res = PdfExtractor.extractBlocks(privateFile, docId, enableOcrFallback = true)
            if (res.plainText.isBlank() && res.blocks.none { it.speakableText.isNotBlank() }) {
                privateFile.delete()
                return@withContext Result.failure(IllegalStateException("No readable text could be extracted from this PDF."))
            }

            val textFile = File(textDir, "$docId.txt")
            textFile.writeText(res.plainText, Charsets.UTF_8)
            saveBlocks(docId, res.blocks)
            File(blocksDir, "$docId.v3").writeText("3")
            File(blocksDir, "$docId.v4").writeText("4")

            val segments = TextSegmenter.segmentBlocks(docId, res.blocks)
            val cleanTitle = suggestedName.substringBeforeLast('.').replace('_', ' ').ifBlank { "Imported PDF" }
            val doc = DocumentItem(
                id = docId,
                title = cleanTitle,
                type = DocumentType.PDF,
                filePath = privateFile.absolutePath,
                uriString = sourceUrl,
                totalSegments = segments.size,
                createdAt = System.currentTimeMillis(),
                lastOpenedAt = System.currentTimeMillis(),
                fileSizeBytes = privateFile.length(),
                contentHash = fileHash,
                wordCount = segments.sumOf { it.wordCount },
                sourceUrl = sourceUrl,
                canonicalUrl = sourceUrl,
                websiteName = sourceUrl?.let { runCatching { java.net.URI(it).host?.removePrefix("www.") }.getOrNull() },
                isAcademicPaper = sourceUrl?.let { com.kokoro.reader.web.WebUrlSafety.resolveArxivInfo(it) != null } ?: false,
                lastVoiceId = defaultVoiceIdProvider()
            )
            database.documentDao().insertDocument(DocumentEntity.fromDomain(doc))
            indexDocumentEagerly(doc, res.blocks, segments)
            refreshDocuments()
            Result.success(doc)
        } catch (e: Exception) {
            tempPdf.delete()
            Result.failure(e)
        }
    }

    data class ContinuationAppendResult(
        val updatedDocument: DocumentItem,
        val processedDocument: ProcessedDocument,
        val allBlocks: List<DocumentBlock>,
        val allSegments: List<TextSegment>,
        val newSectionStartSegmentIndex: Int
    )

    suspend fun loadWebSections(
        documentId: String,
        fallbackUrl: String?,
        fallbackTitle: String
    ): List<com.kokoro.reader.web.WebPageSection> = withContext(Dispatchers.IO) {
        val file = File(webSessionsDir, "$documentId.json")
        if (file.exists()) {
            runCatching {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                return@withContext (0 until arr.length()).map { idx ->
                    val o = arr.getJSONObject(idx)
                    com.kokoro.reader.web.WebPageSection(
                        sectionId = o.getString("sectionId"),
                        url = o.getString("url"),
                        canonicalUrl = o.optString("canonicalUrl").takeIf { it.isNotBlank() && it != "null" },
                        title = o.optString("title", fallbackTitle),
                        pageNumber = o.optInt("pageNumber", idx + 1),
                        blocks = parseBlocksJson(o.getString("blocksJson")),
                        plainText = o.optString("plainText", ""),
                        isAcademicPaper = o.optBoolean("isAcademicPaper", false),
                        addedAtMs = o.optLong("addedAtMs", 0L)
                    )
                }
            }
        }
        val existingBlocks = loadDocumentBlocks(documentId)
        if (existingBlocks.isEmpty() || fallbackUrl.isNullOrBlank()) return@withContext emptyList()
        listOf(
            com.kokoro.reader.web.WebPageSection(
                sectionId = "${documentId}_sec_1",
                url = fallbackUrl,
                canonicalUrl = fallbackUrl,
                title = fallbackTitle,
                pageNumber = 1,
                blocks = existingBlocks,
                plainText = existingBlocks.filter { it.includeInSpeech }.joinToString("\n\n") { it.displayText }
            )
        )
    }

    suspend fun appendWebContinuation(
        document: DocumentItem,
        article: com.kokoro.reader.web.ExtractedWebArticle
    ): ContinuationAppendResult = withContext(Dispatchers.IO) {
        webContinuationMutex.withLock {
            val existingSections = loadWebSections(document.id, document.sourceUrl, document.title)
            val updatedSections = com.kokoro.reader.web.WebReadingSessionManager.appendSectionPreservingOrder(
                documentId = document.id,
                existingSections = existingSections,
                candidate = article
            )
            // Persist section manifest without raw HTML/credentials/cookies
            val arr = JSONArray()
            for (sec in updatedSections) {
                arr.put(JSONObject().apply {
                    put("sectionId", sec.sectionId)
                    put("url", sec.url)
                    put("canonicalUrl", sec.canonicalUrl ?: JSONObject.NULL)
                    put("title", sec.title)
                    put("pageNumber", sec.pageNumber)
                    put("blocksJson", serializeBlocksJson(sec.blocks))
                    put("plainText", sec.plainText)
                    put("isAcademicPaper", sec.isAcademicPaper)
                    put("addedAtMs", sec.addedAtMs)
                })
            }
            val manifestFile = File(webSessionsDir, "${document.id}.json")
            val tmpManifest = File(webSessionsDir, "${document.id}.json.tmp")
            tmpManifest.writeText(arr.toString(), Charsets.UTF_8)
            tmpManifest.renameTo(manifestFile)

            val allBlocks = updatedSections.flatMap { it.blocks }
            val allPlain = updatedSections.joinToString("\n\n") { it.plainText }
            File(textDir, "${document.id}.txt").writeText(allPlain, Charsets.UTF_8)
            saveBlocks(document.id, allBlocks)
            File(blocksDir, "${document.id}.v3").writeText("3")

            val relation = com.kokoro.reader.web.WebReadingSessionManager.classifyRelation(existingSections, article)
            val targetSectionId = when (relation) {
                is com.kokoro.reader.web.ContinuationDecision.Duplicate -> relation.existingSection.sectionId
                else -> updatedSections.lastOrNull()?.sectionId ?: ""
            }

            // Incremental continuation: preserve earlier chunks/segment IDs/audio cache keys when possible
            val oldRev = contentRevisionFor(document)
            val existingManifest = processedCache.readManifest(document.id, oldRev)
            val isAppend = relation !is com.kokoro.reader.web.ContinuationDecision.Duplicate &&
                updatedSections.size == existingSections.size + 1 &&
                existingManifest != null

            val allSegments: List<TextSegment>
            val updatedManifest: DocumentIndexManifest
            val updatedDoc: DocumentItem
            val startSeg: Int

            if (isAppend) {
                val priorSegments = processedCache.readAllSegments(existingManifest)
                val newSection = updatedSections.last()
                if (priorSegments != null) {
                    val startParaIdx = (priorSegments.lastOrNull()?.paragraphIndex ?: -1) + 1
                    val appendedSegments = TextSegmenter.segmentBlocks(
                        documentId = document.id,
                        blocks = newSection.blocks,
                        startSegmentIndex = existingManifest.totalSegments,
                        startParagraphIndex = startParaIdx,
                        startCharOffset = existingManifest.totalCharLength + 2
                    )
                    val newChapters = ChapterExtractor.extractChapters(newSection.blocks, appendedSegments, minChapters = 1)
                        .takeIf { existingManifest.chapters.size + it.size >= 2 } ?: emptyList()
                    val addedWords = appendedSegments.sumOf { it.wordCount }
                    allSegments = priorSegments + appendedSegments
                    updatedDoc = document.copy(
                        totalSegments = allSegments.size,
                        wordCount = existingManifest.totalWords + addedWords,
                        lastOpenedAt = System.currentTimeMillis()
                    )
                    val newRev = contentRevisionFor(updatedDoc)
                    updatedManifest = processedCache.appendSegmentsIncremental(
                        existing = existingManifest,
                        newBlocks = newSection.blocks,
                        appendedSegments = appendedSegments,
                        appendedChapters = newChapters,
                        newContentRevision = newRev
                    )
                    startSeg = appendedSegments.firstOrNull()?.index ?: existingManifest.totalSegments.coerceAtLeast(0)
                } else {
                    allSegments = TextSegmenter.segmentBlocks(document.id, allBlocks)
                    updatedDoc = document.copy(
                        totalSegments = allSegments.size,
                        wordCount = allSegments.sumOf { it.wordCount },
                        lastOpenedAt = System.currentTimeMillis()
                    )
                    val newRev = contentRevisionFor(updatedDoc)
                    updatedManifest = processedCache.writeFullIndex(
                        document.id, newRev, allBlocks, allSegments,
                        ChapterExtractor.extractChapters(allBlocks, allSegments)
                    )
                    startSeg = allSegments.indexOfFirst { it.blockId?.startsWith(targetSectionId) == true }.coerceAtLeast(0)
                }
            } else {
                allSegments = TextSegmenter.segmentBlocks(document.id, allBlocks)
                updatedDoc = document.copy(
                    totalSegments = allSegments.size,
                    wordCount = allSegments.sumOf { it.wordCount },
                    lastOpenedAt = System.currentTimeMillis()
                )
                val newRev = contentRevisionFor(updatedDoc)
                updatedManifest = processedCache.writeFullIndex(
                    document.id, newRev, allBlocks, allSegments,
                    ChapterExtractor.extractChapters(allBlocks, allSegments)
                )
                startSeg = allSegments.indexOfFirst { it.blockId?.startsWith(targetSectionId) == true }.coerceAtLeast(0)
            }

            val finalImageMap = buildImageMap(allBlocks)
            try { processedCache.writeImageMap(updatedDoc.id, finalImageMap) } catch (_: Exception) {}
            val finalProcessed = ProcessedDocument(
                documentId = updatedDoc.id,
                contentRevision = updatedManifest.contentRevision,
                manifest = updatedManifest,
                segments = allSegments,
                imageBlocksAfterBlockId = finalImageMap,
                estimatedBytes = ProcessedDocumentCache.estimateBytes(allSegments),
                isWindowOnly = false,
                windowStartIndex = 0
            )
            memoryCache.remove(document.id)
            memoryCache.put(finalProcessed)
            database.documentDao().insertDocument(DocumentEntity.fromDomain(updatedDoc))
            refreshDocuments()
            ContinuationAppendResult(updatedDoc, finalProcessed, allBlocks, allSegments, startSeg)
        }
    }

    suspend fun deleteDocument(documentId: String) = withContext(Dispatchers.IO) {
        val doc = database.documentDao().getDocumentById(documentId)
        doc?.let {
            File(it.filePath).delete()
            File(textDir, "$documentId.txt").delete()
            File(blocksDir, "$documentId.json").delete()
            File(blocksDir, "$documentId.v3").delete()
            File(blocksDir, "$documentId.v4").delete()
            File(imagesDir, documentId).deleteRecursively()
            File(coversDir, "$documentId.jpg").delete()
            File(webSessionsDir, "$documentId.json").delete()
            processedCache.delete(documentId)
            memoryCache.remove(documentId)
            database.cachedAudioDao().deleteByDocumentId(documentId)
            database.bookmarkDao().deleteAllBookmarksForDocument(documentId)
            database.documentDao().deleteDocumentById(documentId)
            refreshDocuments()
        }
    }

    suspend fun refreshBookmarks(documentId: String) = withContext(Dispatchers.IO) {
        val entities = database.bookmarkDao().getBookmarksForDocument(documentId)
        val list = entities.map {
            Bookmark(
                id = it.id,
                documentId = it.documentId,
                segmentIndex = it.segmentIndex,
                previewText = it.previewText,
                createdAt = it.createdAt
            )
        }
        _bookmarks.update { it + (documentId to list) }
    }

    fun getBookmarksForDocumentFlow(documentId: String): Flow<List<Bookmark>> {
        repositoryScope.launch { refreshBookmarks(documentId) }
        return _bookmarks.map { it[documentId] ?: emptyList() }
    }

    suspend fun addBookmark(documentId: String, segmentIndex: Int, previewText: String) = withContext(Dispatchers.IO) {
        val bookmark = BookmarkEntity(
            UUID.randomUUID().toString(),
            documentId,
            segmentIndex,
            previewText.take(100),
            System.currentTimeMillis()
        )
        database.bookmarkDao().insertBookmark(bookmark)
        refreshBookmarks(documentId)
    }

    suspend fun removeBookmark(bookmarkId: String, documentId: String? = null) = withContext(Dispatchers.IO) {
        database.bookmarkDao().deleteBookmarkById(bookmarkId)
        if (documentId != null) {
            refreshBookmarks(documentId)
        }
    }

    private fun serializeBlocksJson(blocks: List<DocumentBlock>): String {
        val arr = JSONArray()
        for (b in blocks) {
            val obj = JSONObject().apply {
                put("id", b.id)
                put("documentId", b.documentId)
                put("orderIndex", b.orderIndex)
                put("type", b.type.name)
                put("headingLevel", b.headingLevel)
                put("displayText", b.displayText)
                put("speakableText", b.speakableText)
                put("imagePath", b.imagePath ?: JSONObject.NULL)
                put("captionText", b.captionText ?: JSONObject.NULL)
                put("confidence", b.confidence.toDouble())
                put("includeInSpeech", b.includeInSpeech)
                put("pageIndex", b.anchor.pageIndex)
                put("resourceHref", b.anchor.resourceHref ?: JSONObject.NULL)
                val rectArr = JSONArray()
                for (r in b.anchor.rects) {
                    rectArr.put(JSONObject().apply {
                        put("l", r.left.toDouble())
                        put("t", r.top.toDouble())
                        put("r", r.right.toDouble())
                        put("b", r.bottom.toDouble())
                    })
                }
                put("rects", rectArr)
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun saveBlocks(documentId: String, blocks: List<DocumentBlock>) {
        File(blocksDir, "$documentId.json").writeText(serializeBlocksJson(blocks), Charsets.UTF_8)
    }

    private fun parseBlocksJson(jsonStr: String): List<DocumentBlock> {
        val arr = JSONArray(jsonStr)
        val list = ArrayList<DocumentBlock>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val rectArr = o.optJSONArray("rects")
            val rects = mutableListOf<NormalizedRect>()
            if (rectArr != null) {
                for (j in 0 until rectArr.length()) {
                    val ro = rectArr.getJSONObject(j)
                    rects.add(
                        NormalizedRect(
                            left = ro.optDouble("l", 0.0).toFloat(),
                            top = ro.optDouble("t", 0.0).toFloat(),
                            right = ro.optDouble("r", 0.0).toFloat(),
                            bottom = ro.optDouble("b", 0.0).toFloat()
                        )
                    )
                }
            }
            val blockType = try {
                BlockType.valueOf(o.getString("type"))
            } catch (_: Exception) {
                BlockType.PARAGRAPH
            }
            list.add(
                DocumentBlock(
                    id = o.getString("id"),
                    documentId = o.getString("documentId"),
                    orderIndex = o.getInt("orderIndex"),
                    type = blockType,
                    headingLevel = o.optInt("headingLevel", 0),
                    displayText = o.getString("displayText"),
                    speakableText = o.getString("speakableText"),
                    anchor = SourceAnchor(
                        pageIndex = o.optInt("pageIndex", 0),
                        rects = rects,
                        resourceHref = o.optString("resourceHref").takeIf { it.isNotBlank() && it != "null" }
                    ),
                    imagePath = o.optString("imagePath").takeIf { it.isNotBlank() && it != "null" },
                    captionText = o.optString("captionText").takeIf { it.isNotBlank() && it != "null" },
                    confidence = o.optDouble("confidence", 1.0).toFloat(),
                    includeInSpeech = o.optBoolean("includeInSpeech", true)
                )
            )
        }
        return list
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(32 * 1024)
            var r: Int
            while (input.read(buf).also { r = it } != -1) {
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun queryDisplayName(uri: Uri): String? {
        var name: String? = null
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1 && cursor.moveToFirst()) {
                    name = cursor.getString(nameIndex)
                }
            }
        } catch (_: Exception) {}
        return name
    }
}
