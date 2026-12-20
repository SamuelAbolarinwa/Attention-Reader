package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.SourceAnchor
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Local, XXE-safe, zip-bomb-bounded DRM-free EPUB parser.
 * Extracts OPF metadata, spine reading order, XHTML headings/paragraphs/lists/figures/equations,
 * and embedded images into app-owned storage.
 */
object EpubExtractor {

    private const val MAX_UNCOMPRESSED_BYTES = 50L * 1024 * 1024
    private const val MAX_ENTRIES = 1000

    class EpubExtractionException(message: String, val isDrmProtected: Boolean = false) : Exception(message)

    data class EpubResult(
        val title: String?,
        val author: String?,
        val plainText: String,
        val blocks: List<DocumentBlock>
    )

    fun extract(inputStream: InputStream, documentId: String, imageOutputDir: File? = null): EpubResult {
        val entries = mutableMapOf<String, ByteArray>()
        var totalBytes = 0L
        var count = 0

        ZipInputStream(inputStream).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                count++
                if (count > MAX_ENTRIES) {
                    throw EpubExtractionException("EPUB archive exceeds maximum entry limit ($MAX_ENTRIES)")
                }
                if (!entry.isDirectory) {
                    val data = readBoundedEntry(zip, MAX_UNCOMPRESSED_BYTES - totalBytes)
                    totalBytes += data.size
                    if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                        throw EpubExtractionException("EPUB uncompressed content exceeds 50 MB limit")
                    }
                    entries[entry.name] = data
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }

        if (entries.containsKey("META-INF/encryption.xml")) {
            val encText = entries["META-INF/encryption.xml"]?.toString(Charsets.UTF_8).orEmpty()
            if (encText.contains("EncryptedData", ignoreCase = true) &&
                !encText.contains("http://www.idpf.org/2008/embedding", ignoreCase = true)
            ) {
                throw EpubExtractionException("This EPUB is DRM-protected and cannot be opened.", isDrmProtected = true)
            }
        }

        val containerBytes = entries["META-INF/container.xml"]
            ?: throw EpubExtractionException("Invalid EPUB: missing META-INF/container.xml")
        val opfPath = parseContainerOpfPath(containerBytes)
            ?: throw EpubExtractionException("Invalid EPUB: could not locate OPF package")
        val opfBytes = entries[opfPath]
            ?: throw EpubExtractionException("Invalid EPUB: missing OPF package $opfPath")

        val opfDir = opfPath.substringBeforeLast('/', "")
        val (title, author, spinePaths) = parseOpf(opfBytes, opfDir)
        if (spinePaths.isEmpty()) {
            throw EpubExtractionException("EPUB spine contains no readable chapters.")
        }

        imageOutputDir?.mkdirs()
        val blocks = mutableListOf<DocumentBlock>()
        val fullText = StringBuilder()
        var orderIdx = 0

        for (href in spinePaths) {
            val xhtmlBytes = entries[href] ?: entries[href.removePrefix("./")] ?: continue
            val chapterDir = href.substringBeforeLast('/', "")
            val chapterBlocks = parseXhtmlBlocks(
                xhtmlBytes = xhtmlBytes,
                documentId = documentId,
                resourceHref = href,
                chapterDir = chapterDir,
                entries = entries,
                imageOutputDir = imageOutputDir,
                startOrderIndex = orderIdx
            )
            for (b in chapterBlocks) {
                blocks.add(b)
                if (b.speakableText.isNotBlank()) {
                    if (fullText.isNotEmpty()) fullText.append("\n\n")
                    fullText.append(b.displayText)
                }
                orderIdx++
            }
        }

        return EpubResult(
            title = title,
            author = author,
            plainText = fullText.toString().trim(),
            blocks = blocks
        )
    }

    private fun readBoundedEntry(input: InputStream, maxRemaining: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var read: Int
        var total = 0L
        while (input.read(buf).also { read = it } != -1) {
            total += read
            if (total > maxRemaining) {
                throw EpubExtractionException("EPUB entry exceeds decompression safety limit")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun createSafeParser(): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = true
        try {
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        } catch (_: Exception) {}
        return factory.newPullParser()
    }

    private fun parseContainerOpfPath(bytes: ByteArray): String? {
        val parser = createSafeParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "rootfile") {
                val path = parser.getAttributeValue(null, "full-path")
                if (!path.isNullOrBlank()) return path
            }
            event = parser.next()
        }
        return null
    }

    private data class OpfInfo(val title: String?, val author: String?, val spineHrefs: List<String>)

    private fun parseOpf(bytes: ByteArray, opfDir: String): OpfInfo {
        val parser = createSafeParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
        var title: String? = null
        var author: String? = null
        val manifest = mutableMapOf<String, String>()
        val spineIds = mutableListOf<String>()
        var currentTag = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name.orEmpty().lowercase()
                    when (currentTag) {
                        "item" -> {
                            val id = parser.getAttributeValue(null, "id")
                            val href = parser.getAttributeValue(null, "href")
                            if (!id.isNullOrBlank() && !href.isNullOrBlank()) {
                                manifest[id] = if (opfDir.isNotEmpty()) "$opfDir/$href" else href
                            }
                        }
                        "itemref" -> {
                            val idref = parser.getAttributeValue(null, "idref")
                            if (!idref.isNullOrBlank()) spineIds.add(idref)
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    val txt = parser.text?.trim().orEmpty()
                    if (txt.isNotEmpty()) {
                        if (currentTag == "title" && title == null) title = txt
                        if (currentTag == "creator" && author == null) author = txt
                    }
                }
                XmlPullParser.END_TAG -> currentTag = ""
            }
            event = parser.next()
        }

        val spinePaths = spineIds.mapNotNull { manifest[it] }
        return OpfInfo(title, author, spinePaths)
    }

    private fun parseXhtmlBlocks(
        xhtmlBytes: ByteArray,
        documentId: String,
        resourceHref: String,
        chapterDir: String,
        entries: Map<String, ByteArray>,
        imageOutputDir: File?,
        startOrderIndex: Int
    ): List<DocumentBlock> {
        val parser = createSafeParser()
        parser.setInput(ByteArrayInputStream(xhtmlBytes), "UTF-8")
        val blocks = mutableListOf<DocumentBlock>()
        var order = startOrderIndex
        var activeBlockType: BlockType? = null
        var headingLevel = 0
        val sb = StringBuilder()
        var inSkipTag = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name.orEmpty().lowercase()
                    when (tag) {
                        "script", "style", "head" -> inSkipTag = true
                        "h1", "h2", "h3", "h4", "h5", "h6" -> {
                            activeBlockType = BlockType.HEADING
                            headingLevel = tag.drop(1).toIntOrNull() ?: 1
                            sb.clear()
                        }
                        "p", "blockquote" -> {
                            if (activeBlockType == null) {
                                activeBlockType = BlockType.PARAGRAPH
                                sb.clear()
                            }
                        }
                        "li" -> {
                            activeBlockType = BlockType.LIST_ITEM
                            sb.clear()
                        }
                        "figcaption" -> {
                            activeBlockType = BlockType.CAPTION
                            sb.clear()
                        }
                        "math" -> {
                            activeBlockType = BlockType.EQUATION
                            sb.clear()
                        }
                        "img" -> {
                            val src = parser.getAttributeValue(null, "src")
                            val alt = parser.getAttributeValue(null, "alt")?.trim().orEmpty()
                            val resolved = if (src != null) resolveRelative(chapterDir, src) else null
                            var savedPath: String? = null
                            if (resolved != null && imageOutputDir != null) {
                                val imgBytes = entries[resolved]
                                if (imgBytes != null && imgBytes.size <= 5 * 1024 * 1024) {
                                    val imgFile = File(imageOutputDir, "epub_${order}_${resolved.substringAfterLast('/')}")
                                    imgFile.writeBytes(imgBytes)
                                    savedPath = imgFile.absolutePath
                                }
                            }
                            if (savedPath != null || alt.isNotBlank()) {
                                val speak = if (alt.isNotBlank()) "Image: $alt" else ""
                                blocks.add(
                                    DocumentBlock(
                                        id = "${documentId}_blk_$order",
                                        documentId = documentId,
                                        orderIndex = order++,
                                        type = BlockType.IMAGE,
                                        displayText = alt.ifBlank { "Image" },
                                        speakableText = speak,
                                        anchor = SourceAnchor(resourceHref = resourceHref),
                                        imagePath = savedPath,
                                        includeInSpeech = speak.isNotBlank()
                                    )
                                )
                            }
                        }
                        "br" -> if (activeBlockType != null) sb.append('\n')
                    }
                }
                XmlPullParser.TEXT -> {
                    if (!inSkipTag && activeBlockType != null) {
                        sb.append(parser.text)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name.orEmpty().lowercase()
                    if (tag in listOf("script", "style", "head")) {
                        inSkipTag = false
                    } else if (tag in listOf("h1", "h2", "h3", "h4", "h5", "h6", "p", "blockquote", "li", "figcaption", "math")) {
                        val txt = sb.toString().replace(Regex("""\s+"""), " ").trim()
                        if (txt.isNotBlank()) {
                            val type = activeBlockType ?: BlockType.PARAGRAPH
                            blocks.add(
                                DocumentBlock(
                                    id = "${documentId}_blk_$order",
                                    documentId = documentId,
                                    orderIndex = order++,
                                    type = type,
                                    headingLevel = headingLevel,
                                    displayText = txt,
                                    speakableText = txt,
                                    anchor = SourceAnchor(resourceHref = resourceHref)
                                )
                            )
                        }
                        activeBlockType = null
                        headingLevel = 0
                        sb.clear()
                    }
                }
            }
            event = parser.next()
        }
        return blocks
    }

    private fun resolveRelative(baseDir: String, rel: String): String {
        val combined = if (baseDir.isEmpty()) rel else "$baseDir/$rel"
        val parts = mutableListOf<String>()
        for (p in combined.split('/')) {
            when (p) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(p)
            }
        }
        return parts.joinToString("/")
    }
}
