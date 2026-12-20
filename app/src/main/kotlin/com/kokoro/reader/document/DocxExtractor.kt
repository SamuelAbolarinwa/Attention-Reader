package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.SourceAnchor
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

object DocxExtractor {

    private const val MAX_UNCOMPRESSED_BYTES = 50 * 1024 * 1024L // 50MB safety limit against zip bombs
    private const val MAX_ENTRIES = 500

    class DocxExtractionException(message: String) : Exception(message)

    data class DocxBlockResult(
        val plainText: String,
        val blocks: List<DocumentBlock>
    )

    fun isLegacyDocFormat(headerBytes: ByteArray): Boolean {
        // OLE2 compound document signature: D0 CF 11 E0 A1 B1 1A E1
        if (headerBytes.size < 8) return false
        return headerBytes[0] == 0xD0.toByte() &&
               headerBytes[1] == 0xCF.toByte() &&
               headerBytes[2] == 0x11.toByte() &&
               headerBytes[3] == 0xE0.toByte()
    }

    fun extractText(inputStream: InputStream): String {
        var totalBytesRead = 0L
        var entriesCount = 0
        val zipIn = ZipInputStream(inputStream)

        var entry: ZipEntry? = zipIn.nextEntry
        while (entry != null) {
            entriesCount++
            if (entriesCount > MAX_ENTRIES) {
                throw DocxExtractionException("DOCX archive contains too many entries (exceeds security limit)")
            }

            if (entry.name == "word/document.xml") {
                return parseDocumentXml(zipIn)
            }
            zipIn.closeEntry()
            entry = zipIn.nextEntry
        }

        throw DocxExtractionException("Invalid DOCX file: missing word/document.xml")
    }

    private fun parseDocumentXml(stream: InputStream): String {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = true
        try {
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        } catch (_: Exception) {}

        val parser = factory.newSAXParser()
        val sb = StringBuilder()
        var inText = false
        var inHeading = false
        val currentParagraph = StringBuilder()
        var totalBytesExtracted = 0L

        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = (if (!localName.isNullOrEmpty()) localName else qName) ?: ""
                when (tag) {
                    "p" -> {
                        currentParagraph.clear()
                    }
                    "pStyle" -> {
                        val styleVal = attributes?.getValue("w:val") ?: attributes?.getValue("val") ?: ""
                        if (styleVal.contains("Heading", ignoreCase = true) || styleVal.contains("Title", ignoreCase = true)) {
                            inHeading = true
                        }
                    }
                    "t" -> {
                        inText = true
                    }
                    "br", "cr" -> {
                        currentParagraph.append("\n")
                    }
                    "tab" -> {
                        currentParagraph.append("\t")
                    }
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inText) {
                    currentParagraph.append(ch, start, length)
                    totalBytesExtracted += length * 2L
                    if (totalBytesExtracted > MAX_UNCOMPRESSED_BYTES) {
                        throw DocxExtractionException("DOCX file content exceeds maximum allowed size (50MB)")
                    }
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val tag = (if (!localName.isNullOrEmpty()) localName else qName) ?: ""
                when (tag) {
                    "t" -> inText = false
                    "tc" -> currentParagraph.append(" | ")
                    "p" -> {
                        val paragraphText = currentParagraph.toString().trim()
                        if (paragraphText.isNotEmpty()) {
                            if (inHeading) {
                                sb.append("\n\n").append(paragraphText).append("\n\n")
                                inHeading = false
                            } else {
                                sb.append(paragraphText).append("\n\n")
                            }
                        }
                        currentParagraph.clear()
                    }
                }
            }
        }

        parser.parse(stream, handler)
        return sb.toString().trim()
    }

    /**
     * Structured OOXML extraction returning typed DocumentBlocks (headings, paragraphs, list items,
     * tables, Office Math equations, footnotes, and embedded images).
     */
    fun extractBlocks(inputStream: InputStream, documentId: String, imageOutputDir: File? = null): DocxBlockResult {
        val entries = mutableMapOf<String, ByteArray>()
        var totalBytes = 0L
        var count = 0

        ZipInputStream(inputStream).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                count++
                if (count > MAX_ENTRIES) {
                    throw DocxExtractionException("DOCX archive contains too many entries (exceeds security limit)")
                }
                if (!entry.isDirectory) {
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var r: Int
                    while (zip.read(buf).also { r = it } != -1) {
                        totalBytes += r
                        if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                            throw DocxExtractionException("DOCX uncompressed content exceeds 50 MB limit")
                        }
                        out.write(buf, 0, r)
                    }
                    entries[entry.name] = out.toByteArray()
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }

        val docXml = entries["word/document.xml"]
            ?: throw DocxExtractionException("Invalid DOCX file: missing word/document.xml")

        val relsMap = entries["word/_rels/document.xml.rels"]?.let { parseRelationships(it) } ?: emptyMap()
        val rawBlocks = parseDocumentBlocks(docXml, entries, relsMap, documentId, imageOutputDir)
        val blocks = ParagraphRepairer.repairBlocks(rawBlocks).toMutableList()

        // Append footnotes if present
        entries["word/footnotes.xml"]?.let { fnBytes ->
            val fnBlocks = parseFootnotes(fnBytes, documentId, blocks.size)
            blocks.addAll(fnBlocks)
        }

        val plainText = blocks.filter { it.speakableText.isNotBlank() }
            .joinToString("\n\n") { it.displayText }

        return DocxBlockResult(plainText = plainText, blocks = blocks)
    }

    private fun parseRelationships(relsBytes: ByteArray): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            try { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (_: Exception) {}
        }
        factory.newSAXParser().parse(ByteArrayInputStream(relsBytes), object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = if (!localName.isNullOrEmpty()) localName else qName.orEmpty()
                if (tag == "Relationship") {
                    val id = attributes?.getValue("Id")
                    val target = attributes?.getValue("Target")
                    if (!id.isNullOrBlank() && !target.isNullOrBlank()) {
                        map[id] = if (target.startsWith("word/")) target else "word/$target"
                    }
                }
            }
        })
        return map
    }

    private fun parseDocumentBlocks(
        docXml: ByteArray,
        entries: Map<String, ByteArray>,
        relsMap: Map<String, String>,
        documentId: String,
        imageOutputDir: File?
    ): MutableList<DocumentBlock> {
        val blocks = mutableListOf<DocumentBlock>()
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            try {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            } catch (_: Exception) {}
        }

        var orderIdx = 0
        var inText = false
        var inMath = false
        var inTable = false
        var isHeading = false
        var headingLevel = 0
        var isListItem = false
        val currentParagraph = StringBuilder()
        val tableRow = StringBuilder()

        imageOutputDir?.mkdirs()

        factory.newSAXParser().parse(ByteArrayInputStream(docXml), object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = (if (!localName.isNullOrEmpty()) localName else qName) ?: ""
                when (tag) {
                    "tbl" -> inTable = true
                    "tr" -> tableRow.clear()
                    "p" -> {
                        currentParagraph.clear()
                        isHeading = false
                        headingLevel = 0
                        isListItem = false
                    }
                    "pStyle" -> {
                        val styleVal = attributes?.getValue("w:val") ?: attributes?.getValue("val") ?: ""
                        if (styleVal.contains("Heading", ignoreCase = true) || styleVal.contains("Title", ignoreCase = true)) {
                            isHeading = true
                            headingLevel = Regex("""\d+""").find(styleVal)?.value?.toIntOrNull() ?: 1
                        }
                    }
                    "numPr" -> isListItem = true
                    "oMath", "oMathPara" -> inMath = true
                    "t" -> inText = true
                    "br", "cr" -> currentParagraph.append("\n")
                    "tab" -> currentParagraph.append("\t")
                    "blip" -> {
                        val embedId = attributes?.getValue("r:embed") ?: attributes?.getValue("embed")
                        val mediaPath = if (embedId != null) relsMap[embedId] else null
                        if (mediaPath != null && imageOutputDir != null) {
                            val bytes = entries[mediaPath]
                            if (bytes != null && bytes.size <= 8 * 1024 * 1024) {
                                val outFile = File(imageOutputDir, "docx_${orderIdx}_${mediaPath.substringAfterLast('/')}")
                                outFile.writeBytes(bytes)
                                blocks.add(
                                    DocumentBlock(
                                        id = "${documentId}_docx_img_$orderIdx",
                                        documentId = documentId,
                                        orderIndex = orderIdx++,
                                        type = BlockType.IMAGE,
                                        displayText = "Embedded image",
                                        speakableText = "",
                                        anchor = SourceAnchor(),
                                        imagePath = outFile.absolutePath,
                                        includeInSpeech = false
                                    )
                                )
                            }
                        }
                    }
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inText) {
                    currentParagraph.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val tag = (if (!localName.isNullOrEmpty()) localName else qName) ?: ""
                when (tag) {
                    "t" -> inText = false
                    "oMath", "oMathPara" -> inMath = false
                    "tc" -> if (inTable) tableRow.append(currentParagraph.toString().trim()).append(" | ").also { currentParagraph.clear() }
                    "tr" -> {
                        val rowTxt = tableRow.toString().trim().trimEnd('|').trim()
                        if (rowTxt.isNotBlank()) {
                            blocks.add(
                                DocumentBlock(
                                    id = "${documentId}_docx_tbl_$orderIdx",
                                    documentId = documentId,
                                    orderIndex = orderIdx++,
                                    type = BlockType.TABLE,
                                    displayText = rowTxt,
                                    speakableText = rowTxt.replace(" | ", ", "),
                                    anchor = SourceAnchor()
                                )
                            )
                        }
                        tableRow.clear()
                    }
                    "tbl" -> inTable = false
                    "p" -> {
                        if (!inTable) {
                            val txt = currentParagraph.toString().trim()
                            if (txt.isNotEmpty()) {
                                val blockType = when {
                                    isHeading -> BlockType.HEADING
                                    isListItem -> BlockType.LIST_ITEM
                                    inMath -> BlockType.EQUATION
                                    else -> BlockType.PARAGRAPH
                                }
                                blocks.add(
                                    DocumentBlock(
                                        id = "${documentId}_docx_b_$orderIdx",
                                        documentId = documentId,
                                        orderIndex = orderIdx++,
                                        type = blockType,
                                        headingLevel = headingLevel,
                                        displayText = txt,
                                        speakableText = txt,
                                        anchor = SourceAnchor()
                                    )
                                )
                            }
                            currentParagraph.clear()
                        }
                    }
                }
            }
        })
        return blocks
    }

    private fun parseFootnotes(fnBytes: ByteArray, documentId: String, startOrderIndex: Int): List<DocumentBlock> {
        val blocks = mutableListOf<DocumentBlock>()
        var orderIdx = startOrderIndex
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            try { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (_: Exception) {}
        }
        var inText = false
        val sb = StringBuilder()
        factory.newSAXParser().parse(ByteArrayInputStream(fnBytes), object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = if (!localName.isNullOrEmpty()) localName else qName.orEmpty()
                if (tag == "footnote") sb.clear()
                if (tag == "t") inText = true
            }
            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inText) sb.append(ch, start, length)
            }
            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val tag = if (!localName.isNullOrEmpty()) localName else qName.orEmpty()
                if (tag == "t") inText = false
                if (tag == "footnote") {
                    val txt = sb.toString().trim()
                    if (txt.isNotBlank()) {
                        blocks.add(
                            DocumentBlock(
                                id = "${documentId}_docx_fn_$orderIdx",
                                documentId = documentId,
                                orderIndex = orderIdx++,
                                type = BlockType.FOOTNOTE,
                                displayText = txt,
                                speakableText = txt,
                                anchor = SourceAnchor()
                            )
                        )
                    }
                    sb.clear()
                }
            }
        })
        return blocks
    }
}
