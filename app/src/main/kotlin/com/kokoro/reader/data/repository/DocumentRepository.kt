package com.kokoro.reader.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.kokoro.reader.data.db.AppDatabase
import com.kokoro.reader.data.db.BookmarkEntity
import com.kokoro.reader.data.db.DocumentEntity
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.Bookmark
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.model.DocumentType
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.data.model.SourceAnchor
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.document.DocxExtractor
import com.kokoro.reader.document.EpubExtractor
import com.kokoro.reader.document.OcrProcessor
import com.kokoro.reader.document.PdfExtractor
import com.kokoro.reader.document.TextSegmenter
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
    private val database: AppDatabase
) {
    private val documentsDir = File(context.filesDir, "documents").apply { mkdirs() }
    private val textDir = File(context.filesDir, "text_content").apply { mkdirs() }
    private val blocksDir = File(context.filesDir, "blocks").apply { mkdirs() }
    private val imagesDir = File(context.filesDir, "doc_images").apply { mkdirs() }
    private val coversDir = File(context.filesDir, "doc_covers").apply { mkdirs() }
    private val webSessionsDir = File(context.filesDir, "web_sessions").apply { mkdirs() }
    private val webTempDir = File(context.cacheDir, "web_temp").apply { mkdirs() }
    private val webContinuationMutex = Mutex()
    private val repositoryScope = CoroutineScope(Dispatchers.IO)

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
            wordCount = totalWords
        )

        database.documentDao().insertDocument(DocumentEntity.fromDomain(document))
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
                    wordCount = segments.sumOf { it.wordCount }
                )
                database.documentDao().insertDocument(DocumentEntity.fromDomain(doc))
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
                wordCount = totalWords
            )

            database.documentDao().insertDocument(DocumentEntity.fromDomain(document))
            refreshDocuments()
            Result.success(document)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun loadDocumentBlocks(documentId: String): List<DocumentBlock> = withContext(Dispatchers.IO) {
        val blocksFile = File(blocksDir, "$documentId.json")
        val v3Marker = File(blocksDir, "$documentId.v3")
        val v4Marker = File(blocksDir, "$documentId.v4")
        val doc = getDocumentById(documentId)
        val isCacheFresh = if (doc?.type == DocumentType.PDF) {
            blocksFile.exists() && v4Marker.exists()
        } else {
            blocksFile.exists() && v3Marker.exists()
        }
        if (isCacheFresh) {
            try {
                return@withContext parseBlocksJson(blocksFile.readText(Charsets.UTF_8))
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
                        return@withContext extracted.blocks
                    }
                } catch (_: Exception) {}
            }
        }

        if (blocksFile.exists()) {
            try {
                val raw = parseBlocksJson(blocksFile.readText(Charsets.UTF_8))
                val repaired = com.kokoro.reader.document.ParagraphRepairer.repairBlocks(raw)
                saveBlocks(documentId, repaired)
                v3Marker.writeText("3")
                return@withContext repaired
            } catch (_: Exception) {}
        }
        // Legacy fallback for documents imported before structured blocks were persisted
        val textFile = File(textDir, "$documentId.txt")
        if (!textFile.exists()) return@withContext emptyList()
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
        val repaired = com.kokoro.reader.document.ParagraphRepairer.repairBlocks(legacyBlocks)
        saveBlocks(documentId, repaired)
        v3Marker.writeText("3")
        repaired
    }

    suspend fun loadDocumentSegments(documentId: String): List<TextSegment> = withContext(Dispatchers.IO) {
        val blocks = loadDocumentBlocks(documentId)
        if (blocks.isNotEmpty()) {
            val segs = TextSegmenter.segmentBlocks(documentId, blocks)
            if (segs.isNotEmpty()) return@withContext segs
        }
        val textFile = File(textDir, "$documentId.txt")
        if (!textFile.exists()) return@withContext emptyList()
        val text = textFile.readText(Charsets.UTF_8)
        TextSegmenter.segmentDocument(documentId, text)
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
            isAcademicPaper = article.isAcademicPaper
        )

        database.documentDao().insertDocument(DocumentEntity.fromDomain(document))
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
                isAcademicPaper = sourceUrl?.let { com.kokoro.reader.web.WebUrlSafety.resolveArxivInfo(it) != null } ?: false
            )
            database.documentDao().insertDocument(DocumentEntity.fromDomain(doc))
            refreshDocuments()
            Result.success(doc)
        } catch (e: Exception) {
            tempPdf.delete()
            Result.failure(e)
        }
    }

    data class ContinuationAppendResult(
        val updatedDocument: DocumentItem,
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

            val allSegments = TextSegmenter.segmentBlocks(document.id, allBlocks)
            val targetSectionId = when (val rel = com.kokoro.reader.web.WebReadingSessionManager.classifyRelation(existingSections, article)) {
                is com.kokoro.reader.web.ContinuationDecision.Duplicate -> rel.existingSection.sectionId
                else -> updatedSections.lastOrNull()?.sectionId ?: ""
            }
            val startSeg = allSegments.indexOfFirst { it.blockId?.startsWith(targetSectionId) == true }.coerceAtLeast(0)
            val totalWords = allSegments.sumOf { it.wordCount }
            val updatedDoc = document.copy(
                totalSegments = allSegments.size,
                wordCount = totalWords,
                lastOpenedAt = System.currentTimeMillis()
            )
            database.documentDao().insertDocument(DocumentEntity.fromDomain(updatedDoc))
            refreshDocuments()
            ContinuationAppendResult(updatedDoc, allBlocks, allSegments, startSeg)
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
