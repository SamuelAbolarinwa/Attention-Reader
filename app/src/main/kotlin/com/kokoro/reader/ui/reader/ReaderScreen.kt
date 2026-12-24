package com.kokoro.reader.ui.reader

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kokoro.reader.audio.AudioPlaybackState
import com.kokoro.reader.audio.BackgroundSoundMode
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentType
import com.kokoro.reader.ui.components.AudioControlsBar
import com.kokoro.reader.ui.components.BackgroundSoundsSheet
import com.kokoro.reader.ui.components.HighlightedSegment
import com.kokoro.reader.ui.components.InAppWebView
import com.kokoro.reader.ui.components.InlineDocumentImageBlock
import com.kokoro.reader.ui.components.PdfOriginalView
import com.kokoro.reader.ui.components.SleepTimerSheet
import com.kokoro.reader.ui.components.VoiceSelectorSheet
import com.kokoro.reader.ui.components.WebViewSessionHolder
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
    onOpenDocument: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val playbackState by viewModel.playbackState.collectAsState()
    val sleepTimerState by viewModel.sleepTimerState.collectAsState()
    val bgAudioError by viewModel.backgroundAudioError.collectAsState()
    val isBuffering by viewModel.isBuffering.collectAsState()
    val bufferedDurationSec by viewModel.bufferedDurationSec.collectAsState()

    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var showVoiceSheet by remember { mutableStateOf(false) }
    var showSleepSheet by remember { mutableStateOf(false) }
    var showBgSoundsSheet by remember { mutableStateOf(false) }
    var isPocketMode by remember { mutableStateOf(false) }
    var showSearchBar by remember { mutableStateOf(false) }
    var showContentsSheet by remember { mutableStateOf(false) }
    var showGoToPageDialog by remember { mutableStateOf(false) }
    var showTopOverflow by remember { mutableStateOf(false) }
    val voiceSheetState = rememberModalBottomSheetState()
    val context = androidx.compose.ui.platform.LocalContext.current

    val localBgAudioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            viewModel.setBackgroundSoundMode(BackgroundSoundMode.LOCAL_FILE, uri.toString())
        }
    }

    // Fresh intentional reader entry clears any prior sleep-timer screen-sleep override
    androidx.compose.runtime.LaunchedEffect(uiState.document?.id) {
        viewModel.clearScreenSleepOverride()
    }

    val effectiveKeepScreenOn = settings.keepScreenOnReading && !sleepTimerState.allowScreenSleepOverride
    androidx.compose.runtime.DisposableEffect(effectiveKeepScreenOn) {
        val window = (context as? android.app.Activity)?.window
        if (effectiveKeepScreenOn) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (effectiveKeepScreenOn) {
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

    val activeListIndex = remember(uiState.segments, uiState.activeSegmentIndex) {
        uiState.segments.indexOfFirst { it.index == uiState.activeSegmentIndex }
    }

    fun scrollActiveLineIntoComfortBand(force: Boolean = false) {
        if (uiState.segments.isEmpty() || activeListIndex < 0) return
        val target = activeListIndex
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

    // Scroll to active search match when user steps through matches (slides window in paged huge-book mode)
    val activeMatch = uiState.searchMatches.getOrNull(uiState.activeMatchIdx)
    LaunchedEffect(activeMatch?.segmentIndex, uiState.segments.size) {
        val matchGlobalSeg = activeMatch?.segmentIndex ?: return@LaunchedEffect
        val target = uiState.segments.indexOfFirst { it.index == matchGlobalSeg }
        if (target >= 0) {
            isProgrammaticScroll = true
            try {
                listState.animateScrollToItem(target, scrollOffset = -180)
            } finally {
                isProgrammaticScroll = false
            }
        } else if (uiState.isPagedMode) {
            viewModel.ensureUiWindowContains(matchGlobalSeg)
        }
    }

    // Continuous sliding-window loading for huge books (> 4,000 segments)
    LaunchedEffect(listState, uiState.isPagedMode, uiState.segments.size) {
        if (!uiState.isPagedMode) return@LaunchedEffect
        snapshotFlow {
            val vis = listState.layoutInfo.visibleItemsInfo
            val first = vis.firstOrNull()?.index ?: -1
            val last = vis.lastOrNull()?.index ?: -1
            first to last
        }.distinctUntilChanged().collect { (first, last) ->
            if (first >= 0 && last >= 0) {
                viewModel.maybeExtendUiWindow(first, last)
            }
        }
    }

    // Line-accurate auto-scrolling: only scrolls when active line exits [20%, 75%] band
    LaunchedEffect(activeListIndex, activeLineTopPx, settings.autoScrollEnabled, uiState.isAutoScrollSuspended) {
        if (settings.autoScrollEnabled && !uiState.isAutoScrollSuspended && activeListIndex >= 0) {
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

    val activeSegment = if (activeListIndex >= 0) uiState.segments[activeListIndex] else null
    val activeParagraphIdx = activeSegment?.paragraphIndex ?: -1
    val canShowOriginal = uiState.document?.type == DocumentType.PDF
    val canShowWeb = !uiState.document?.sourceUrl.isNullOrBlank()
    val isOriginalMode = canShowOriginal && settings.readerViewMode == "ORIGINAL"
    var isWebMode by remember(uiState.document?.id) { mutableStateOf(false) }
    val activeWebUrl = uiState.document?.sourceUrl
    val webHolder = remember(uiState.document?.id, activeWebUrl) {
        if (activeWebUrl.isNullOrBlank()) null else WebViewSessionHolder(activeWebUrl)
    }
    androidx.compose.runtime.DisposableEffect(webHolder) {
        onDispose {
            webHolder?.destroy()
        }
    }
    var originalReturnSignal by remember { mutableStateOf(0) }
    var isOriginalPageOffScreen by remember { mutableStateOf(false) }
    var isOriginalTargetBelow by remember { mutableStateOf(true) }
    var topToolbarHeightPx by remember { mutableStateOf(0) }
    val activeCoordDocId by viewModel.activeCoordinatorDocId.collectAsState()
    val activeCoordTitle by viewModel.activeCoordinatorTitle.collectAsState()

    val isCleanTargetOffScreen = activeListIndex >= 0 && listState.layoutInfo.visibleItemsInfo.none {
        it.index == activeListIndex
    }
    val isTargetOffScreen = if (isOriginalMode) isOriginalPageOffScreen else isCleanTargetOffScreen
    val isTargetBelow = if (isOriginalMode) {
        isOriginalTargetBelow
    } else {
        val firstVis = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: 0
        activeListIndex >= firstVis
    }

    LaunchedEffect(uiState.userMessage) {
        uiState.userMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeUserMessage()
        }
    }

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
                .clipToBounds()
        ) {
            // 1. Document Reading Surface (In-app WebView, Original PDF, or Clean Reflow)
            if (isWebMode && webHolder != null) {
                val topInsetDp = with(density) {
                    if (controlsVisible && topToolbarHeightPx > 0) topToolbarHeightPx.toDp()
                    else if (controlsVisible) 56.dp
                    else 0.dp
                }
                val bottomInsetDp = with(density) {
                    if (controlsVisible && controlsHeightPx > 0) controlsHeightPx.toDp()
                    else if (controlsVisible) 168.dp
                    else 0.dp
                }
                val isNarratingDifferentPage = activeCoordDocId.isNotBlank() &&
                    (activeCoordDocId != uiState.document?.id ||
                        (webHolder.lastUrl.isNotBlank() &&
                            !uiState.document?.sourceUrl.isNullOrBlank() &&
                            com.kokoro.reader.web.WebUrlSafety.stripTrackingParameters(webHolder.lastUrl) !=
                            com.kokoro.reader.web.WebUrlSafety.stripTrackingParameters(uiState.document!!.sourceUrl!!)))
                InAppWebView(
                    holder = webHolder,
                    isNarratingDifferentPage = isNarratingDifferentPage && playbackState is AudioPlaybackState.Playing,
                    narratingTitle = activeCoordTitle.ifBlank { uiState.document?.title.orEmpty() },
                    isReadAloudBusy = uiState.isWebReadAloudBusy,
                    onReadAloudAccepted = { targetUrl ->
                        viewModel.markWebReadAloudAccepted(targetUrl)
                    },
                    onUrlChanged = { newUrl -> viewModel.onWebPageNavigated(newUrl) },
                    onReadAloudCurrentPage = { url, htmlSnap, relNext, relPrev ->
                        // Switch to Clean mode immediately once snapshot is retained (WebView stays alive in holder!)
                        isWebMode = false
                        viewModel.readAloudFromWebPage(
                            currentUrl = url,
                            renderedHtmlSnapshot = htmlSnap,
                            relNextHint = relNext,
                            relPrevHint = relPrev,
                            onOpenNewDocument = onOpenDocument
                        )
                    },
                    onSwitchToClean = { isWebMode = false },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = topInsetDp, bottom = bottomInsetDp)
                        .clipToBounds()
                )
            } else if (isOriginalMode && uiState.document != null) {
                val topInsetDp = with(density) {
                    if (controlsVisible && topToolbarHeightPx > 0) topToolbarHeightPx.toDp()
                    else if (controlsVisible) 56.dp
                    else 0.dp
                }
                val bottomInsetDp = with(density) {
                    if (controlsVisible && controlsHeightPx > 0) controlsHeightPx.toDp()
                    else if (controlsVisible) 168.dp
                    else 0.dp
                }
                PdfOriginalView(
                    pdfFilePath = uiState.document!!.filePath,
                    activePageIndex = activeSegment?.pageIndex ?: uiState.initialOriginalPageIndex,
                    activeRects = activeSegment?.rects ?: emptyList(),
                    highlightColorName = settings.highlightColor,
                    autoScrollEnabled = settings.autoScrollEnabled && !uiState.isAutoScrollSuspended,
                    returnSignal = originalReturnSignal,
                    topContentPaddingDp = 8f,
                    bottomContentPaddingDp = 16f,
                    onSurfaceTap = { controlsVisible = !controlsVisible },
                    onManualScrollAway = { viewModel.setAutoScrollSuspended(true) },
                    onActivePageOffScreenChanged = { isOriginalPageOffScreen = it },
                    onActiveDirectionChanged = { isOriginalTargetBelow = it },
                    onLongPressPage = { pageIdx, nx, ny ->
                        val matchSeg = uiState.segments.firstOrNull { seg ->
                            seg.pageIndex == pageIdx && seg.rects.any { r ->
                                nx in (r.left - 0.04f)..(r.right + 0.04f) &&
                                    ny in (r.top - 0.02f)..(r.bottom + 0.02f)
                            }
                        } ?: uiState.segments.firstOrNull { it.pageIndex == pageIdx }
                        if (matchSeg != null) {
                            viewModel.playFromWord(matchSeg.index, 0)
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = topInsetDp, bottom = bottomInsetDp)
                        .clipToBounds()
                )
            } else if (uiState.isLoadingDocument && uiState.segments.isEmpty()) {
                ReaderLoadingSkeleton(
                    horizontalPaddingDp = settings.horizontalPaddingDp,
                    topPaddingDp = if (controlsVisible) 68 else 24,
                    statusMessage = "Opening document…"
                )
            } else if (uiState.errorMessage != null && uiState.segments.isEmpty()) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.fillMaxSize().padding(24.dp)
                ) {
                    Text(
                        text = uiState.errorMessage ?: "Could not open document.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    TextButton(onClick = { viewModel.retryLoadDocument() }) {
                        Text("Retry")
                    }
                }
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
                        val isActive = segment.index == uiState.activeSegmentIndex
                        val isParagraphActive = segment.paragraphIndex == activeParagraphIdx
                        val blockType = segment.blockId?.let { uiState.blockTypesById[it] } ?: segment.blockType
                        val headingLevel = segment.blockId?.let { uiState.headingLevelsById[it] } ?: 0
                        val isCurrentMatch = activeMatch?.segmentIndex == segment.index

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
                            blockType = blockType,
                            headingLevel = headingLevel,
                            onSurfaceTap = { controlsVisible = !controlsVisible },
                            onWordLongPress = { wordIdx -> viewModel.playFromWord(segment.index, wordIdx) },
                            onActiveLineBounds = if (isActive) {
                                { topPx, bottomPx ->
                                    activeLineTopPx = topPx
                                    activeLineBottomPx = bottomPx
                                }
                            } else null,
                            searchQuery = uiState.searchQuery,
                            isActiveSearchMatch = isCurrentMatch
                        )

                        // Render any inline images anchored to this block
                        val isLastSegOfBlock = uiState.segments.getOrNull(index + 1)?.blockId != segment.blockId
                        if (isLastSegOfBlock && segment.blockId != null) {
                            val imgs = uiState.imageBlocksAfterBlockId[segment.blockId]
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

            // 2. Clean Solid Top Toolbar (prevents document text bleeding underneath)
            AnimatedVisibility(
                visible = controlsVisible || showSearchBar,
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .onGloballyPositioned { coords ->
                        topToolbarHeightPx = coords.size.height
                    }
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (showSearchBar) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IconButton(onClick = {
                                    showSearchBar = false
                                    viewModel.closeSearch()
                                }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close search")
                                }
                                OutlinedTextField(
                                    value = uiState.searchQuery,
                                    onValueChange = { viewModel.updateSearchQuery(it) },
                                    placeholder = { Text("Search document") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                if (uiState.searchQuery.isNotEmpty()) {
                                    Text(
                                        text = if (uiState.searchMatches.isEmpty()) "0"
                                        else "${uiState.activeMatchIdx + 1} of ${uiState.searchMatches.size}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 6.dp)
                                    )
                                    IconButton(onClick = { viewModel.prevSearchMatch() }) {
                                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Previous match")
                                    }
                                    IconButton(onClick = { viewModel.nextSearchMatch() }) {
                                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Next match")
                                    }
                                    if (activeMatch != null) {
                                        TextButton(onClick = {
                                            viewModel.readFromSearchMatch(activeMatch)
                                            showSearchBar = false
                                        }) {
                                            Text("Read", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                                        Icon(Icons.Default.Close, contentDescription = "Clear search")
                                    }
                                }
                            }
                        } else {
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
                                    IconButton(onClick = { showSearchBar = true }) {
                                        Icon(Icons.Default.Search, contentDescription = "Search document")
                                    }
                                    if (uiState.chapters.isNotEmpty()) {
                                        IconButton(onClick = { showContentsSheet = true }) {
                                            Icon(Icons.AutoMirrored.Filled.FormatListBulleted, contentDescription = "Contents")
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
                                    Box {
                                        IconButton(onClick = { showTopOverflow = true }) {
                                            Icon(Icons.Default.MoreVert, contentDescription = "Reader options")
                                        }
                                        DropdownMenu(
                                            expanded = showTopOverflow,
                                            onDismissRequest = { showTopOverflow = false }
                                        ) {
                                            if (canShowWeb) {
                                                DropdownMenuItem(
                                                    text = { Text(if (isWebMode) "Switch to Clean view" else "Switch to Web view") },
                                                    onClick = {
                                                        showTopOverflow = false
                                                        isWebMode = !isWebMode
                                                    }
                                                )
                                            }
                                            if (!uiState.document?.sourceUrl.isNullOrBlank()) {
                                                DropdownMenuItem(
                                                    text = { Text("Open in external browser") },
                                                    onClick = {
                                                        showTopOverflow = false
                                                        val url = webHolder?.lastUrl?.takeIf { it.isNotBlank() }
                                                            ?: uiState.document?.sourceUrl ?: return@DropdownMenuItem
                                                        runCatching {
                                                            context.startActivity(
                                                                android.content.Intent(
                                                                    android.content.Intent.ACTION_VIEW,
                                                                    android.net.Uri.parse(url)
                                                                )
                                                            )
                                                        }
                                                    }
                                                )
                                            }
                                            if (canShowOriginal) {
                                                DropdownMenuItem(
                                                    text = { Text(if (isOriginalMode) "Switch to Clean view" else "Switch to Original PDF") },
                                                    onClick = {
                                                        showTopOverflow = false
                                                        viewModel.toggleViewMode()
                                                    }
                                                )
                                            }
                                            if (uiState.pageCount > 1) {
                                                DropdownMenuItem(
                                                    text = { Text("Go to page (${uiState.pageCount} pages)") },
                                                    onClick = {
                                                        showTopOverflow = false
                                                        showGoToPageDialog = true
                                                    }
                                                )
                                            }
                                            DropdownMenuItem(
                                                text = { Text("Prepare next 15 min offline") },
                                                onClick = {
                                                    showTopOverflow = false
                                                    viewModel.prepareNarration(15)
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text("Pocket Mode") },
                                                onClick = {
                                                    showTopOverflow = false
                                                    isPocketMode = true
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text("Reading appearance") },
                                                onClick = {
                                                    showTopOverflow = false
                                                    onNavigateToSettings()
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (uiState.webPrepStage != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = uiState.webPrepStage ?: "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                TextButton(onClick = { viewModel.dismissWebReadAloudPrompt() }) {
                                    Text("Cancel", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(2.dp)
                            )
                        }
                        if (uiState.prepStatus != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = uiState.prepStatus ?: "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                TextButton(onClick = { viewModel.cancelPreparation() }) {
                                    Text("Cancel", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            LinearProgressIndicator(
                                progress = { (uiState.prepProgress / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(2.dp)
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                    }
                }
            }

            // Discreet circular Return-to-reading control (no toolbar clutter, no glow, no text label)
            val returnBottomOffsetDp = with(density) {
                (if (controlsHeightPx > 0) controlsHeightPx.toDp() else 168.dp) + 12.dp
            }
            AnimatedVisibility(
                visible = !isWebMode && controlsVisible && uiState.isAutoScrollSuspended && isTargetOffScreen,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = returnBottomOffsetDp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .semantics { contentDescription = "Return to reading" }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            viewModel.setAutoScrollSuspended(false)
                            if (isOriginalMode) {
                                originalReturnSignal++
                            } else {
                                scrollActiveLineIntoComfortBand(force = true)
                            }
                        }
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                        modifier = Modifier.size(42.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isTargetBelow) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
                                contentDescription = "Return to reading",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(22.dp)
                            )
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
                val totalSegs = uiState.totalSegments.takeIf { it > 0 } ?: uiState.segments.size
                val progress = if (totalSegs > 0) (uiState.activeSegmentIndex.toFloat() / totalSegs).coerceIn(0f, 1f) else 0f
                val totalWords = uiState.totalWords.takeIf { it > 0 }
                    ?: uiState.document?.wordCount?.takeIf { it > 0 }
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
                    onPocketModeClicked = { isPocketMode = true },
                    sleepTimerState = sleepTimerState,
                    onSleepTimerClicked = { showSleepSheet = true },
                    backgroundSoundMode = BackgroundSoundMode.fromId(settings.backgroundSoundMode),
                    onBackgroundSoundsClicked = { showBgSoundsSheet = true },
                    onBookmarkClicked = {
                        viewModel.addBookmark()
                        coroutineScope.launch { snackbarHostState.showSnackbar("Bookmark saved") }
                    }
                )
            }

            if (isPocketMode) {
                val totalSegs = uiState.totalSegments.takeIf { it > 0 } ?: uiState.segments.size
                val pct = if (totalSegs > 0) ((uiState.activeSegmentIndex.toFloat() / totalSegs) * 100).toInt().coerceIn(0, 100) else 0
                com.kokoro.reader.ui.components.PocketModeOverlay(
                    documentTitle = uiState.document?.title ?: "Attention Reader",
                    playbackState = playbackState,
                    progressPercent = pct,
                    keepScreenOn = settings.keepScreenOnPocketMode,
                    dimDisplay = settings.dimPocketMode,
                    allowScreenSleepOverride = sleepTimerState.allowScreenSleepOverride,
                    onUnlock = { isPocketMode = false }
                )
            }
        }
    }

    if (showContentsSheet && uiState.chapters.isNotEmpty()) {
        ModalBottomSheet(onDismissRequest = { showContentsSheet = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                Text("Contents", style = MaterialTheme.typography.titleLarge)
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(modifier = Modifier.height(340.dp)) {
                    items(uiState.chapters) { chapter ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.seekToSegment(chapter.segmentIndex)
                                    showContentsSheet = false
                                }
                                .padding(vertical = 12.dp, horizontal = ((chapter.level - 1) * 12).dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = chapter.title,
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (chapter.segmentIndex <= uiState.activeSegmentIndex) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (chapter.pageIndex != null) {
                                Text(
                                    text = "p.${chapter.pageIndex + 1}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (showGoToPageDialog && uiState.pageCount > 1) {
        var pageInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showGoToPageDialog = false },
            title = { Text("Go to page") },
            text = {
                OutlinedTextField(
                    value = pageInput,
                    onValueChange = { pageInput = it.filter { ch -> ch.isDigit() } },
                    label = { Text("Page (1–${uiState.pageCount})") },
                    keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val p = pageInput.toIntOrNull()
                    if (p != null && p in 1..uiState.pageCount) {
                        viewModel.goToPage(p)
                        showGoToPageDialog = false
                    }
                }) {
                    Text("Go")
                }
            },
            dismissButton = {
                TextButton(onClick = { showGoToPageDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    when (val prompt = uiState.webReadAloudPrompt) {
        is WebReadAloudPrompt.None -> Unit
        is WebReadAloudPrompt.Loading -> Unit // Displayed inline below top bar (non-blocking)
        is WebReadAloudPrompt.AmbiguousContinuation -> {
            AlertDialog(
                onDismissRequest = { viewModel.dismissWebReadAloudPrompt() },
                title = { Text("Add page to current article?") },
                text = {
                    Text(
                        text = "\"${prompt.article.title}\" could be a continuation of this article or a separate document.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.confirmContinueCurrentArticle(prompt.article) {
                            isWebMode = false
                        }
                    }) {
                        Text("Continue current")
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        viewModel.confirmSaveAsNewWebDocument(prompt.article, onOpenDocument)
                    }) {
                        Text("Save as new")
                    }
                }
            )
        }
        is WebReadAloudPrompt.Error -> {
            AlertDialog(
                onDismissRequest = { viewModel.dismissWebReadAloudPrompt() },
                title = { Text("Could not read page") },
                text = { Text(prompt.message, style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.dismissWebReadAloudPrompt()
                        isWebMode = true
                    }) {
                        Text("Return to Web")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.dismissWebReadAloudPrompt() }) {
                        Text("OK")
                    }
                }
            )
        }
    }

    if (showVoiceSheet) {
        VoiceSelectorSheet(
            selectedVoiceId = uiState.currentVoice.id,
            defaultVoiceId = settings.defaultVoiceId,
            previewingVoiceId = uiState.previewingVoiceId,
            previewPhase = uiState.previewPhase,
            favouriteVoiceIds = settings.favouriteVoiceIds,
            recentVoiceIds = settings.recentVoiceIds,
            currentPitchSemitones = settings.pitchForVoice(uiState.currentVoice.id),
            onVoiceSelected = { voice ->
                viewModel.setVoice(voice)
                showVoiceSheet = false
            },
            onSetDefaultVoice = { voice ->
                viewModel.setDefaultVoice(voice)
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

    if (showSleepSheet) {
        SleepTimerSheet(
            timerState = sleepTimerState,
            hasCurrentChapter = viewModel.currentChapterEndSegment() != null,
            fadeOutEnabled = settings.sleepFadeOutEnabled,
            allowScreenSleep = settings.sleepAllowScreenSleep,
            onSelectMinutes = { viewModel.startSleepTimerMinutes(it) },
            onSelectEndOfChapter = { viewModel.startSleepTimerEndOfChapter() },
            onSelectEndOfDocument = { viewModel.startSleepTimerEndOfDocument() },
            onExtend5Minutes = { viewModel.extendSleepTimer5Minutes() },
            onCancelTimer = { viewModel.cancelSleepTimer() },
            onToggleFadeOut = { viewModel.setSleepFadeOut(it) },
            onToggleAllowScreenSleep = { viewModel.setSleepAllowScreenSleep(it) },
            onDismiss = { showSleepSheet = false }
        )
    }

    if (showBgSoundsSheet) {
        BackgroundSoundsSheet(
            selectedMode = BackgroundSoundMode.fromId(settings.backgroundSoundMode),
            narrationVolume = settings.narrationVolume,
            backgroundVolume = settings.backgroundVolume,
            errorMessage = bgAudioError,
            onSelectMode = { viewModel.setBackgroundSoundMode(it) },
            onPickLocalAudio = { localBgAudioLauncher.launch(arrayOf("audio/*")) },
            onNarrationVolumeChange = { viewModel.setNarrationVolume(it) },
            onBackgroundVolumeChange = { viewModel.setBackgroundVolume(it) },
            onDismiss = { showBgSoundsSheet = false }
        )
    }
}

@Composable
private fun ReaderLoadingSkeleton(
    horizontalPaddingDp: Int,
    topPaddingDp: Int,
    statusMessage: String
) {
    val barColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(
                start = horizontalPaddingDp.dp,
                end = horizontalPaddingDp.dp,
                top = topPaddingDp.dp
            )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(bottom = 24.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = statusMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Heading bar
        Box(
            modifier = Modifier
                .fillMaxWidth(0.68f)
                .height(22.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(barColor)
        )
        Spacer(modifier = Modifier.height(20.dp))

        // Paragraph skeleton groups
        listOf(
            listOf(1.0f, 0.96f, 0.92f, 0.64f),
            listOf(0.98f, 0.94f, 0.88f, 0.52f),
            listOf(0.95f, 0.99f, 0.78f)
        ).forEach { widths ->
            widths.forEach { frac ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth(frac)
                        .height(14.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(barColor)
                )
                Spacer(modifier = Modifier.height(10.dp))
            }
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}
