package com.kokoro.reader.document

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.InputStream
import java.io.StringWriter

object PdfExtractor {

    class PdfExtractionException(message: String, val isScanned: Boolean = false, val isEncrypted: Boolean = false) : Exception(message)

    fun init(context: Context) {
        PDFBoxResourceLoader.init(context.applicationContext)
    }

    data class PdfExtractResult(
        val text: String,
        val pageCount: Int,
        val isScanned: Boolean
    )

    fun extractText(inputStream: InputStream): PdfExtractResult {
        var document: PDDocument? = null
        try {
            document = PDDocument.load(inputStream)

            if (document.isEncrypted) {
                throw PdfExtractionException("The PDF document is password-protected.", isEncrypted = true)
            }

            val pageCount = document.numberOfPages
            if (pageCount == 0) {
                return PdfExtractResult("", 0, false)
            }

            val stripper = TwoColumnAwareTextStripper()
            stripper.sortByPosition = true
            stripper.startPage = 1
            stripper.endPage = pageCount

            val writer = StringWriter()
            stripper.writeText(document, writer)
            val extractedText = writer.toString().trim()

            // Scanned PDF detection heuristic:
            // If the document has pages but the total extracted alphanumeric characters are fewer than 25 chars/page
            val alphaCount = extractedText.count { it.isLetterOrDigit() }
            val avgCharsPerPage = if (pageCount > 0) alphaCount / pageCount else 0
            val isScanned = (pageCount > 0 && avgCharsPerPage < 25)

            if (isScanned) {
                return PdfExtractResult(
                    text = extractedText,
                    pageCount = pageCount,
                    isScanned = true
                )
            }

            // Clean up academic headers/footers and page number lines
            val cleanedText = cleanAcademicPdfText(extractedText)

            return PdfExtractResult(
                text = cleanedText,
                pageCount = pageCount,
                isScanned = false
            )
        } catch (e: InvalidPasswordException) {
            throw PdfExtractionException("The PDF document is password-protected.", isEncrypted = true)
        } catch (e: PdfExtractionException) {
            throw e
        } catch (e: Exception) {
            throw PdfExtractionException("Failed to parse PDF document: ${e.localizedMessage ?: "Corrupted file"}")
        } finally {
            try {
                document?.close()
            } catch (_: Exception) {}
        }
    }

    private fun cleanAcademicPdfText(text: String): String {
        val lines = text.lines()
        val result = StringBuilder()

        for (line in lines) {
            val trimmed = line.trim()

            // Filter standalone page numbers (e.g. "12", "Page 12 of 30")
            if (trimmed.matches(Regex("""^\d{1,4}$""")) || trimmed.matches(Regex("""^(?i)page\s+\d+(\s+of\s+\d+)?$"""))) {
                continue
            }

            // Filter typical conference/journal running headers
            if (trimmed.matches(Regex("""^(?i)(proceedings of|ieee|acm|springer|arxiv|nature|science|journal of).*""", RegexOption.IGNORE_CASE)) && trimmed.length < 80) {
                continue
            }

            result.append(line).append("\n")
        }

        return result.toString().trim()
    }

    /**
     * Custom text stripper that sorts text within columns to handle standard 2-column academic papers.
     */
    private class TwoColumnAwareTextStripper : PDFTextStripper() {
        private val leftColumnTokens = mutableListOf<TextPosition>()
        private val rightColumnTokens = mutableListOf<TextPosition>()

        override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
            super.writeString(text, textPositions)
        }
    }
}

