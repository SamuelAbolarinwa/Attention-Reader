package com.kokoro.reader.document

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.NormalizedRect
import java.nio.FloatBuffer

/**
 * PP-DocLayout-S 23-class taxonomy and 480x480 RGB preprocessing contract
 * matching PaddlePaddle/PP-DocLayout-S and stefanj0/PP-DocLayout-S-ONNX.
 */
object PPDocLayoutS {
    const val INPUT_SIZE = 480
    const val ASSET_PATH = "layout/pp_doclayout_s.onnx"

    val LABELS = listOf(
        "paragraph_title", // 0
        "image",           // 1
        "text",            // 2
        "number",          // 3
        "abstract",        // 4
        "content",         // 5
        "figure_title",    // 6
        "formula",         // 7
        "table",           // 8
        "table_title",     // 9
        "reference",       // 10
        "doc_title",       // 11
        "footnote",        // 12
        "header",          // 13
        "algorithm",       // 14
        "footer",          // 15
        "seal",            // 16
        "chart_title",     // 17
        "chart",           // 18
        "formula_number",  // 19
        "header_image",    // 20
        "footer_image",    // 21
        "aside_text"       // 22
    )

    fun labelForId(classId: Int): String = LABELS.getOrElse(classId) { "text" }

    fun toBlockType(label: String): BlockType = when (label) {
        "doc_title", "paragraph_title", "abstract", "table_title", "chart_title" -> BlockType.HEADING
        "image", "seal", "chart" -> BlockType.IMAGE
        "figure_title" -> BlockType.CAPTION
        "formula" -> BlockType.EQUATION
        "table" -> BlockType.TABLE
        "footnote", "formula_number" -> BlockType.FOOTNOTE
        "header", "footer", "number", "header_image", "footer_image" -> BlockType.PAGE_FURNITURE
        else -> BlockType.PARAGRAPH
    }
}

data class LayoutDetection(
    val classId: Int,
    val label: String,
    val blockType: BlockType,
    val confidence: Float,
    val rect: NormalizedRect
)

/**
 * Real ONNX Runtime wrapper for PP-DocLayout-S (4.9 MB, 23 classes).
 * Loaded lazily and invoked selectively only on complex or ambiguous PDF pages.
 */
class PPDocLayoutOnnxDetector(private val context: Context) : AutoCloseable {
    companion object {
        private const val TAG = "PPDocLayoutS"
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        fun decodeDetections(
            rows: Array<*>,
            count: Int,
            origW: Int,
            origH: Int,
            minScore: Float = 0.35f
        ): List<LayoutDetection> {
            val list = ArrayList<LayoutDetection>(count)
            val wF = origW.coerceAtLeast(1).toFloat()
            val hF = origH.coerceAtLeast(1).toFloat()
            for (i in 0 until count.coerceAtMost(rows.size)) {
                val row = rows[i] as? FloatArray ?: continue
                if (row.size < 6) continue
                val clsId = row[0].toInt()
                val score = row[1]
                if (score < minScore) continue
                val label = PPDocLayoutS.labelForId(clsId)
                val rect = NormalizedRect(
                    left = (row[2] / wF).coerceIn(0f, 1f),
                    top = (row[3] / hF).coerceIn(0f, 1f),
                    right = (row[4] / wF).coerceIn(0f, 1f),
                    bottom = (row[5] / hF).coerceIn(0f, 1f)
                )
                if (rect.right > rect.left && rect.bottom > rect.top) {
                    list.add(
                        LayoutDetection(
                            classId = clsId,
                            label = label,
                            blockType = PPDocLayoutS.toBlockType(label),
                            confidence = score,
                            rect = rect
                        )
                    )
                }
            }
            return list
        }
    }

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private val lock = Any()

    private fun ensureSession(): OrtSession? = synchronized(lock) {
        session?.let { return@synchronized it }
        return try {
            val ortEnv = OrtEnvironment.getEnvironment()
            val modelBytes = context.assets.open(PPDocLayoutS.ASSET_PATH).use { it.readBytes() }
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val created = ortEnv.createSession(modelBytes, opts)
            env = ortEnv
            session = created
            Log.i(TAG, "PP-DocLayout-S ONNX session initialized (${modelBytes.size} bytes)")
            created
        } catch (t: Throwable) {
            Log.w(TAG, "Could not initialize PP-DocLayout-S ONNX: ${t.message}")
            null
        }
    }

    fun detect(bitmap: Bitmap, minScore: Float = 0.35f): List<LayoutDetection> {
        val sess = ensureSession() ?: return emptyList()
        val ortEnv = env ?: return emptyList()

        val origW = bitmap.width.coerceAtLeast(1)
        val origH = bitmap.height.coerceAtLeast(1)
        val startMs = SystemClock.elapsedRealtime()

        val resized = Bitmap.createScaledBitmap(bitmap, PPDocLayoutS.INPUT_SIZE, PPDocLayoutS.INPUT_SIZE, true)
        val pixels = IntArray(PPDocLayoutS.INPUT_SIZE * PPDocLayoutS.INPUT_SIZE)
        resized.getPixels(pixels, 0, PPDocLayoutS.INPUT_SIZE, 0, 0, PPDocLayoutS.INPUT_SIZE, PPDocLayoutS.INPUT_SIZE)
        if (resized !== bitmap) resized.recycle()

        val planeSize = PPDocLayoutS.INPUT_SIZE * PPDocLayoutS.INPUT_SIZE
        val imgBuf = FloatBuffer.allocate(3 * planeSize)
        for (i in 0 until planeSize) {
            val px = pixels[i]
            val r = ((px shr 16) and 0xFF) / 255.0f
            val g = ((px shr 8) and 0xFF) / 255.0f
            val b = (px and 0xFF) / 255.0f
            imgBuf.put(i, (r - MEAN[0]) / STD[0])
            imgBuf.put(planeSize + i, (g - MEAN[1]) / STD[1])
            imgBuf.put(2 * planeSize + i, (b - MEAN[2]) / STD[2])
        }
        imgBuf.rewind()

        val sfBuf = FloatBuffer.wrap(
            floatArrayOf(
                PPDocLayoutS.INPUT_SIZE.toFloat() / origH.toFloat(),
                PPDocLayoutS.INPUT_SIZE.toFloat() / origW.toFloat()
            )
        )

        var imgTensor: OnnxTensor? = null
        var sfTensor: OnnxTensor? = null
        var results: OrtSession.Result? = null
        return try {
            imgTensor = OnnxTensor.createTensor(ortEnv, imgBuf, longArrayOf(1, 3, 480, 480))
            sfTensor = OnnxTensor.createTensor(ortEnv, sfBuf, longArrayOf(1, 2))
            results = sess.run(mapOf("image" to imgTensor, "scale_factor" to sfTensor))

            val detsRaw = results[0].value as? Array<*> ?: return emptyList()
            val numDetsRaw = results.get(1).value
            val count = when (numDetsRaw) {
                is IntArray -> numDetsRaw.firstOrNull() ?: detsRaw.size
                is LongArray -> numDetsRaw.firstOrNull()?.toInt() ?: detsRaw.size
                else -> detsRaw.size
            }.coerceIn(0, detsRaw.size)

            val out = decodeDetections(detsRaw, count, origW, origH, minScore)
            Log.d(TAG, "PP-DocLayout-S detected ${out.size} regions in ${SystemClock.elapsedRealtime() - startMs}ms")
            out
        } catch (t: Throwable) {
            Log.w(TAG, "PP-DocLayout-S inference failed: ${t.message}")
            emptyList()
        } finally {
            try { results?.close() } catch (_: Exception) {}
            try { imgTensor?.close() } catch (_: Exception) {}
            try { sfTensor?.close() } catch (_: Exception) {}
        }
    }

    override fun close() {
        synchronized(lock) {
            try { session?.close() } catch (_: Exception) {}
            session = null
        }
    }


}

/**
 * Recursive XY-Cut geometric reading-order reconstructor for single, two-column,
 * and mixed-width academic pages.
 */
object GeometricReadingOrder {

    fun <T> orderLines(
        lines: List<T>,
        rectOf: (T) -> NormalizedRect
    ): List<T> {
        if (lines.size <= 1) return lines
        return xyCut(lines, rectOf, depth = 0)
    }

    private fun <T> xyCut(
        items: List<T>,
        rectOf: (T) -> NormalizedRect,
        depth: Int
    ): List<T> {
        if (items.size <= 1 || depth > 8) {
            return items.sortedWith(compareBy({ rectOf(it).top }, { rectOf(it).left }))
        }

        // 1. Vertical X-cut FIRST when a wide gutter separates overlapping multi-line columns.
        // Avoid splitting CVs, bibliographies, right-aligned dates, hanging indents, or
        // short title continuation lines on a small horizontal gap.
        val xSorted = items.sortedBy { rectOf(it).left }
        var maxXRight = rectOf(xSorted[0]).right
        for (i in 1 until xSorted.size) {
            val r = rectOf(xSorted[i])
            val gap = r.left - maxXRight
            if (gap >= 0.08f && items.size >= 3) {
                val leftCol = xSorted.subList(0, i)
                val rightCol = xSorted.subList(i, xSorted.size)
                val leftMinY = leftCol.minOf { rectOf(it).top }
                val leftMaxY = leftCol.maxOf { rectOf(it).bottom }
                val rightMinY = rightCol.minOf { rectOf(it).top }
                val rightMaxY = rightCol.maxOf { rectOf(it).bottom }
                val yOverlap = (minOf(leftMaxY, rightMaxY) - maxOf(leftMinY, rightMinY)).coerceAtLeast(0f)
                val isGenuineMultiColumn = leftCol.size >= 2 && yOverlap >= 0.04f
                if (isGenuineMultiColumn) {
                    return xyCut(leftCol, rectOf, depth + 1) + xyCut(rightCol, rectOf, depth + 1)
                }
            }
            if (r.right > maxXRight) maxXRight = r.right
        }

        // 2. Horizontal Y-cut to separate full-width headers/titles/abstracts from column bands
        val ySorted = items.sortedBy { rectOf(it).top }
        var maxYBottom = rectOf(ySorted[0]).bottom
        for (i in 1 until ySorted.size) {
            val r = rectOf(ySorted[i])
            if (r.top - maxYBottom > 0.028f) {
                val topGroup = ySorted.subList(0, i)
                val bottomGroup = ySorted.subList(i, ySorted.size)
                return xyCut(topGroup, rectOf, depth + 1) + xyCut(bottomGroup, rectOf, depth + 1)
            }
            if (r.bottom > maxYBottom) maxYBottom = r.bottom
        }

        // Same visual baseline bucket (within 1% of page height) orders left-to-right
        return items.sortedWith(compareBy({ (rectOf(it).top * 100f).toInt() }, { rectOf(it).left }))
    }
}
