package com.kokoro.reader.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocxExtractorTest {

    @Test
    fun testDetectLegacyDocSignature() {
        val legacyHeader = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )
        assertTrue(DocxExtractor.isLegacyDocFormat(legacyHeader))

        val modernZipHeader = byteArrayOf(
            0x50.toByte(), 0x4B.toByte(), 0x03.toByte(), 0x04.toByte(),
            0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte()
        )
        assertFalse(DocxExtractor.isLegacyDocFormat(modernZipHeader))
    }

    @Test
    fun testExtractTextFromValidDocxArchive() {
        // Create an in-memory DOCX zip containing word/document.xml
        val xmlContent = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                <w:body>
                    <w:p>
                        <w:pPr><w:pStyle w:val="Heading1"/></w:pPr>
                        <w:r><w:t>Chapter One: The Beginning</w:t></w:r>
                    </w:p>
                    <w:p>
                        <w:r><w:t>This is the first paragraph of the document.</w:t></w:r>
                    </w:p>
                </w:body>
            </w:document>
        """.trimIndent()

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(xmlContent.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        val extracted = DocxExtractor.extractText(ByteArrayInputStream(baos.toByteArray()))
        assertTrue(extracted.contains("Chapter One: The Beginning"))
        assertTrue(extracted.contains("This is the first paragraph of the document."))
    }

    @Test(expected = DocxExtractor.DocxExtractionException::class)
    fun testRejectInvalidArchiveWithoutDocumentXml() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("unrelated.txt"))
            zos.write("Some text".toByteArray())
            zos.closeEntry()
        }

        DocxExtractor.extractText(ByteArrayInputStream(baos.toByteArray()))
    }
}

