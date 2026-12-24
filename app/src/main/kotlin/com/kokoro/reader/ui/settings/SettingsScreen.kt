package com.kokoro.reader.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.tts.EngineMetadata
import com.kokoro.reader.ui.components.READING_FONT_OPTIONS
import com.kokoro.reader.ui.components.normalizeFontId
import com.kokoro.reader.ui.components.resolveFontFamily
import com.kokoro.reader.ui.components.resolveFontLabel
import com.kokoro.reader.ui.theme.getHighlightColor
import com.kokoro.reader.ui.theme.getWordHighlightColor
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToVoices: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val settings by viewModel.settings.collectAsState()
    val cacheSize by viewModel.cacheSizeFormatted.collectAsState()
    val previewCacheSize by viewModel.previewCacheSizeFormatted.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    var showThemeDialog by remember { mutableStateOf(false) }
    var showAppearanceSheet by remember { mutableStateOf(false) }
    var showHighlightSheet by remember { mutableStateOf(false) }
    var showStorageSheet by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var showLicencesDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.refreshCacheSize()
    }

    val themeLabel = when (settings.themeMode.uppercase()) {
        "LIGHT" -> "Light"
        "DARK" -> "Dark"
        "WARM_SEPIA", "SEPIA" -> "Warm Sepia"
        "OLED_BLACK", "OLED" -> "OLED Black"
        else -> "System"
    }

    val highlightLabel = when (settings.highlightMode.uppercase()) {
        "SENTENCE" -> "Sentence"
        "PARAGRAPH" -> "Paragraph"
        "SENTENCE_AND_WORD" -> "Sentence & word"
        "PARAGRAPH_AND_WORD" -> "Paragraph & word"
        "WORD" -> "Word"
        else -> "Off"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        modifier = modifier.fillMaxSize()
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
        ) {
            SectionHeader("Appearance")
            SettingsNavRow(
                title = "Theme",
                value = themeLabel,
                onClick = { showThemeDialog = true }
            )
            SettingsNavRow(
                title = "Reading appearance",
                value = "${resolveFontLabel(settings.fontFamily)} • ${settings.fontSizeSp.toInt()}pt",
                onClick = { showAppearanceSheet = true }
            )
            SettingsNavRow(
                title = "Highlighting",
                value = highlightLabel,
                onClick = { showHighlightSheet = true }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
            SectionHeader("Playback & Reading")
            SettingsNavRow(
                title = "Default narrator",
                value = KokoroVoice.findById(settings.defaultVoiceId).name,
                onClick = onNavigateToVoices
            )
            SettingsSwitchRow(
                title = "Automatic scrolling",
                checked = settings.autoScrollEnabled,
                onCheckedChange = { viewModel.updateAutoScroll(it) }
            )
            SettingsSwitchRow(
                title = "Keep screen on while reading",
                checked = settings.keepScreenOnReading,
                onCheckedChange = { viewModel.updateKeepScreenOnReading(it) }
            )
            SettingsSwitchRow(
                title = "Keep screen on in Pocket Mode",
                checked = settings.keepScreenOnPocketMode,
                onCheckedChange = { viewModel.updateKeepScreenOnPocketMode(it) }
            )
            SettingsSwitchRow(
                title = "Dim display in Pocket Mode",
                checked = settings.dimPocketMode,
                onCheckedChange = { viewModel.updateDimPocketMode(it) }
            )
            SettingsSwitchRow(
                title = "Skip numeric citations while reading",
                checked = settings.skipCitationsAndRefs,
                onCheckedChange = { viewModel.updateSkipCitationsAndRefs(it) }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
            SectionHeader("Storage")
            SettingsNavRow(
                title = "Manage storage",
                value = "$cacheSize narration • $previewCacheSize previews",
                onClick = { showStorageSheet = true }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
            SectionHeader("Information")
            SettingsNavRow(
                title = "About ${EngineMetadata.APP_NAME}",
                value = "v${EngineMetadata.appVersion}",
                onClick = { showAboutDialog = true }
            )
            SettingsNavRow(
                title = "Open-source licences",
                value = "${EngineMetadata.voiceCount} voices • ${EngineMetadata.MODEL_NAME}",
                onClick = { showLicencesDialog = true }
            )
            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    // 1. Theme Picker Dialog
    if (showThemeDialog) {
        val themes = listOf(
            "SYSTEM" to "System Default",
            "DARK" to "Dark",
            "LIGHT" to "Light",
            "WARM_SEPIA" to "Warm Sepia",
            "OLED_BLACK" to "OLED Black"
        )
        AlertDialog(
            onDismissRequest = { showThemeDialog = false },
            title = { Text("Theme") },
            text = {
                Column {
                    themes.forEach { (id, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.updateThemeMode(id)
                                    showThemeDialog = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = settings.themeMode.equals(id, ignoreCase = true),
                                onClick = {
                                    viewModel.updateThemeMode(id)
                                    showThemeDialog = false
                                }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showThemeDialog = false }) { Text("Done") }
            }
        )
    }

    // 2. Reading Appearance Bottom Sheet with Live Preview
    if (showAppearanceSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAppearanceSheet = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .navigationBarsPadding()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Reading appearance", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = {
                        viewModel.updateFontFamily("SANS")
                        viewModel.updateFontSize(18f)
                        viewModel.updateLineSpacing(1.55f)
                        viewModel.updateHorizontalPadding(20)
                    }) {
                        Text("Reset")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                // Live reading preview
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.background)
                        .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                        .padding(horizontal = settings.horizontalPaddingDp.dp, vertical = 14.dp)
                ) {
                    val previewSpan = buildAnnotatedString {
                        append("Attention Reader preserves clean ")
                        withStyle(SpanStyle(background = getHighlightColor(settings.highlightColor))) {
                            append("document typography and ")
                            withStyle(SpanStyle(background = getWordHighlightColor(settings.highlightColor))) {
                                append("natural")
                            }
                            append(" offline speech.")
                        }
                    }
                    Text(
                        text = previewSpan,
                        fontFamily = resolveFontFamily(settings.fontFamily),
                        fontSize = settings.fontSizeSp.sp,
                        lineHeight = (settings.fontSizeSp * settings.lineSpacingMultiplier).sp,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))
                Text("Typeface", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.height(6.dp))
                val activeFontId = normalizeFontId(settings.fontFamily)
                READING_FONT_OPTIONS.chunked(2).forEach { pair ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    ) {
                        pair.forEach { option ->
                            val selected = activeFontId == option.id
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable { viewModel.updateFontFamily(option.id) }
                                    .padding(vertical = 10.dp, horizontal = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = option.label,
                                    fontFamily = resolveFontFamily(option.id),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (selected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("A", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Text size", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("A", fontSize = 20.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
                }
                Slider(
                    value = settings.fontSizeSp,
                    onValueChange = { viewModel.updateFontSize(it) },
                    valueRange = 14f..28f
                )

                Text(
                    text = "Line spacing: " + when {
                        settings.lineSpacingMultiplier < 1.35f -> "Compact"
                        settings.lineSpacingMultiplier > 1.75f -> "Spacious"
                        else -> "Comfortable"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = settings.lineSpacingMultiplier,
                    onValueChange = { viewModel.updateLineSpacing(it) },
                    valueRange = 1.2f..2.0f
                )

                Text(
                    text = "Margins: " + when {
                        settings.horizontalPaddingDp < 18 -> "Narrow"
                        settings.horizontalPaddingDp > 26 -> "Wide"
                        else -> "Standard"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = settings.horizontalPaddingDp.toFloat(),
                    onValueChange = { viewModel.updateHorizontalPadding(it.toInt()) },
                    valueRange = 12f..36f
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // 3. Highlighting Sheet
    if (showHighlightSheet) {
        ModalBottomSheet(
            onDismissRequest = { showHighlightSheet = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .navigationBarsPadding()
            ) {
                Text("Highlighting", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Word timing is approximated from segment duration when exact alignment is unavailable.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
                val modes = listOf(
                    "SENTENCE" to "Sentence",
                    "PARAGRAPH" to "Paragraph",
                    "SENTENCE_AND_WORD" to "Sentence and word",
                    "PARAGRAPH_AND_WORD" to "Paragraph and word",
                    "WORD" to "Word",
                    "NONE" to "Off"
                )
                modes.forEach { (id, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.updateHighlightMode(id) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settings.highlightMode.equals(id, ignoreCase = true),
                            onClick = { viewModel.updateHighlightMode(id) }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                Text("Highlight colour", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    listOf(
                        "BLUE" to Color(0xFF3B82F6),
                        "GREEN" to Color(0xFF22C55E),
                        "YELLOW" to Color(0xFFFACC15),
                        "ORANGE" to Color(0xFFF97316),
                        "PURPLE" to Color(0xFF9333EA)
                    ).forEach { (name, swatch) ->
                        val selected = settings.highlightColor.equals(name, ignoreCase = true)
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(swatch)
                                .then(
                                    if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.onBackground, CircleShape)
                                    else Modifier
                                )
                                .clickable { viewModel.updateHighlightColor(name) }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(20.dp))
            }
        }
    }

    // 4. Storage Management Sheet (with confirmation & consistent destructive styling)
    if (showStorageSheet) {
        var confirmClearTarget by remember { mutableStateOf<String?>(null) }
        ModalBottomSheet(
            onDismissRequest = { showStorageSheet = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .navigationBarsPadding()
            ) {
                Text("Manage storage", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(12.dp))

                StorageRow(
                    title = "Prepared & cached narration",
                    sizeLabel = cacheSize,
                    canClear = cacheSize != "0.0 MB",
                    onClear = { confirmClearTarget = "doc" }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                StorageRow(
                    title = "Voice previews",
                    sizeLabel = previewCacheSize,
                    canClear = previewCacheSize != "0.0 MB",
                    onClear = { confirmClearTarget = "preview" }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Bundled offline resources", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "${EngineMetadata.MODEL_NAME} + ${EngineMetadata.voiceCount} voices + ${EngineMetadata.LAYOUT_MODEL_NAME}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text("Read-only", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        if (confirmClearTarget != null) {
            AlertDialog(
                onDismissRequest = { confirmClearTarget = null },
                title = { Text("Clear cached audio?") },
                text = { Text("Documents, bookmarks, and reading progress will be preserved.") },
                confirmButton = {
                    TextButton(onClick = {
                        val t = confirmClearTarget
                        confirmClearTarget = null
                        if (t == "preview") {
                            viewModel.clearPreviewCache {
                                coroutineScope.launch { snackbarHostState.showSnackbar("Voice preview cache cleared") }
                            }
                        } else {
                            viewModel.clearDocumentCache {
                                coroutineScope.launch { snackbarHostState.showSnackbar("Narration cache cleared") }
                            }
                        }
                    }) {
                        Text("Clear", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmClearTarget = null }) { Text("Cancel") }
                }
            )
        }
    }

    // 5. About Dialog (sourced from EngineMetadata)
    if (showAboutDialog) {
        AlertDialog(
            onDismissRequest = { showAboutDialog = false },
            title = { Text("${EngineMetadata.APP_NAME} v${EngineMetadata.appVersion}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Fully offline document reader with local neural narration. No cloud uploads, accounts, or telemetry.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        EngineMetadata.engineSummaryLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "Layout engine: ${EngineMetadata.LAYOUT_MODEL_NAME} (${EngineMetadata.LAYOUT_CLASS_COUNT} classes)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showAboutDialog = false }) { Text("Close") }
            }
        )
    }

    // 6. Open-Source Licences Dialog
    if (showLicencesDialog) {
        AlertDialog(
            onDismissRequest = { showLicencesDialog = false },
            title = { Text("Open-source licences") },
            text = {
                Text(
                    "• Gradium ${EngineMetadata.MODEL_NAME} (${EngineMetadata.MODEL_LICENSE})\n" +
                        "• Gradium xn-ptts Runtime (Apache 2.0 / MIT)\n" +
                        "• Gradium Phonon Voices (${EngineMetadata.voiceCount} English embeddings, Apache 2.0)\n" +
                        "• ${EngineMetadata.LAYOUT_MODEL_NAME} ONNX (Apache 2.0)\n" +
                        "• AndroidX Media3, Room, Jetpack Compose, WorkManager (Apache 2.0)\n" +
                        "• PdfBox-Android & ONNX Runtime (Apache 2.0 / MIT)\n" +
                        "• Google ML Kit Text Recognition (on-device Latin OCR)\n" +
                        "• Java Native Access / JNA (LGPL 2.1 / Apache 2.0)\n" +
                        "• Reading Fonts: Roboto (Apache 2.0); Literata, Source Serif 4, Atkinson Hyperlegible, JetBrains Mono (SIL OFL 1.1)\n" +
                        "• Background Ambience: procedurally synthesized locally (no bundled recordings)",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(onClick = { showLicencesDialog = false }) { Text("Close") }
            }
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 6.dp)
    )
}

@Composable
private fun SettingsNavRow(
    title: String,
    value: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            if (value.isNotBlank()) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun StorageRow(
    title: String,
    sizeLabel: String,
    canClear: Boolean,
    onClear: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(text = sizeLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (canClear) {
            TextButton(onClick = onClear) {
                Text("Clear", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
