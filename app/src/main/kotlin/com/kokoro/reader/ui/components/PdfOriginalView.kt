package com.kokoro.reader.ui.components

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.ui.theme.MintAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Renders original PDF pages using Android's PdfRenderer with bounded LRU bitmap caching,
 * pinch-to-zoom/pan, and synchronized highlight overlays mapped to SourceAnchor rects.
 */
@Composable
fun PdfOriginalView(
    pdfFilePath: String,
    activePageIndex: Int,
    activeRects: List<NormalizedRect>,
    autoScrollEnabled: Boolean,
    onSurfaceTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val file = remember(pdfFilePath) { File(pdfFilePath) }
    var pageCount by remember { mutableStateOf(0) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    val rendererHolder = remember(pdfFilePath) {
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        try {
            if (file.exists()) {
                pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                renderer = PdfRenderer(pfd)
                pageCount = renderer.pageCount
            }
        } catch (_: Exception) {}
        Pair(pfd, renderer)
    }

    val bitmapCache = remember(pdfFilePath) {
        // Bounded ~24 MB LRU cache for rendered page tiles
        object : LruCache<Int, Bitmap>(24 * 1024) {
            override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    DisposableEffect(pdfFilePath) {
        onDispose {
            try { rendererHolder.second?.close() } catch (_: Exception) {}
            try { rendererHolder.first?.close() } catch (_: Exception) {}
            bitmapCache.evictAll()
        }
    }

    val listState = rememberLazyListState()

    LaunchedEffect(activePageIndex, autoScrollEnabled) {
        if (autoScrollEnabled && activePageIndex in 0 until pageCount) {
            listState.animateScrollToItem(activePageIndex)
        }
    }

    val renderer = rendererHolder.second
    if (renderer == null || pageCount == 0) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = "Original PDF layout unavailable for this document.",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(onTap = { onSurfaceTap() })
            }
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val newScale = (zoomScale * zoom).coerceIn(1f, 3.2f)
                    zoomScale = newScale
                    panOffset = if (newScale > 1.01f) {
                        Offset(
                            x = (panOffset.x + pan.x).coerceIn(-600f, 600f),
                            y = (panOffset.y + pan.y).coerceIn(-600f, 600f)
                        )
                    } else {
                        Offset.Zero
                    }
                }
            }
    ) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = 64.dp, bottom = 140.dp, start = 8.dp, end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = zoomScale,
                    scaleY = zoomScale,
                    translationX = panOffset.x,
                    translationY = panOffset.y
                )
        ) {
            items(pageCount, key = { it }) { pageIndex ->
                PdfPageItem(
                    renderer = renderer,
                    pageIndex = pageIndex,
                    bitmapCache = bitmapCache,
                    highlightRects = if (pageIndex == activePageIndex) activeRects else emptyList()
                )
            }
        }
    }
}

@Composable
private fun PdfPageItem(
    renderer: PdfRenderer,
    pageIndex: Int,
    bitmapCache: LruCache<Int, Bitmap>,
    highlightRects: List<NormalizedRect>
) {
    var bitmap by remember(pageIndex) { mutableStateOf(bitmapCache.get(pageIndex)) }
    var aspectRatio by remember(pageIndex) { mutableFloatStateOf(0.75f) }

    LaunchedEffect(pageIndex) {
        val cached = bitmapCache.get(pageIndex)
        if (cached != null) {
            bitmap = cached
            aspectRatio = cached.width.toFloat() / cached.height.coerceAtLeast(1)
        } else {
            val rendered = withContext(Dispatchers.IO) {
                synchronized(renderer) {
                    try {
                        renderer.openPage(pageIndex).use { page ->
                            val targetW = 1280
                            val targetH = ((targetW.toFloat() / page.width.coerceAtLeast(1)) * page.height).toInt().coerceIn(200, 2200)
                            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bmp
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            if (rendered != null) {
                bitmapCache.put(pageIndex, rendered)
                bitmap = rendered
                aspectRatio = rendered.width.toFloat() / rendered.height.coerceAtLeast(1)
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio)
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "Page ${pageIndex + 1}",
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize()
            )
            if (highlightRects.isNotEmpty()) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    for (r in highlightRects) {
                        val left = r.left * size.width
                        val top = r.top * size.height
                        val w = ((r.right - r.left) * size.width).coerceAtLeast(8f)
                        val h = ((r.bottom - r.top) * size.height).coerceAtLeast(10f)
                        drawRect(
                            color = MintAccent.copy(alpha = 0.32f),
                            topLeft = Offset(left, top),
                            size = Size(w, h)
                        )
                    }
                }
            }
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "Rendering page ${pageIndex + 1}…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
