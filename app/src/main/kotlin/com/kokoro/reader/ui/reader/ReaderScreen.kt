package com.kokoro.reader.ui.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kokoro.reader.ui.components.AudioControlsBar
import com.kokoro.reader.ui.components.HighlightedSegment
import com.kokoro.reader.ui.voices.VoiceSelectorSheet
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
    val voiceSheetState = rememberModalBottomSheetState()

    // Auto-scroll logic: scroll to active segment if auto-scroll is enabled and not manually suspended
    LaunchedEffect(uiState.activeSegmentIndex, settings.autoScrollEnabled, uiState.isAutoScrollSuspended) {
        if (settings.autoScrollEnabled && !uiState.isAutoScrollSuspended && uiState.segments.isNotEmpty()) {
            val target = uiState.activeSegmentIndex.coerceIn(0, uiState.segments.lastIndex)
            listState.animateScrollToItem(target)
        }
    }

    // Detect manual user scrolling to temporarily suspend auto-scroll without disturbing user
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { isScrolling ->
                if (isScrolling) {
                    viewModel.setAutoScrollSuspended(true)
                }
            }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = uiState.document?.title ?: "Reader",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        viewModel.addBookmark()
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar("Bookmark added at current section")
                        }
                    }) {
                        Icon(Icons.Default.BookmarkBorder, contentDescription = "Add Bookmark")
                    }
                    IconButton(onClick = onNavigateToDiagnostics) {
                        Icon(Icons.Default.Insights, contentDescription = "Diagnostics")
                    }
                    IconButton(onClick = onNavigateToSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Reader Settings")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        bottomBar = {
            val totalSegs = uiState.segments.size
            val progress = if (totalSegs > 0) (uiState.activeSegmentIndex.toFloat() / totalSegs).coerceIn(0f, 1f) else 0f

            AudioControlsBar(
                playbackState = playbackState,
                isBuffering = isBuffering,
                currentVoice = uiState.currentVoice,
                currentSpeed = uiState.currentSpeed,
                progress = progress,
                bufferedDurationSec = bufferedDurationSec,
                onPlayPauseClicked = { viewModel.togglePlayPause() },
                onPreviousClicked = { viewModel.skipPrevious() },
                onNextClicked = { viewModel.skipNext() },
                onSeekBack15Clicked = { viewModel.seekRelativeMs(-15000L) },
                onSeekForward15Clicked = { viewModel.seekRelativeMs(15000L) },
                onSpeedChanged = { viewModel.setSpeed(it) },
                onVoiceSelectClicked = { showVoiceSheet = true }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier.fillMaxSize()
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(MaterialTheme.colorScheme.background)
        ) {
            // Main scrollable reading content
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(
                    horizontal = settings.horizontalPaddingDp.dp,
                    vertical = 16.dp
                ),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(uiState.segments, key = { _, seg -> seg.id }) { index, segment ->
                    val isActive = index == uiState.activeSegmentIndex
                    HighlightedSegment(
                        segment = segment,
                        isActive = isActive,
                        activeWordIndex = uiState.activeWordIndex,
                        highlightMode = settings.highlightMode,
                        highlightColorName = settings.highlightColor,
                        fontSizeSp = settings.fontSizeSp,
                        lineSpacingMultiplier = settings.lineSpacingMultiplier,
                        onSegmentClicked = {
                            viewModel.seekToSegment(index)
                        }
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                }

                item {
                    // Extra bottom padding so last segment is visible above control bar
                    Spacer(modifier = Modifier.height(60.dp))
                }
            }

            // Return to current reading position floating pill
            AnimatedVisibility(
                visible = uiState.isAutoScrollSuspended,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 16.dp)
            ) {
                ExtendedFloatingActionButton(
                    text = { Text("Return to speech", style = MaterialTheme.typography.labelMedium) },
                    icon = { Icon(Icons.Default.Navigation, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    onClick = {
                        viewModel.setAutoScrollSuspended(false)
                        coroutineScope.launch {
                            listState.animateScrollToItem(uiState.activeSegmentIndex)
                        }
                    },
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = RoundedCornerShape(20.dp)
                )
            }
        }
    }

    // Voice Selector Bottom Sheet
    if (showVoiceSheet) {
        VoiceSelectorSheet(
            selectedVoiceId = uiState.currentVoice.id,
            previewingVoiceId = uiState.previewingVoiceId,
            onVoiceSelected = { voice ->
                viewModel.setVoice(voice)
                showVoiceSheet = false
            },
            onPreviewVoice = { voice ->
                viewModel.previewVoice(voice)
            },
            onDismiss = { showVoiceSheet = false },
            sheetState = voiceSheetState
        )
    }
}

