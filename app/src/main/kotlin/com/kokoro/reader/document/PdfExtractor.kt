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

    private var appContext: Context? = null
    private var layoutDetector: PPDocLayoutOnnxDetector? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        PDFBoxResourceLoader.init(context.applicationContext)
    }

    private fun getLayoutDetector(): PPDocLayoutOnnxDetector? {
        val ctx = appContext ?: return null
        return layoutDetector ?: synchronized(this) {
            layoutDetector ?: PPDocLayoutOnnxDetector(ctx).also { layoutDetector = it }
        }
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
            val pageRoutes = mutableMapOf<Int, PageRouteDecision>()
            val scannedPages = mutableListOf<Int>()

            for (pageIdx in 0 until pageCount) {
                val page = document.getPage(pageIdx)
                val cropBox = page.cropBox
                val rotation = page.rotation
                val pageW = if (rotation == 90 || rotation == 270) cropBox.height else cropBox.width
                val pageH = if (rotation == 90 || rotation == 270) cropBox.width else cropBox.height
                val hasImages = try {
                    page.resources?.xObjectNames?.any() == true
                } catch (_: Exception) { false }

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
                        columnGapScore = if (hasCenterSplit) 0.5f else 0f,
                        hasEmbeddedImages = hasImages
                    )
                )
                pageRoutes[pageIdx] = route.decision
                Log.d(TAG, "Page $pageIdx route=${route.decision} conf=${route.confidence} (${route.reason})")

                when (route.decision) {
                    PageRouteDecision.FULL_PAGE_OCR, PageRouteDecision.TARGETED_OCR -> {
                        scannedPages.add(pageIdx)
                        if (rawLines.isNotEmpty() && route.decision == PageRouteDecision.TARGETED_OCR) {
                            allPageLines[pageIdx] = GeometricReadingOrder.orderLines(rawLines) { it.rect }
                        }
                    }
                    PageRouteDecision.PP_DOCLAYOUT_S, PageRouteDecision.GEOMETRIC_XY_CUT -> {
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

            val needsRenderer = (enableOcrFallback && scannedPages.isNotEmpty()) ||
                pageRoutes.values.any { it == PageRouteDecision.PP_DOCLAYOUT_S }
            var pdfRenderer: PdfRenderer? = null
            var pfd: ParcelFileDescriptor? = null
            if (needsRenderer) {
                try {
                    pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
                    pdfRenderer = PdfRenderer(pfd)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not open PdfRenderer: ${e.message}")
                }
            }

            try {
                for (pageIdx in 0 until pageCount) {
                    val nativeLines = allPageLines[pageIdx]
                    val pageDetections = if (pageRoutes[pageIdx] == PageRouteDecision.PP_DOCLAYOUT_S &&
                        pdfRenderer != null && pageIdx < pdfRenderer.pageCount
                    ) {
                        runLayoutOnPage(pdfRenderer, pageIdx)
                    } else emptyList()

                    val pageBlocks = mutableListOf<DocumentBlock>()
                    if (nativeLines != null) {
                        val grouped = groupLinesIntoBlocks(
                            lines = nativeLines,
                            documentId = documentId,
                            pageIndex = pageIdx,
                            repeatedFurnitureKeys = repeatedFurnitureKeys,
                            startOrderIndex = orderIdx,
                            layoutDetections = pageDetections
                        )
                        // Content Integrity check: recover conservatively if unexplained token loss occurs
                        val integrity = ContentIntegrity.verifyPageIntegrity(
                            pageIndex = pageIdx,
                            sourceTexts = nativeLines.map { it.text },
                            outputBlocks = grouped
                        )
                        if (integrity.fallbackTriggered) {
                            val conservative = groupLinesIntoBlocks(
                                lines = nativeLines,
                                documentId = documentId,
                                pageIndex = pageIdx,
                                repeatedFurnitureKeys = emptySet(),
                                startOrderIndex = orderIdx,
                                layoutDetections = emptyList()
                            )
                            pageBlocks.addAll(conservative)
                        } else {
                            pageBlocks.addAll(grouped)
                        }
                        orderIdx += pageBlocks.size
                    }

                    if (pageIdx in scannedPages) {
                        val renderer = pdfRenderer
                        if (renderer != null && pageIdx < renderer.pageCount) {
                            val nativeRects = nativeLines?.map { it.rect }.orEmpty()
                            val nativeTextJoined = nativeLines?.joinToString(" ") { it.text }?.lowercase().orEmpty()
                            val ocrBlocks = runOcrOnPage(renderer, pageIdx, documentId, orderIdx)
                                .filter { b ->
                                    if (nativeRects.isEmpty()) true
                                    else {
                                        val firstRect = b.anchor.rects.firstOrNull()
                                        val overlapsGeom = firstRect != null && DocumentRouter.overlapsNative(firstRect, nativeRects, iouThreshold = 0.75f)
                                        val textAlreadyPresent = b.displayText.trim().lowercase().let { t ->
                                            t.length >= 12 && nativeTextJoined.contains(t.take(24))
                                        }
                                        !(overlapsGeom && textAlreadyPresent)
                                    }
                                }
                            pageBlocks.addAll(ocrBlocks)
                            orderIdx += ocrBlocks.size
                            if (ocrBlocks.isNotEmpty()) ocrPagesCount++
                        }
                    }
                    blocks.addAll(pageBlocks)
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

    private fun runLayoutOnPage(renderer: PdfRenderer, pageIndex: Int): List<LayoutDetection> {
        val detector = getLayoutDetector() ?: return emptyList()
        var page: PdfRenderer.Page? = null
        var bitmap: Bitmap? = null
        return try {
            page = renderer.openPage(pageIndex)
            val scale = (960f / maxOf(page.width, page.height).coerceAtLeast(1)).coerceIn(0.5f, 1.5f)
            val w = (page.width * scale).toInt().coerceAtLeast(64)
            val h = (page.height * scale).toInt().coerceAtLeast(64)
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            detector.detect(bitmap)
        } catch (e: Exception) {
            Log.w(TAG, "Layout detection page $pageIndex error: ${e.message}")
            emptyList()
        } finally {
            try { page?.close() } catch (_: Exception) {}
            try { bitmap?.recycle() } catch (_: Exception) {}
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
        startOrderIndex: Int,
        layoutDetections: List<LayoutDetection> = emptyList()
    ): List<DocumentBlock> {
        if (lines.isEmpty()) return emptyList()

        // Extract structured tables inside PP-DocLayout-S table regions first so cells aren't flattened
        val tableDetections = layoutDetections.filter { it.blockType == BlockType.TABLE }
        val consumedLineIndices = mutableSetOf<Int>()
        val tableBlocks = mutableListOf<Pair<Float, DocumentBlock>>()
        var order = startOrderIndex

        for (tblDet in tableDetections) {
            val tblIndices = lines.indices.filter { idx ->
                val r = lines[idx].rect
                val cx = (r.left + r.right) * 0.5f
                val cy = (r.top + r.bottom) * 0.5f
                cx in tblDet.rect.left..tblDet.rect.right && cy in tblDet.rect.top..tblDet.rect.bottom
            }
            if (tblIndices.size >= 4) {
                val tbl = TableReconstructor.reconstructFromSpans(
                    tblIndices.map { TableCellSpan(lines[it].text, lines[it].rect) }
                )
                if (tbl != null) {
                    consumedLineIndices.addAll(tblIndices)
                    tableBlocks.add(
                        tblDet.rect.top to DocumentBlock(
                            id = "${documentId}_p${pageIndex}_tbl_${order++}",
                            documentId = documentId,
                            orderIndex = order,
                            type = BlockType.TABLE,
                            displayText = tbl.toDisplayText(),
                            speakableText = tbl.toSpeakableText(),
                            anchor = SourceAnchor(pageIndex = pageIndex, rects = listOf(tbl.bounds)),
                            includeInSpeech = true
                        )
                    )
                }
            }
        }

        val remainingLines = lines.indices.filter { it !in consumedLineIndices }.map { lines[it] }
        if (remainingLines.isEmpty()) {
            return tableBlocks.sortedBy { it.first }.map { it.second }
        }

        val orderedLines = GeometricReadingOrder.orderLines(remainingLines) { it.rect }

        val blocks = mutableListOf<DocumentBlock>()
        val bodyFontSize = remainingLines.map { it.fontSize }.sorted().let { it[it.size / 2] }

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
            val isBulletStart = Regex("""^[•◦▪▫●○◆◇►▸‣⁃✓✔]\s*""").containsMatchIn(trimmed) ||
                Regex("""^[-–—]\s+[A-Za-z]""").containsMatchIn(trimmed)
            val verticalGap = prevLine?.let { abs(line.rect.top - it.rect.bottom) } ?: 0f
            val prevEndedTerminally = prevLine?.text?.trimEnd()?.let { pt ->
                pt.endsWith('.') || pt.endsWith('?') || pt.endsWith('!') || pt.endsWith(':')
            } ?: true
            val leftDelta = prevLine?.let { abs(line.rect.left - it.rect.left) } ?: 0f
            // Allow hanging indents (up to ~14% width) when line is tight continuation of an unclosed title/entry
            val isHangingContinuation = prevLine != null && verticalGap <= 0.018f && leftDelta <= 0.14f && !prevEndedTerminally && !isBulletStart
            val columnJump = prevLine != null && !isHangingContinuation && leftDelta > 0.25f

            if (prevLine != null && (isBulletStart || verticalGap > 0.025f || columnJump || isHeadingLine != (currentType == BlockType.HEADING))) {
                flushBlock()
            }

            if (currentText.isEmpty()) {
                currentType = when {
                    isHeadingLine -> BlockType.HEADING
                    isBulletStart -> BlockType.LIST_ITEM
                    else -> BlockType.PARAGRAPH
                }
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

        if (tableBlocks.isEmpty()) return blocks
        // Merge reconstructed table blocks back into reading order by Y-position
        val merged = (blocks.map { (it.anchor.rects.firstOrNull()?.top ?: 0f) to it } + tableBlocks)
            .sortedBy { it.first }
            .map { it.second }
        return merged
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
            val cleanText = ProsodyController.cleanExtractionArtefacts(text)
            if (cleanText.isNotBlank()) {
                lines.add(PositionedLine(pageIndex, cleanText, rect, avgFont))
            }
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
