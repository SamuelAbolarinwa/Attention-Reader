package com.kokoro.reader.ui.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kokoro.reader.audio.AudioPlaybackState
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentType
import com.kokoro.reader.ui.components.AudioControlsBar
import com.kokoro.reader.ui.components.HighlightedSegment
import com.kokoro.reader.ui.components.InlineDocumentImageBlock
import com.kokoro.reader.ui.components.PdfOriginalView
import com.kokoro.reader.ui.components.VoiceSelectorSheet
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    viewModel: ReaderViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToDiagnostics: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val playbackState by viewModel.playbackState.collectAsState()
    val isBuffering by viewModel.isBuffering.collectAsState()
    val bufferedDurationSec by viewModel.bufferedDurationSec.collectAsState()

    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var showVoiceSheet by remember { mutableStateOf(false) }
    var isPocketMode by remember { mutableStateOf(false) }
    val voiceSheetState = rememberModalBottomSheetState()
    val context = androidx.compose.ui.platform.LocalContext.current

    androidx.compose.runtime.DisposableEffect(settings.keepScreenOnReading) {
        val window = (context as? android.app.Activity)?.window
        if (settings.keepScreenOnReading) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (settings.keepScreenOnReading) {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // Single tap toggles immersive controls; auto-hide after 6s when playing
    var controlsVisible by remember { mutableStateOf(true) }
    val accessibilityManager = LocalAccessibilityManager.current

    LaunchedEffect(controlsVisible, playbackState) {
        if (controlsVisible && playbackState is AudioPlaybackState.Playing && accessibilityManager == null) {
            delay(6000)
            controlsVisible = false
        }
    }

    var isProgrammaticScroll by remember { mutableStateOf(false) }
    var activeLineTopPx by remember { mutableStateOf(0f) }
    var activeLineBottomPx by remember { mutableStateOf(0f) }
    var controlsHeightPx by remember { mutableStateOf(0) }
    val density = androidx.compose.ui.platform.LocalDensity.current

    fun scrollActiveLineIntoComfortBand(force: Boolean = false) {
        if (uiState.segments.isEmpty()) return
        val target = uiState.activeSegmentIndex.coerceIn(0, uiState.segments.lastIndex)
        val layoutInfo = listState.layoutInfo
        val viewportHeight = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset - if (controlsVisible) controlsHeightPx else 0).coerceAtLeast(1)
        val bandTop = viewportHeight * 0.20f
        val bandBottom = viewportHeight * 0.75f
        val landY = (viewportHeight * 0.40f).toInt()

        val visibleItem = layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }
        val needsScroll = if (visibleItem == null) {
            true
        } else {
            val lineTopInViewport = visibleItem.offset + activeLineTopPx
            val lineBottomInViewport = visibleItem.offset + activeLineBottomPx.coerceAtLeast(activeLineTopPx + 1f)
            force || lineTopInViewport < bandTop || lineBottomInViewport > bandBottom
        }

        if (needsScroll) {
            coroutineScope.launch {
                isProgrammaticScroll = true
                try {
                    if (visibleItem == null) {
                        listState.scrollToItem(target, scrollOffset = -landY)
                    } else {
                        val desiredOffset = -(landY - activeLineTopPx.toInt())
                        listState.animateScrollToItem(target, scrollOffset = desiredOffset)
                    }
                } finally {
                    isProgrammaticScroll = false
                }
            }
        }
    }

    // Line-accurate auto-scrolling: only scrolls when active line exits [20%, 75%] band
    LaunchedEffect(uiState.activeSegmentIndex, activeLineTopPx, settings.autoScrollEnabled, uiState.isAutoScrollSuspended) {
        if (settings.autoScrollEnabled && !uiState.isAutoScrollSuspended && uiState.segments.isNotEmpty()) {
            scrollActiveLineIntoComfortBand(force = false)
        }
    }

    // Suspend auto-scroll ONLY on intentional user scrolling, never programmatic scrolling
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { isScrolling ->
                if (isScrolling && !isProgrammaticScroll) {
                    viewModel.setAutoScrollSuspended(true)
                }
            }
    }

    val blocksById = remember(uiState.blocks) { uiState.blocks.associateBy { it.id } }
    val imageBlocksAfterSegment = remember(uiState.blocks, uiState.segments) {
        val map = mutableMapOf<String, MutableList<com.kokoro.reader.data.model.DocumentBlock>>()
        var lastSpeakableBlockId = ""
        for (b in uiState.blocks) {
            if (b.type == BlockType.IMAGE || b.type == BlockType.FIGURE) {
                map.getOrPut(lastSpeakableBlockId) { mutableListOf() }.add(b)
            } else if (b.includeInSpeech && b.speakableText.isNotBlank()) {
                lastSpeakableBlockId = b.id
            }
        }
        map
    }

    val activeSegment = uiState.segments.getOrNull(uiState.activeSegmentIndex)
    val activeParagraphIdx = activeSegment?.paragraphIndex ?: -1
    val canShowOriginal = uiState.document?.type == DocumentType.PDF
    val isOriginalMode = canShowOriginal && settings.readerViewMode == "ORIGINAL"

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        modifier = modifier.fillMaxSize()
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // 1. Document Reading Surface (Original PDF or Clean Reflow)
            if (isOriginalMode && uiState.document != null) {
                PdfOriginalView(
                    pdfFilePath = uiState.document!!.filePath,
                    activePageIndex = activeSegment?.pageIndex ?: 0,
                    activeRects = activeSegment?.rects ?: emptyList(),
                    autoScrollEnabled = settings.autoScrollEnabled && !uiState.isAutoScrollSuspended,
                    onSurfaceTap = { controlsVisible = !controlsVisible },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                val bottomPadDp = with(density) {
                    if (controlsVisible && controlsHeightPx > 0) controlsHeightPx.toDp() + 16.dp
                    else if (controlsVisible) 184.dp
                    else 28.dp
                }
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(
                        start = settings.horizontalPaddingDp.dp,
                        end = settings.horizontalPaddingDp.dp,
                        top = if (controlsVisible) 64.dp else 16.dp,
                        bottom = bottomPadDp
                    ),
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            controlsVisible = !controlsVisible
                        }
                ) {
                    itemsIndexed(uiState.segments, key = { _, seg -> seg.id }) { index, segment ->
                        val isActive = index == uiState.activeSegmentIndex
                        val isParagraphActive = segment.paragraphIndex == activeParagraphIdx
                        val block = segment.blockId?.let { blocksById[it] }

                        HighlightedSegment(
                            segment = segment,
                            isActive = isActive,
                            isParagraphActive = isParagraphActive,
                            activeWordIndex = if (isActive) uiState.activeWordIndex else -1,
                            highlightMode = settings.highlightMode,
                            highlightColorName = settings.highlightColor,
                            fontSizeSp = settings.fontSizeSp,
                            fontFamilyName = settings.fontFamily,
                            lineSpacingMultiplier = settings.lineSpacingMultiplier,
                            blockType = block?.type ?: BlockType.PARAGRAPH,
                            headingLevel = block?.headingLevel ?: 0,
                            onSurfaceTap = { controlsVisible = !controlsVisible },
                            onWordLongPress = { wordIdx -> viewModel.playFromWord(index, wordIdx) },
                            onActiveLineBounds = if (isActive) {
                                { topPx, bottomPx ->
                                    activeLineTopPx = topPx
                                    activeLineBottomPx = bottomPx
                                }
                            } else null
                        )

                        // Render any inline images anchored to this block
                        val isLastSegOfBlock = uiState.segments.getOrNull(index + 1)?.blockId != segment.blockId
                        if (isLastSegOfBlock && segment.blockId != null) {
                            val imgs = imageBlocksAfterSegment[segment.blockId]
                            imgs?.forEach { imgBlock ->
                                InlineDocumentImageBlock(block = imgBlock)
                            }
                        }

                        val nextSeg = uiState.segments.getOrNull(index + 1)
                        val extraParagraphGap = if (nextSeg != null && nextSeg.paragraphIndex != segment.paragraphIndex) 12.dp else 4.dp
                        Spacer(modifier = Modifier.height(extraParagraphGap))
                    }
                }
            }

            // 2. Minimal Unobtrusive Top Bar (slides/fades with controlsVisible)
            AnimatedVisibility(
                visible = controlsVisible,
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it },
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            IconButton(onClick = onNavigateBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to library")
                            }
                            Text(
                                text = (uiState.document?.title ?: "Attention Reader").replace('_', ' '),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val isTargetOffScreen = listState.layoutInfo.visibleItemsInfo.none {
                                it.index == uiState.activeSegmentIndex
                            }
                            if (uiState.isAutoScrollSuspended && isTargetOffScreen && !isOriginalMode) {
                                Surface(
                                    onClick = {
                                        viewModel.setAutoScrollSuspended(false)
                                        scrollActiveLineIntoComfortBand(force = true)
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.padding(end = 4.dp)
                                ) {
                                    Text(
                                        text = "Return",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                    )
                                }
                            }
                            if (canShowOriginal) {
                                Surface(
                                    onClick = { viewModel.toggleViewMode() },
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier.padding(end = 4.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = if (isOriginalMode) Icons.Default.PictureAsPdf else Icons.Default.Description,
                                            contentDescription = "Switch Original or Clean view",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            text = if (isOriginalMode) " Original" else " Clean",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }

                            IconButton(onClick = {
                                viewModel.addBookmark()
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar("Bookmark saved")
                                }
                            }) {
                                Icon(Icons.Default.BookmarkBorder, contentDescription = "Save bookmark")
                            }
                            IconButton(onClick = onNavigateToSettings) {
                                Icon(Icons.Default.Settings, contentDescription = "Reading appearance settings")
                            }
                        }
                    }
                }
            }

            // 3. Compact Bottom Playback Dock (measured height, no dark fades over text)
            AnimatedVisibility(
                visible = controlsVisible,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .onGloballyPositioned { coords ->
                        controlsHeightPx = coords.size.height
                    }
            ) {
                val totalSegs = uiState.segments.size
                val progress = if (totalSegs > 0) (uiState.activeSegmentIndex.toFloat() / totalSegs).coerceIn(0f, 1f) else 0f
                val totalWords = uiState.document?.wordCount?.takeIf { it > 0 }
                    ?: uiState.segments.sumOf { it.wordCount }

                AudioControlsBar(
                    playbackState = playbackState,
                    isBuffering = isBuffering,
                    currentVoice = uiState.currentVoice,
                    currentSpeed = uiState.currentSpeed,
                    progress = progress,
                    totalWords = totalWords,
                    bufferedDurationSec = bufferedDurationSec,
                    onPlayPauseClicked = { viewModel.togglePlayPause() },
                    onPreviousClicked = { viewModel.skipPrevious() },
                    onNextClicked = { viewModel.skipNext() },
                    onSeekToFraction = { viewModel.seekToFraction(it) },
                    onSeekBack15Clicked = { viewModel.seekRelativeMs(-15000L) },
                    onSeekForward15Clicked = { viewModel.seekRelativeMs(15000L) },
                    onSpeedChanged = { viewModel.setSpeed(it) },
                    onVoiceSelectClicked = { showVoiceSheet = true },
                    onAppearanceClicked = onNavigateToSettings,
                    onForceStartNow = { viewModel.forceStartNow() },
                    onCancelPrefill = { viewModel.cancelPrefill() },
                    onPocketModeClicked = { isPocketMode = true }
                )
            }

            if (isPocketMode) {
                val totalSegs = uiState.segments.size
                val pct = if (totalSegs > 0) ((uiState.activeSegmentIndex.toFloat() / totalSegs) * 100).toInt().coerceIn(0, 100) else 0
                com.kokoro.reader.ui.components.PocketModeOverlay(
                    documentTitle = uiState.document?.title ?: "Attention Reader",
                    playbackState = playbackState,
                    progressPercent = pct,
                    keepScreenOn = settings.keepScreenOnPocketMode,
                    dimDisplay = settings.dimPocketMode,
                    onUnlock = { isPocketMode = false }
                )
            }
        }
    }

    if (showVoiceSheet) {
        VoiceSelectorSheet(
            selectedVoiceId = uiState.currentVoice.id,
            previewingVoiceId = uiState.previewingVoiceId,
            favouriteVoiceIds = settings.favouriteVoiceIds,
            currentPitchSemitones = settings.pitchForVoice(uiState.currentVoice.id),
            onVoiceSelected = { voice ->
                viewModel.setVoice(voice)
                showVoiceSheet = false
            },
            onPreviewVoice = { voice ->
                viewModel.previewVoice(voice)
            },
            onToggleFavourite = { voiceId ->
                viewModel.toggleFavouriteVoice(voiceId)
            },
            onPitchChanged = { voiceId, semitones ->
                viewModel.setVoicePitch(voiceId, semitones)
            },
            onDismiss = {
                viewModel.stopVoicePreview()
                showVoiceSheet = false
            },
            sheetState = voiceSheetState
        )
    }
}
