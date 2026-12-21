package com.kokoro.reader.ui.library

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import android.content.Intent
import java.io.File
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.kokoro.reader.R
import com.kokoro.reader.audio.AudioPlaybackState
import com.kokoro.reader.audio.NarrationCoordinator
import com.kokoro.reader.ui.components.DocumentCard
import com.kokoro.reader.ui.components.MiniPlayerBar

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    viewModel: LibraryViewModel,
    narrationCoordinator: NarrationCoordinator,
    onOpenDocument: (String) -> Unit,
    onNavigateToPasteText: () -> Unit,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val documents by viewModel.documents.collectAsState()
    val allDocuments by viewModel.allDocuments.collectAsState()

    val activeDocId by narrationCoordinator.activeDocumentId.collectAsState()
    val activeDocTitle by narrationCoordinator.documentTitle.collectAsState()
    val activeCoverPath by narrationCoordinator.coverImagePath.collectAsState()
    val playbackState by narrationCoordinator.playbackState.collectAsState()
    val progressFraction by narrationCoordinator.progressFraction.collectAsState()
    val clipboardManager = LocalClipboardManager.current

    fun openExternalUrl(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            context.startActivity(intent)
        }
    }

    var showSearch by remember { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showAddSheet by remember { mutableStateOf(false) }
    var showScanSourceDialog by remember { mutableStateOf(false) }
    val addSheetState = rememberModalBottomSheetState()
    val snackbarHostState = remember { SnackbarHostState() }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            viewModel.importDocument(it) { newDocId ->
                onOpenDocument(newDocId)
            }
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let {
            viewModel.importOcrImageUri(it) { newDocId ->
                onOpenDocument(newDocId)
            }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview()
    ) { bitmap ->
        bitmap?.let {
            viewModel.importOcrBitmap(it) { newDocId ->
                onOpenDocument(newDocId)
            }
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            cameraLauncher.launch(null)
        } else {
            imagePickerLauncher.launch("image/*")
        }
    }

    val showMiniPlayer = activeDocId.isNotBlank() &&
        (playbackState is AudioPlaybackState.Playing ||
            playbackState is AudioPlaybackState.Paused ||
            playbackState is AudioPlaybackState.Buffering ||
            playbackState is AudioPlaybackState.Preparing ||
            playbackState is AudioPlaybackState.LoadingModel)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Library",
                        fontWeight = FontWeight.Bold
                    )
                },
                actions = {
                    IconButton(onClick = { showSearch = !showSearch }) {
                        Icon(Icons.Default.Search, contentDescription = "Search library")
                    }
                    Box {
                        IconButton(onClick = { showSortMenu = true }) {
                            Icon(Icons.Default.MoreHoriz, contentDescription = "Library options")
                        }
                        DropdownMenu(
                            expanded = showSortMenu,
                            onDismissRequest = { showSortMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Sort by recent") },
                                onClick = {
                                    viewModel.selectSort(LibrarySort.RECENT)
                                    showSortMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Sort by title") },
                                onClick = {
                                    viewModel.selectSort(LibrarySort.TITLE)
                                    showSortMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Sort by progress") },
                                onClick = {
                                    viewModel.selectSort(LibrarySort.PROGRESS)
                                    showSortMenu = false
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Settings") },
                                onClick = {
                                    showSortMenu = false
                                    onNavigateToSettings()
                                }
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        bottomBar = {
            Column(modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)) {
                if (showMiniPlayer) {
                    MiniPlayerBar(
                        title = activeDocTitle.ifBlank { "Active Document" },
                        voiceName = narrationCoordinator.currentVoice.name,
                        progress = progressFraction,
                        playbackState = playbackState,
                        coverImagePath = activeCoverPath,
                        onOpenReader = { onOpenDocument(activeDocId) },
                        onRewind15 = { narrationCoordinator.seekRelativeMs(-15000L) },
                        onPlayPause = { narrationCoordinator.togglePlayPause() }
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.background,
                    tonalElevation = 0.dp
                ) {
                    val navColors = NavigationBarItemDefaults.colors(
                        selectedIconColor = MaterialTheme.colorScheme.onBackground,
                        selectedTextColor = MaterialTheme.colorScheme.onBackground,
                        indicatorColor = MaterialTheme.colorScheme.surfaceVariant,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    NavigationBarItem(
                        selected = true,
                        onClick = {},
                        icon = { Icon(Icons.Default.MenuBook, contentDescription = "Library") },
                        label = { Text("Library") },
                        colors = navColors
                    )
                    NavigationBarItem(
                        selected = showAddSheet,
                        onClick = { showAddSheet = true },
                        icon = { Icon(Icons.Default.Add, contentDescription = "Import") },
                        label = { Text("Import") },
                        colors = navColors
                    )
                    NavigationBarItem(
                        selected = false,
                        onClick = {
                            val targetDoc = activeDocId.ifBlank { allDocuments.firstOrNull()?.id ?: "" }
                            if (targetDoc.isNotBlank()) {
                                onOpenDocument(targetDoc)
                            } else {
                                showAddSheet = true
                            }
                        },
                        icon = { Icon(Icons.Default.GraphicEq, contentDescription = "Voices") },
                        label = { Text("Voices") },
                        colors = navColors
                    )
                    NavigationBarItem(
                        selected = false,
                        onClick = onNavigateToSettings,
                        icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                        label = { Text("Settings") },
                        colors = navColors
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier.fillMaxSize()
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(MaterialTheme.colorScheme.background)
        ) {
            AnimatedVisibility(visible = showSearch) {
                OutlinedTextField(
                    value = uiState.searchQuery,
                    onValueChange = { viewModel.onSearchQueryChanged(it) },
                    placeholder = { Text("Search documents or authors…") },
                    singleLine = true,
                    trailingIcon = {
                        if (uiState.searchQuery.isNotEmpty()) {
                            IconButton(onClick = { viewModel.onSearchQueryChanged("") }) {
                                Icon(Icons.Default.Clear, contentDescription = "Clear search")
                            }
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }

            // Saved / Collections / Archive filter pills (neutral high-contrast fill, no purple)
            val pillColors = FilterChipDefaults.filterChipColors(
                selectedContainerColor = MaterialTheme.colorScheme.onBackground,
                selectedLabelColor = MaterialTheme.colorScheme.background,
                selectedLeadingIconColor = MaterialTheme.colorScheme.background,
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                iconColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = uiState.selectedTab == LibraryTab.SAVED,
                    onClick = { viewModel.selectTab(LibraryTab.SAVED) },
                    label = { Text("Saved") },
                    colors = pillColors,
                    border = null
                )
                FilterChip(
                    selected = uiState.selectedTab == LibraryTab.COLLECTIONS,
                    onClick = { viewModel.selectTab(LibraryTab.COLLECTIONS) },
                    leadingIcon = {
                        Icon(Icons.Default.CollectionsBookmark, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = { Text("Collections") },
                    colors = pillColors,
                    border = null
                )
                FilterChip(
                    selected = uiState.selectedTab == LibraryTab.ARCHIVE,
                    onClick = { viewModel.selectTab(LibraryTab.ARCHIVE) },
                    leadingIcon = {
                        Icon(Icons.Default.Archive, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = { Text("Archive") },
                    colors = pillColors,
                    border = null
                )
            }

            if (uiState.isImporting) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                    Spacer(modifier = Modifier.width(12.dp))
                    Text("Extracting document structure…", style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (allDocuments.isEmpty() && !uiState.isImporting) {
                EmptyLibraryView(
                    onOpenFile = {
                        filePickerLauncher.launch(
                            arrayOf(
                                "application/pdf",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "application/epub+zip",
                                "text/plain"
                            )
                        )
                    },
                    onPasteText = onNavigateToPasteText
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 112.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(documents, key = { it.id }) { doc ->
                        DocumentCard(
                            document = doc,
                            onClick = { onOpenDocument(doc.id) },
                            onDelete = { viewModel.deleteDocument(doc.id) },
                            onToggleArchive = { viewModel.toggleArchive(doc) },
                            onClearCache = { viewModel.clearDocumentAudioCache(doc.id) },
                            onOpenOriginalUrl = { url -> openExternalUrl(url) }
                        )
                    }

                    item {
                        Spacer(modifier = Modifier.height(84.dp))
                    }
                }
            }
        }
    }

    // Add Content Bottom Sheet
    if (showAddSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAddSheet = false },
            sheetState = addSheetState,
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .navigationBarsPadding()
            ) {
                Text(
                    text = "Import content",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Add a document to listen offline",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(16.dp))

                AddSheetOption(
                    icon = Icons.Default.Link,
                    title = "Paste a link",
                    subtitle = "Import an article or arXiv paper for offline reading",
                    onClick = {
                        showAddSheet = false
                        viewModel.openWebImportDialog()
                    }
                )
                AddSheetOption(
                    icon = Icons.Default.FolderOpen,
                    title = "Open document",
                    subtitle = "PDF, DOCX, EPUB, or TXT file",
                    onClick = {
                        showAddSheet = false
                        filePickerLauncher.launch(
                            arrayOf(
                                "application/pdf",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "application/epub+zip",
                                "text/plain"
                            )
                        )
                    }
                )
                AddSheetOption(
                    icon = Icons.Default.ContentPaste,
                    title = "Paste or write text",
                    subtitle = "Paste an article, notes, or type directly",
                    onClick = {
                        showAddSheet = false
                        onNavigateToPasteText()
                    }
                )
                AddSheetOption(
                    icon = Icons.Default.DocumentScanner,
                    title = "Scan text",
                    subtitle = "Extract text locally with on-device OCR",
                    onClick = {
                        showAddSheet = false
                        showScanSourceDialog = true
                    }
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (showScanSourceDialog) {
        AlertDialog(
            onDismissRequest = { showScanSourceDialog = false },
            title = { Text("Scan text locally") },
            text = { Text("Capture a page with the camera or pick an existing image from your device.") },
            confirmButton = {
                TextButton(onClick = {
                    showScanSourceDialog = false
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                    if (granted) {
                        cameraLauncher.launch(null)
                    } else {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }) {
                    Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Camera")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showScanSourceDialog = false
                    imagePickerLauncher.launch("image/*")
                }) {
                    Text("Pick image")
                }
            }
        )
    }

    uiState.importError?.let { error ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissError() },
            title = { Text("Import Notice") },
            text = { Text(error) },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissError() }) {
                    Text("OK")
                }
            }
        )
    }

    when (val webState = uiState.webImportState) {
        is WebImportDialogState.Hidden -> Unit
        is WebImportDialogState.Input -> {
            var urlText by remember(webState.initialUrl) { mutableStateOf(webState.initialUrl) }
            AlertDialog(
                onDismissRequest = { viewModel.cancelWebImport() },
                title = { Text("Paste a link") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Import a public web article or arXiv paper for offline narration.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = urlText,
                            onValueChange = { urlText = it },
                            placeholder = { Text("https://arxiv.org/abs/...") },
                            singleLine = true,
                            isError = webState.error != null,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (webState.error != null) {
                            Text(
                                text = webState.error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        TextButton(onClick = {
                            val clip = clipboardManager.getText()?.text?.trim().orEmpty()
                            if (clip.isNotEmpty()) urlText = clip
                        }) {
                            Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Paste")
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { viewModel.startWebImport(urlText, onOpenDocument) },
                        enabled = urlText.isNotBlank()
                    ) {
                        Text("Import")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.cancelWebImport() }) {
                        Text("Cancel")
                    }
                }
            )
        }
        is WebImportDialogState.Loading -> {
            AlertDialog(
                onDismissRequest = { viewModel.cancelWebImport() },
                title = { Text("Importing link") },
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                        Spacer(modifier = Modifier.width(14.dp))
                        Text(webState.message, style = MaterialTheme.typography.bodyMedium)
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { viewModel.cancelWebImport() }) {
                        Text("Cancel")
                    }
                }
            )
        }
        is WebImportDialogState.LowQuality -> {
            AlertDialog(
                onDismissRequest = { viewModel.cancelWebImport() },
                title = { Text("Limited content detected") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(webState.reason, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "You can import the available text, open the page in your browser, or paste the article text manually.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.confirmImportLowQuality(webState.article, onOpenDocument) }) {
                        Text("Import anyway")
                    }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = {
                            openExternalUrl(webState.article.sourceUrl)
                            viewModel.cancelWebImport()
                        }) {
                            Text("Open in browser")
                        }
                        TextButton(onClick = {
                            viewModel.cancelWebImport()
                            onNavigateToPasteText()
                        }) {
                            Text("Paste text")
                        }
                    }
                }
            )
        }
        is WebImportDialogState.OfferPdf -> {
            AlertDialog(
                onDismissRequest = { viewModel.cancelWebImport() },
                title = { Text("Import PDF instead?") },
                text = { Text(webState.reason, style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.confirmImportPdfFallback(
                            state = webState,
                            tempDir = File(context.cacheDir, "web_temp"),
                            onImportSuccess = onOpenDocument
                        )
                    }) {
                        Text("Import PDF")
                    }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = {
                            openExternalUrl(webState.pdfUrl)
                            viewModel.cancelWebImport()
                        }) {
                            Text("Browser")
                        }
                        TextButton(onClick = { viewModel.cancelWebImport() }) {
                            Text("Cancel")
                        }
                    }
                }
            )
        }
        is WebImportDialogState.Error -> {
            AlertDialog(
                onDismissRequest = { viewModel.cancelWebImport() },
                title = { Text("Could not import link") },
                text = { Text(webState.message, style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    TextButton(onClick = { viewModel.startWebImport(webState.url, onOpenDocument) }) {
                        Text("Retry")
                    }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = {
                            openExternalUrl(webState.url)
                            viewModel.cancelWebImport()
                        }) {
                            Text("Browser")
                        }
                        TextButton(onClick = { viewModel.cancelWebImport() }) {
                            Text("Cancel")
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun AddSheetOption(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ContinueReadingCard(
    title: String,
    progressPercent: Int,
    minsLeft: Int,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "CONTINUE READING",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "$progressPercent% completed • $minsLeft mins left",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = "Resume reading",
                    tint = MaterialTheme.colorScheme.onPrimary
                )
            }
        }
    }
}

@Composable
private fun EmptyLibraryView(
    onOpenFile: () -> Unit,
    onPasteText: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Default.MenuBook,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = "Your offline library is empty",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Open a PDF, DOCX, EPUB, or paste text to start listening immediately — 100% offline.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(
                onClick = onOpenFile,
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primary
            ) {
                Text(
                    text = "Open Document",
                    color = MaterialTheme.colorScheme.onPrimary,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }
            Surface(
                onClick = onPasteText,
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = "Paste Text",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }
        }
    }
}
