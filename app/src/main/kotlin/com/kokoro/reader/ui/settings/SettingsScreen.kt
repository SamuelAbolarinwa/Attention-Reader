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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.kokoro.reader.BuildConfig
import com.kokoro.reader.ui.theme.getWordHighlightColor
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val settings by viewModel.settings.collectAsState()
    val cacheSize by viewModel.cacheSizeFormatted.collectAsState()
    val previewCacheSize by viewModel.previewCacheSizeFormatted.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Appearance & Settings") },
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
        modifier = modifier.fillMaxSize()
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(MaterialTheme.colorScheme.background)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Theme Section
            SettingsSection(title = "Appearance & Theme") {
                val themes = listOf(
                    "SYSTEM" to "System Default",
                    "DARK" to "Ink Dark (Default)",
                    "LIGHT" to "Warm Paper Light",
                    "WARM_SEPIA" to "Warm Sepia",
                    "OLED_BLACK" to "OLED True Black"
                )
                themes.forEach { (id, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.updateThemeMode(id) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settings.themeMode.equals(id, ignoreCase = true),
                            onClick = { viewModel.updateThemeMode(id) }
                        )
                        Text(text = label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            HorizontalDivider()

            // Typography Section
            SettingsSection(title = "Reader Typography") {
                Text(
                    text = "Font Family",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val families = listOf("SANS" to "Sans-Serif", "SERIF" to "Editorial Serif", "MONO" to "Monospace")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    families.forEach { (id, label) ->
                        val selected = settings.fontFamily.equals(id, ignoreCase = true)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceVariant
                                )
                                .clickable { viewModel.updateFontFamily(id) }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Text("Font Size: ${settings.fontSizeSp.toInt()} sp", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = settings.fontSizeSp,
                    onValueChange = { viewModel.updateFontSize(it) },
                    valueRange = 14f..28f
                )

                Text(
                    "Line Spacing: ${String.format("%.1f", settings.lineSpacingMultiplier)}x",
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = settings.lineSpacingMultiplier,
                    onValueChange = { viewModel.updateLineSpacing(it) },
                    valueRange = 1.1f..2.0f
                )

                Text("Reading Margins: ${settings.horizontalPaddingDp} dp", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = settings.horizontalPaddingDp.toFloat(),
                    onValueChange = { viewModel.updateHorizontalPadding(it.toInt()) },
                    valueRange = 12f..36f
                )
            }

            HorizontalDivider()

            // Dual-Level Highlighting Section
            SettingsSection(title = "Synchronised Highlighting") {
                val modes = listOf(
                    "SENTENCE" to "Sentence (Recommended)",
                    "PARAGRAPH" to "Paragraph",
                    "SENTENCE_AND_WORD" to "Sentence + Word (estimated)",
                    "PARAGRAPH_AND_WORD" to "Paragraph + Word (estimated)",
                    "WORD" to "Word only (estimated)",
                    "NONE" to "Highlighting disabled"
                )
                modes.forEach { (id, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.updateHighlightMode(id) }
                            .padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settings.highlightMode.equals(id, ignoreCase = true),
                            onClick = { viewModel.updateHighlightMode(id) }
                        )
                        Text(text = label, style = MaterialTheme.typography.bodyMedium)
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                Text("Highlight Color", style = MaterialTheme.typography.bodyMedium)
                Spacer(modifier = Modifier.height(8.dp))

                val colors = listOf("MINT", "BLUE", "AMBER", "YELLOW")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    colors.forEach { colorName ->
                        val isSelected = settings.highlightColor.equals(colorName, ignoreCase = true)
                        val colorVal = getWordHighlightColor(colorName)
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(colorVal)
                                .border(
                                    width = if (isSelected) 3.dp else 1.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.4f),
                                    shape = CircleShape
                                )
                                .clickable { viewModel.updateHighlightColor(colorName) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Intelligent Auto-Scroll", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Keep active passage visible; pauses when you scroll",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.autoScrollEnabled,
                        onCheckedChange = { viewModel.updateAutoScroll(it) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Keep screen on while reading", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.keepScreenOnReading,
                        onCheckedChange = { viewModel.updateKeepScreenOnReading(it) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Keep screen on in Pocket Mode", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.keepScreenOnPocketMode,
                        onCheckedChange = { viewModel.updateKeepScreenOnPocketMode(it) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Dim display in Pocket Mode", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.dimPocketMode,
                        onCheckedChange = { viewModel.updateDimPocketMode(it) }
                    )
                }
            }

            HorizontalDivider()

            // Storage & Generated Audio Cache
            SettingsSection(title = "Storage & Audio Cache") {
                Text(
                    "Bundled offline assets: Phonon 31M Q4_K + 42 English voices (read-only)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Voice preview cache: $previewCacheSize", style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(
                        onClick = {
                            viewModel.clearPreviewCache {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar("Voice preview cache cleared")
                                }
                            }
                        }
                    ) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(" Clear")
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Document narration cache: $cacheSize", style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(
                        onClick = {
                            viewModel.clearDocumentCache {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar("Document audio cache cleared")
                                }
                            }
                        },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(" Clear")
                    }
                }
            }

            HorizontalDivider()

            // About & Open-Source Attribution
            SettingsSection(title = "About Attention Reader") {
                Text(
                    "Attention Reader v${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    "Fully offline document reader with on-device neural narration. No cloud uploads, telemetry, or accounts.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Engine: Phonon 13.3M EN Q8 (${settings.inferenceThreads} CPU threads, 24 kHz mono) • 42 English voices",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Open-Source & Model Notices:\n" +
                        "• Gradium Phonon 13.3M EN (CC BY-NC 4.0 — personal, non-commercial use)\n" +
                        "• Gradium xn-ptts Runtime (Apache 2.0 / MIT)\n" +
                        "• Gradium Phonon Voices (42 English embeddings, Apache 2.0, rev 48cc4f31)\n" +
                        "• PP-DocLayout-S ONNX (Apache 2.0)\n" +
                        "• AndroidX Media3, Room, Jetpack Compose, WorkManager (Apache 2.0)\n" +
                        "• PdfBox-Android & ONNX Runtime (Apache 2.0 / MIT)\n" +
                        "• Google ML Kit Text Recognition (on-device Latin OCR)\n" +
                        "• Java Native Access / JNA (LGPL 2.1 / Apache 2.0)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.height(10.dp))
        content()
    }
}
