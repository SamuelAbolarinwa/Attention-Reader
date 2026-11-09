package com.kokoro.reader.data.repository

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.kokoro.reader.data.db.AppDatabase
import com.kokoro.reader.data.db.BookmarkEntity
import com.kokoro.reader.data.db.DocumentEntity
import com.kokoro.reader.data.model.Bookmark
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.model.DocumentType
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.document.DocxExtractor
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
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class DocumentRepository(
    private val context: Context,
    private val database: AppDatabase
) {
    private val documentsDir = File(context.filesDir, "documents").apply { mkdirs() }
    private val textDir = File(context.filesDir, "text_content").apply { mkdirs() }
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
            else list.filter { it.title.contains(query, ignoreCase = true) }
        }

    suspend fun getDocumentById(id: String): DocumentItem? = withContext(Dispatchers.IO) {
        database.documentDao().getDocumentById(id)?.toDomain()
    }

    suspend fun savePastedText(title: String, text: String): DocumentItem = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val textFile = File(textDir, "$id.txt")
        textFile.writeText(text, Charsets.UTF_8)

        val segments = TextSegmenter.segmentDocument(id, text)

        val document = DocumentItem(
            id = id,
            title = if (title.isNotBlank()) title else "Pasted Text ${System.currentTimeMillis() / 1000}",
            type = DocumentType.TEXT,
            filePath = textFile.absolutePath,
            uriString = null,
            totalSegments = segments.size,
            currentSegmentIndex = 0,
            progress = 0f,
            createdAt = System.currentTimeMillis(),
            lastOpenedAt = System.currentTimeMillis(),
            fileSizeBytes = textFile.length()
        )

        database.documentDao().insertDocument(DocumentEntity.fromDomain(document))
        refreshDocuments()
        document
    }

    suspend fun importDocumentFromUri(uri: Uri): Result<DocumentItem> = withContext(Dispatchers.IO) {
        try {
            val fileName = queryDisplayName(uri) ?: "Imported Document_${System.currentTimeMillis() / 1000}"
            val docId = UUID.randomUUID().toString()

            val type = when {
                fileName.endsWith(".pdf", ignoreCase = true) -> DocumentType.PDF
                fileName.endsWith(".docx", ignoreCase = true) -> DocumentType.DOCX
                fileName.endsWith(".doc", ignoreCase = true) -> {
                    return@withContext Result.failure(
                        IllegalArgumentException("Legacy binary .doc files are not supported. Please convert the document to .docx format.")
                    )
                }
                else -> DocumentType.TEXT
            }

            // Copy file into app-private storage
            val ext = when (type) {
                DocumentType.PDF -> ".pdf"
                DocumentType.DOCX -> ".docx"
                DocumentType.TEXT -> ".txt"
            }
            val privateFile = File(documentsDir, "$docId$ext")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(privateFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return@withContext Result.failure(IllegalStateException("Could not open stream for selected document."))

            // Check if user accidentally selected a legacy DOC file renamed to DOCX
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

            // Extract text
            val extractedText = when (type) {
                DocumentType.PDF -> {
                    PdfExtractor.init(context)
                    privateFile.inputStream().use { stream ->
                        val result = PdfExtractor.extractText(stream)
                        if (result.isScanned && result.text.isBlank()) {
                            return@withContext Result.failure(
                                IllegalStateException("This PDF appears to contain scanned images with no extractable text.")
                            )
                        }
                        result.text
                    }
                }
                DocumentType.DOCX -> {
                    privateFile.inputStream().use { stream ->
                        DocxExtractor.extractText(stream)
                    }
                }
                DocumentType.TEXT -> {
                    privateFile.readText(Charsets.UTF_8)
                }
            }

            if (extractedText.isBlank()) {
                return@withContext Result.failure(
                    IllegalStateException("No readable text could be extracted from this document.")
                )
            }

            // Save extracted plain text into textDir for ultra-fast reading retrieval
            val textFile = File(textDir, "$docId.txt")
            textFile.writeText(extractedText, Charsets.UTF_8)

            val segments = TextSegmenter.segmentDocument(docId, extractedText)

            val cleanTitle = fileName.substringBeforeLast(".")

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
                fileSizeBytes = privateFile.length()
            )

            database.documentDao().insertDocument(DocumentEntity.fromDomain(document))
            refreshDocuments()
            Result.success(document)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun loadDocumentSegments(documentId: String): List<TextSegment> = withContext(Dispatchers.IO) {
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

    suspend fun deleteDocument(documentId: String) = withContext(Dispatchers.IO) {
        val doc = database.documentDao().getDocumentById(documentId)
        doc?.let {
            File(it.filePath).delete()
            File(textDir, "$documentId.txt").delete()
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
