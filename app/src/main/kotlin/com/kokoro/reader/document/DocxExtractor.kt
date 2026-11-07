package com.kokoro.reader.document

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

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
        var documentXmlStream: InputStream? = null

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
        val parser: XmlPullParser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        // Disable external entities to prevent XXE attacks
        try {
            parser.setFeature("http://xmlpull.org/v1/doc/features.html#process-docdecl", false)
        } catch (_: Exception) {}

        parser.setInput(stream, "UTF-8")

        val sb = StringBuilder()
        var eventType = parser.eventType
        var inText = false
        var inParagraph = false
        var inHeading = false
        var inTableCell = false
        val currentParagraph = StringBuilder()

        var totalBytesExtracted = 0L

        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name
                    when (name) {
                        "p" -> {
                            inParagraph = true
                            currentParagraph.clear()
                        }
                        "pStyle" -> {
                            val styleVal = parser.getAttributeValue(null, "val") ?: ""
                            if (styleVal.contains("Heading", ignoreCase = true) || styleVal.contains("Title", ignoreCase = true)) {
                                inHeading = true
                            }
                        }
                        "tc" -> {
                            inTableCell = true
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
                XmlPullParser.TEXT -> {
                    if (inText) {
                        val text = parser.text
                        currentParagraph.append(text)
                        totalBytesExtracted += text.length * 2
                        if (totalBytesExtracted > MAX_UNCOMPRESSED_BYTES) {
                            throw DocxExtractionException("DOCX file content exceeds maximum allowed size (50MB)")
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = parser.name
                    when (name) {
                        "t" -> inText = false
                        "tc" -> {
                            inTableCell = false
                            currentParagraph.append(" | ")
                        }
                        "p" -> {
                            inParagraph = false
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
            eventType = parser.next()
        }

        return sb.toString().trim()
    }
}
