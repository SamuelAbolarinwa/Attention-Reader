package com.kokoro.reader.document

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

object DocxExtractor {

    private const val MAX_UNCOMPRESSED_BYTES = 50 * 1024 * 1024L // 50MB safety limit against zip bombs
    private const val MAX_ENTRIES = 500

    class DocxExtractionException(message: String) : Exception(message)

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
}
