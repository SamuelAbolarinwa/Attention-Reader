package com.kokoro.reader.document

import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.data.model.SourceAnchor
import java.util.concurrent.TimeUnit

/**
 * Offline bundled Latin OCR using ML Kit Text Recognition v2.
 * Used selectively on scanned PDF pages and camera/gallery text scans.
 */
object OcrProcessor {

    private const val TAG = "OcrProcessor"

    fun recognizeBitmapBlocks(
        bitmap: Bitmap,
        documentId: String,
        pageIndex: Int,
        startOrderIndex: Int
    ): List<DocumentBlock> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val result = Tasks.await(recognizer.process(image), 20, TimeUnit.SECONDS)
            val w = bitmap.width.coerceAtLeast(1).toFloat()
            val h = bitmap.height.coerceAtLeast(1).toFloat()

            val blocks = mutableListOf<DocumentBlock>()
            var order = startOrderIndex
            for (textBlock in result.textBlocks) {
                val text = textBlock.text.trim().replace(Regex("""\s+"""), " ")
                if (text.isBlank()) continue

                val box = textBlock.boundingBox
                val rects = if (box != null) {
                    listOf(
                        NormalizedRect(
                            left = (box.left / w).coerceIn(0f, 1f),
                            top = (box.top / h).coerceIn(0f, 1f),
                            right = (box.right / w).coerceIn(0f, 1f),
                            bottom = (box.bottom / h).coerceIn(0f, 1f)
                        )
                    )
                } else emptyList()

                blocks.add(
                    DocumentBlock(
                        id = "${documentId}_ocr_p${pageIndex}_$order",
                        documentId = documentId,
                        orderIndex = order++,
                        type = BlockType.PARAGRAPH,
                        displayText = text,
                        speakableText = text,
                        anchor = SourceAnchor(pageIndex = pageIndex, rects = rects),
                        confidence = 0.85f
                    )
                )
            }
            blocks
        } catch (e: Exception) {
            Log.w(TAG, "OCR failed on page $pageIndex: ${e.message}")
            emptyList()
        } finally {
            try {
                recognizer.close()
            } catch (_: Exception) {}
        }
    }
}
