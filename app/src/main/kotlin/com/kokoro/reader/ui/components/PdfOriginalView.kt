package com.kokoro.reader.ui.components

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.ui.theme.getHighlightColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Renders original PDF pages using Android's PdfRenderer with:
 * - Strict viewport clipping (.clipToBounds on non-transformed parent) so zoomed/panned PDF
 *   content can NEVER bleed behind the status bar, toolbar, playback bar, or navigation bar.
 * - Bounded LRU bitmap caching.
 * - Viewport-aware pinch/double-tap zoom with pan preservation.
 * - Return-to-reading sync directly to active page and horizontal/vertical rect position.
 */
@Composable
fun PdfOriginalView(
    pdfFilePath: String,
    activePageIndex: Int,
    activeRects: List<NormalizedRect>,
    highlightColorName: String = "BLUE",
    autoScrollEnabled: Boolean,
    returnSignal: Int = 0,
    topContentPaddingDp: Float = 8f,
    bottomContentPaddingDp: Float = 16f,
    onSurfaceTap: () -> Unit,
    onManualScrollAway: () -> Unit = {},
    onActivePageOffScreenChanged: (Boolean) -> Unit = {},
    onActiveDirectionChanged: (isBelowViewport: Boolean) -> Unit = {},
    onLongPressPage: (pageIndex: Int, normX: Float, normY: Float) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier
) {
    val file = remember(pdfFilePath) { File(pdfFilePath) }
    var pageCount by remember { mutableStateOf(0) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var isProgrammaticScroll by remember { mutableStateOf(false) }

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

    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = activePageIndex.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
    )

    // Pre-render immediate adjacent pages in the background after opening so scrolling feels instant
    LaunchedEffect(activePageIndex, pageCount, rendererHolder.second) {
        val activeRenderer = rendererHolder.second ?: return@LaunchedEffect
        if (pageCount <= 1) return@LaunchedEffect
        val adjacent = listOf(activePageIndex + 1, activePageIndex - 1)
            .filter { it in 0 until pageCount && bitmapCache.get(it) == null }
        if (adjacent.isEmpty()) return@LaunchedEffect
        // Small head start so the active visible page acquires the renderer lock first
        delay(80)
        withContext(Dispatchers.IO) {
            for (adjIdx in adjacent) {
                if (!isActive) break
                if (bitmapCache.get(adjIdx) != null) continue
                val rendered = synchronized(activeRenderer) {
                    if (!isActive) return@synchronized null
                    try {
                        val page = activeRenderer.openPage(adjIdx)
                        val targetW = 1120
                        val targetH = ((targetW.toFloat() / page.width.coerceAtLeast(1)) * page.height).toInt().coerceAtLeast(100)
                        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(android.graphics.Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        page.close()
                        bmp
                    } catch (_: Exception) {
                        null
                    }
                }
                if (rendered != null) {
                    bitmapCache.put(adjIdx, rendered)
                }
            }
        }
    }

    // Scroll to active page & gently reveal target rect horizontally/vertically while preserving zoom
    LaunchedEffect(activePageIndex, autoScrollEnabled, returnSignal) {
        if ((autoScrollEnabled || returnSignal > 0) && activePageIndex in 0 until pageCount) {
            isProgrammaticScroll = true
            try {
                val targetRect = activeRects.firstOrNull()
                if (returnSignal > 0 && zoomScale > 1.05f && containerSize.width > 0 && targetRect != null) {
                    val centerNormX = ((targetRect.left + targetRect.right) * 0.5f).coerceIn(0f, 1f)
                    val desiredShiftX = (0.5f - centerNormX) * containerSize.width * zoomScale
                    val maxX = ((containerSize.width * (zoomScale - 1f)) / 2f).coerceAtLeast(0f)
                    val maxY = ((containerSize.height * (zoomScale - 1f)) / 2f).coerceAtLeast(0f)
                    panOffset = Offset(
                        x = desiredShiftX.coerceIn(-maxX, maxX),
                        y = panOffset.y.coerceIn(-maxY, maxY)
                    )
                } else if (returnSignal > 0 && zoomScale <= 1.05f) {
                    panOffset = Offset.Zero
                }
                val itemOffset = if (targetRect != null && containerSize.height > 0) {
                    -(containerSize.height * (targetRect.top - 0.25f).coerceAtLeast(0f)).toInt()
                } else 0
                listState.animateScrollToItem(activePageIndex, scrollOffset = itemOffset.coerceAtMost(0))
            } finally {
                isProgrammaticScroll = false
            }
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (scrolling && !isProgrammaticScroll) {
                    onManualScrollAway()
                }
            }
    }

    LaunchedEffect(listState, activePageIndex) {
        snapshotFlow {
            val vis = listState.layoutInfo.visibleItemsInfo
            val firstVis = vis.firstOrNull()?.index ?: 0
            val offScreen = vis.none { it.index == activePageIndex }
            offScreen to (activePageIndex >= firstVis)
        }.distinctUntilChanged().collect { (offScreen, isBelow) ->
            onActivePageOffScreenChanged(offScreen)
            onActiveDirectionChanged(isBelow)
        }
    }

    val renderer = rendererHolder.second
    if (renderer == null || pageCount == 0) {
        Box(modifier = modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
            Text(
                text = "Original PDF layout unavailable for this document.",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    // Non-transformed clipped viewport: guarantees scaled/translated PDF pages cannot bleed out
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .clipToBounds()
            .onSizeChanged { containerSize = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onSurfaceTap() },
                    onDoubleTap = {
                        if (zoomScale > 1.2f) {
                            zoomScale = 1f
                            panOffset = Offset.Zero
                        } else {
                            zoomScale = 2.0f
                        }
                    }
                )
            }
            .pointerInput(containerSize) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()
                        val pointerCount = event.changes.count { it.pressed }
                        if (pointerCount >= 2 || zoomChange != 1f || zoomScale > 1.02f) {
                            val newScale = (zoomScale * zoomChange).coerceIn(1f, 3.2f)
                            zoomScale = newScale
                            if (newScale > 1.02f) {
                                val maxX = ((containerSize.width * (newScale - 1f)) / 2f).coerceAtLeast(0f)
                                val maxY = ((containerSize.height * (newScale - 1f)) / 2f).coerceAtLeast(0f)
                                panOffset = Offset(
                                    x = (panOffset.x + panChange.x).coerceIn(-maxX, maxX),
                                    y = (panOffset.y + panChange.y).coerceIn(-maxY, maxY)
                                )
                                event.changes.forEach { it.consume() }
                            } else {
                                panOffset = Offset.Zero
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .graphicsLayer(
                    scaleX = zoomScale,
                    scaleY = zoomScale,
                    translationX = panOffset.x,
                    translationY = panOffset.y,
                    clip = true
                )
        ) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(
                    top = topContentPaddingDp.dp,
                    bottom = bottomContentPaddingDp.dp,
                    start = 8.dp,
                    end = 8.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
            ) {
                items(pageCount, key = { it }) { pageIndex ->
                    PdfPageItem(
                        renderer = renderer,
                        pageIndex = pageIndex,
                        bitmapCache = bitmapCache,
                        highlightRects = if (pageIndex == activePageIndex) activeRects else emptyList(),
                        highlightColor = getHighlightColor(highlightColorName).copy(alpha = 0.34f),
                        onLongPressNormalized = { nx, ny -> onLongPressPage(pageIndex, nx, ny) }
                    )
                }
            }
        }
    }
}

@Composable
private fun PdfPageItem(
    renderer: PdfRenderer,
    pageIndex: Int,
    bitmapCache: LruCache<Int, Bitmap>,
    highlightRects: List<NormalizedRect>,
    highlightColor: Color,
    onLongPressNormalized: (Float, Float) -> Unit
) {
    var bitmap by remember(pageIndex) { mutableStateOf(bitmapCache.get(pageIndex)) }
    var aspectRatio by remember(pageIndex) { mutableFloatStateOf(0.75f) }
    var itemSize by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(pageIndex) {
        val cached = bitmapCache.get(pageIndex)
        if (cached != null) {
            bitmap = cached
            aspectRatio = cached.width.toFloat() / cached.height.coerceAtLeast(1)
        } else {
            val rendered = withContext(Dispatchers.IO) {
                synchronized(renderer) {
                    try {
                        val page = renderer.openPage(pageIndex)
                        val targetW = 1120
                        val targetH = ((targetW.toFloat() / page.width.coerceAtLeast(1)) * page.height).toInt().coerceAtLeast(100)
                        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(android.graphics.Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        page.close()
                        bmp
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

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio)
            .background(Color.White)
            .onSizeChanged { itemSize = it }
            .pointerInput(pageIndex, itemSize) {
                detectTapGestures(
                    onLongPress = { offset ->
                        if (itemSize.width > 0 && itemSize.height > 0) {
                            onLongPressNormalized(
                                (offset.x / itemSize.width).coerceIn(0f, 1f),
                                (offset.y / itemSize.height).coerceIn(0f, 1f)
                            )
                        }
                    }
                )
            }
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "PDF Page ${pageIndex + 1}",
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
                            color = highlightColor,
                            topLeft = Offset(left, top),
                            size = Size(w, h)
                        )
                    }
                }
            }
        } else {
            val skelColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(24.dp),
                verticalArrangement = Arrangement.Top
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "Rendering page ${pageIndex + 1}…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(20.dp))
                listOf(0.7f, 1.0f, 0.94f, 0.88f, 0.6f, 0.96f, 0.92f).forEach { w ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(w)
                            .height(14.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(skelColor)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }
}
