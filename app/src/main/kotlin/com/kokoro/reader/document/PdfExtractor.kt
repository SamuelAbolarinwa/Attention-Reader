package com.kokoro.reader.document

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Log
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.data.model.SourceAnchor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.InputStream
import java.io.StringWriter
import kotlin.math.abs

object PdfExtractor {

    private const val TAG = "PdfExtractor"

    class PdfExtractionException(
        message: String,
        val isScanned: Boolean = false,
        val isEncrypted: Boolean = false
    ) : Exception(message)

    fun init(context: Context) {
        PDFBoxResourceLoader.init(context.applicationContext)
    }

    data class PdfExtractResult(
        val text: String,
        val pageCount: Int,
        val isScanned: Boolean
    )

    data class PdfBlockExtractResult(
        val blocks: List<DocumentBlock>,
        val plainText: String,
        val pageCount: Int,
        val ocrPagesCount: Int,
        val isScannedOnly: Boolean
    )

    private data class PositionedLine(
        val pageIndex: Int,
        val text: String,
        val rect: NormalizedRect,
        val fontSize: Float
    )

    fun extractBlocks(
        pdfFile: File,
        documentId: String,
        enableOcrFallback: Boolean = true
    ): PdfBlockExtractResult {
        var document: PDDocument? = null
        try {
            document = PDDocument.load(pdfFile)
            if (document.isEncrypted) {
                throw PdfExtractionException("The PDF document is password-protected.", isEncrypted = true)
            }

            val pageCount = document.numberOfPages
            if (pageCount == 0) {
                return PdfBlockExtractResult(emptyList(), "", 0, 0, false)
            }

            val allPageLines = mutableMapOf<Int, List<PositionedLine>>()
            val scannedPages = mutableListOf<Int>()

            for (pageIdx in 0 until pageCount) {
                val page = document.getPage(pageIdx)
                val cropBox = page.cropBox
                val rotation = page.rotation
                val pageW = if (rotation == 90 || rotation == 270) cropBox.height else cropBox.width
                val pageH = if (rotation == 90 || rotation == 270) cropBox.width else cropBox.height

                val collector = PageLineCollector(pageIdx, pageW.coerceAtLeast(1f), pageH.coerceAtLeast(1f))
                collector.sortByPosition = true
                collector.startPage = pageIdx + 1
                collector.endPage = pageIdx + 1
                collector.writeText(document, StringWriter())

                val rawLines = collector.getSortedLines()
                val nativeChars = rawLines.sumOf { line -> line.text.count { !it.isWhitespace() } }
                val replacementChars = rawLines.sumOf { line -> line.text.count { it == '\uFFFD' } }
                val hasCenterSplit = rawLines.count { it.rect.right < 0.49f } >= 3 &&
                    rawLines.count { it.rect.left > 0.51f } >= 3
                val route = DocumentRouter.routePage(
                    PageQualityMetrics(
                        pageIndex = pageIdx,
                        nativeCharCount = nativeChars,
                        lineCount = rawLines.size,
                        replacementCharCount = replacementChars,
                        overlappingLineCount = 0,
                        columnGapScore = if (hasCenterSplit) 0.5f else 0f
                    )
                )
                Log.d(TAG, "Page $pageIdx route=${route.decision} conf=${route.confidence} (${route.reason})")

                when (route.decision) {
                    PageRouteDecision.FULL_PAGE_OCR, PageRouteDecision.TARGETED_OCR -> {
                        scannedPages.add(pageIdx)
                        if (rawLines.isNotEmpty() && route.decision == PageRouteDecision.TARGETED_OCR) {
                            allPageLines[pageIdx] = GeometricReadingOrder.orderLines(rawLines) { it.rect }
                        }
                    }
                    PageRouteDecision.GEOMETRIC_XY_CUT -> {
                        allPageLines[pageIdx] = GeometricReadingOrder.orderLines(rawLines) { it.rect }
                    }
                    PageRouteDecision.ACCEPT_NATIVE -> {
                        allPageLines[pageIdx] = rawLines
                    }
                }
            }

            // Detect repeated running headers/footers across pages
            val repeatedFurnitureKeys = detectRepeatedFurniture(allPageLines, pageCount)

            val blocks = mutableListOf<DocumentBlock>()
            var orderIdx = 0
            var ocrPagesCount = 0

            // Open PdfRenderer only if we actually have scanned pages needing OCR
            var pdfRenderer: PdfRenderer? = null
            var pfd: ParcelFileDescriptor? = null
            if (enableOcrFallback && scannedPages.isNotEmpty()) {
                try {
                    pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
                    pdfRenderer = PdfRenderer(pfd)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not open PdfRenderer for OCR: ${e.message}")
                }
            }

            try {
                for (pageIdx in 0 until pageCount) {
                    val nativeLines = allPageLines[pageIdx]
                    if (nativeLines != null) {
                        val pageBlocks = groupLinesIntoBlocks(
                            lines = nativeLines,
                            documentId = documentId,
                            pageIndex = pageIdx,
                            repeatedFurnitureKeys = repeatedFurnitureKeys,
                            startOrderIndex = orderIdx
                        )
                        blocks.addAll(pageBlocks)
                        orderIdx += pageBlocks.size
                    }

                    if (pageIdx in scannedPages) {
                        val renderer = pdfRenderer
                        if (renderer != null && pageIdx < renderer.pageCount) {
                            val nativeRects = nativeLines?.map { it.rect }.orEmpty()
                            val ocrBlocks = runOcrOnPage(renderer, pageIdx, documentId, orderIdx)
                                .filter { b ->
                                    val firstRect = b.anchor.rects.firstOrNull()
                                    firstRect == null || !DocumentRouter.overlapsNative(firstRect, nativeRects)
                                }
                            blocks.addAll(ocrBlocks)
                            orderIdx += ocrBlocks.size
                            if (ocrBlocks.isNotEmpty()) ocrPagesCount++
                        }
                    }
                }
            } finally {
                try { pdfRenderer?.close() } catch (_: Exception) {}
                try { pfd?.close() } catch (_: Exception) {}
            }

            val repairedBlocks = ParagraphRepairer.repairBlocks(blocks)
            val speakableAlpha = repairedBlocks.filter { it.includeInSpeech }.sumOf { b -> b.speakableText.count { it.isLetterOrDigit() } }
            val isScannedOnly = speakableAlpha < 25 && scannedPages.size == pageCount

            if (isScannedOnly) {
                throw PdfExtractionException(
                    "This PDF appears to be a scanned image with no readable text.",
                    isScanned = true
                )
            }

            val plainText = repairedBlocks
                .filter { it.includeInSpeech && it.displayText.isNotBlank() }
                .joinToString("\n\n") { it.displayText }

            return PdfBlockExtractResult(
                blocks = repairedBlocks,
                plainText = plainText,
                pageCount = pageCount,
                ocrPagesCount = ocrPagesCount,
                isScannedOnly = false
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

    private fun runOcrOnPage(
        renderer: PdfRenderer,
        pageIndex: Int,
        documentId: String,
        startOrderIndex: Int
    ): List<DocumentBlock> {
        var page: PdfRenderer.Page? = null
        var bitmap: Bitmap? = null
        return try {
            page = renderer.openPage(pageIndex)
            val scale = (1400f / page.width.coerceAtLeast(1)).coerceIn(1f, 2.5f)
            val w = (page.width * scale).toInt().coerceAtMost(1800)
            val h = (page.height * scale).toInt().coerceAtMost(2600)
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            OcrProcessor.recognizeBitmapBlocks(bitmap, documentId, pageIndex, startOrderIndex)
        } catch (e: Exception) {
            Log.w(TAG, "OCR page $pageIndex error: ${e.message}")
            emptyList()
        } finally {
            try { page?.close() } catch (_: Exception) {}
            try { bitmap?.recycle() } catch (_: Exception) {}
        }
    }

    private fun detectRepeatedFurniture(
        allPageLines: Map<Int, List<PositionedLine>>,
        pageCount: Int
    ): Set<String> {
        if (pageCount < 3) return emptySet()
        val freq = mutableMapOf<String, Int>()
        for ((_, lines) in allPageLines) {
            val seenOnPage = mutableSetOf<String>()
            for (line in lines) {
                val isEdgeBand = line.rect.top < 0.08f || line.rect.bottom > 0.92f
                if (!isEdgeBand) continue
                val normKey = line.text.trim().replace(Regex("""\d+"""), "#").lowercase()
                if (normKey.isNotBlank() && normKey.length < 100 && seenOnPage.add(normKey)) {
                    freq[normKey] = (freq[normKey] ?: 0) + 1
                }
            }
        }
        val threshold = maxOf(3, pageCount / 3)
        return freq.filterValues { it >= threshold }.keys
    }

    private fun groupLinesIntoBlocks(
        lines: List<PositionedLine>,
        documentId: String,
        pageIndex: Int,
        repeatedFurnitureKeys: Set<String>,
        startOrderIndex: Int
    ): List<DocumentBlock> {
        if (lines.isEmpty()) return emptyList()

        // Column detection: check if substantial left & right lines exist separated around x=0.48..0.52
        val leftLines = lines.filter { it.rect.right < 0.50f }
        val rightLines = lines.filter { it.rect.left > 0.50f }
        val isTwoColumn = leftLines.size >= 5 && rightLines.size >= 5

        val orderedLines = if (isTwoColumn) {
            val fullWidthTop = lines.filter {
                it.rect.left < 0.45f && it.rect.right > 0.55f && it.rect.top < 0.35f
            }
            val leftCol = lines.filter { it !in fullWidthTop && it.rect.left < 0.49f }
                .sortedBy { it.rect.top }
            val rightCol = lines.filter { it !in fullWidthTop && it !in leftCol }
                .sortedBy { it.rect.top }
            fullWidthTop.sortedBy { it.rect.top } + leftCol + rightCol
        } else {
            lines
        }

        val blocks = mutableListOf<DocumentBlock>()
        var order = startOrderIndex
        val bodyFontSize = lines.map { it.fontSize }.sorted().let { it[it.size / 2] }

        val currentText = StringBuilder()
        val currentRects = mutableListOf<NormalizedRect>()
        var currentType = BlockType.PARAGRAPH

        fun flushBlock() {
            val text = currentText.toString().trim()
            if (text.isNotBlank()) {
                blocks.add(
                    DocumentBlock(
                        id = "${documentId}_p${pageIndex}_b$order",
                        documentId = documentId,
                        orderIndex = order++,
                        type = currentType,
                        headingLevel = if (currentType == BlockType.HEADING) 2 else 0,
                        displayText = text,
                        speakableText = text,
                        anchor = SourceAnchor(pageIndex = pageIndex, rects = currentRects.toList()),
                        includeInSpeech = currentType != BlockType.PAGE_FURNITURE
                    )
                )
            }
            currentText.clear()
            currentRects.clear()
            currentType = BlockType.PARAGRAPH
        }

        var prevLine: PositionedLine? = null
        for (line in orderedLines) {
            val trimmed = line.text.trim()
            if (trimmed.isEmpty()) continue

            val normKey = trimmed.replace(Regex("""\d+"""), "#").lowercase()
            val isEdgeBand = line.rect.top < 0.08f || line.rect.bottom > 0.92f
            val isStandalonePageNum = isEdgeBand && (trimmed.matches(Regex("""^\d{1,4}$""")) ||
                    trimmed.matches(Regex("""^(?i)page\s+\d+(\s+of\s+\d+)?$""")))
            val isRepeatedFurniture = isEdgeBand && repeatedFurnitureKeys.contains(normKey)

            if (isStandalonePageNum || isRepeatedFurniture) {
                flushBlock()
                blocks.add(
                    DocumentBlock(
                        id = "${documentId}_p${pageIndex}_f$order",
                        documentId = documentId,
                        orderIndex = order++,
                        type = BlockType.PAGE_FURNITURE,
                        displayText = trimmed,
                        speakableText = "",
                        anchor = SourceAnchor(pageIndex = pageIndex, rects = listOf(line.rect)),
                        includeInSpeech = false
                    )
                )
                prevLine = null
                continue
            }

            val isHeadingLine = line.fontSize > bodyFontSize * 1.18f && trimmed.length < 120
            val verticalGap = prevLine?.let { abs(line.rect.top - it.rect.bottom) } ?: 0f
            val columnJump = prevLine?.let { abs(line.rect.left - it.rect.left) > 0.25f } ?: false

            if (prevLine != null && (verticalGap > 0.025f || columnJump || isHeadingLine != (currentType == BlockType.HEADING))) {
                flushBlock()
            }

            if (currentText.isEmpty()) {
                currentType = if (isHeadingLine) BlockType.HEADING else BlockType.PARAGRAPH
            }

            // Dehyphenate soft line-break hyphens
            val curStr = currentText.toString()
            if (curStr.endsWith("-") && curStr.length >= 2 && curStr[curStr.length - 2].isLetter() && trimmed[0].isLowerCase()) {
                currentText.deleteCharAt(currentText.length - 1)
                currentText.append(trimmed)
            } else {
                if (currentText.isNotEmpty()) currentText.append(' ')
                currentText.append(trimmed)
            }
            currentRects.add(line.rect)
            prevLine = line
        }
        flushBlock()

        return blocks
    }

    /**
     * Collects positioned lines with normalized coordinates [0..1] on a single PDF page.
     */
    private class PageLineCollector(
        private val pageIndex: Int,
        private val pageWidth: Float,
        private val pageHeight: Float
    ) : PDFTextStripper() {

        private val lines = mutableListOf<PositionedLine>()

        override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
            if (text.isNullOrBlank() || textPositions.isNullOrEmpty()) return

            var minX = Float.MAX_VALUE
            var minY = Float.MAX_VALUE
            var maxX = 0f
            var maxY = 0f
            var fontSum = 0f

            for (tp in textPositions) {
                val x = tp.xDirAdj
                val yTop = tp.yDirAdj - tp.heightDir
                val xRight = x + tp.widthDirAdj
                val yBottom = tp.yDirAdj

                if (x < minX) minX = x
                if (yTop < minY) minY = yTop
                if (xRight > maxX) maxX = xRight
                if (yBottom > maxY) maxY = yBottom
                fontSum += tp.fontSizeInPt
            }

            val rect = NormalizedRect(
                left = (minX / pageWidth).coerceIn(0f, 1f),
                top = (minY / pageHeight).coerceIn(0f, 1f),
                right = (maxX / pageWidth).coerceIn(0f, 1f),
                bottom = (maxY / pageHeight).coerceIn(0f, 1f)
            )
            val avgFont = if (textPositions.isNotEmpty()) fontSum / textPositions.size else 11f
            lines.add(PositionedLine(pageIndex, text, rect, avgFont))
        }

        fun getSortedLines(): List<PositionedLine> = lines
    }

    /**
     * Legacy helper retained for compatibility with simple stream callers.
     */
    fun extractText(inputStream: InputStream): PdfExtractResult {
        var document: PDDocument? = null
        try {
            document = PDDocument.load(inputStream)
            if (document.isEncrypted) {
                throw PdfExtractionException("The PDF document is password-protected.", isEncrypted = true)
            }
            val pageCount = document.numberOfPages
            if (pageCount == 0) return PdfExtractResult("", 0, false)

            val stripper = PDFTextStripper().apply {
                sortByPosition = true
                startPage = 1
                endPage = pageCount
            }
            val writer = StringWriter()
            stripper.writeText(document, writer)
            val extractedText = writer.toString().trim()
            val alphaCount = extractedText.count { it.isLetterOrDigit() }
            val isScanned = (pageCount > 0 && (alphaCount / pageCount) < 25)
            return PdfExtractResult(extractedText, pageCount, isScanned)
        } catch (e: InvalidPasswordException) {
            throw PdfExtractionException("The PDF document is password-protected.", isEncrypted = true)
        } catch (e: PdfExtractionException) {
            throw e
        } catch (e: Exception) {
            throw PdfExtractionException("Failed to parse PDF document: ${e.localizedMessage ?: "Corrupted file"}")
        } finally {
            try { document?.close() } catch (_: Exception) {}
        }
    }
}
