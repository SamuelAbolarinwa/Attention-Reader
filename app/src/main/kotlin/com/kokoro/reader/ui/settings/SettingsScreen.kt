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
import androidx.compose.material3.DividerDefaults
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
import com.kokoro.reader.ui.theme.HighlightBlue
import com.kokoro.reader.ui.theme.HighlightGreen
import com.kokoro.reader.ui.theme.HighlightOrange
import com.kokoro.reader.ui.theme.HighlightPurple
import com.kokoro.reader.ui.theme.HighlightYellow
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
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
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
                    "LIGHT" to "Clean Light",
                    "WARM_SEPIA" to "Warm Sepia (Eye Comfort)",
                    "DARK" to "Dark",
                    "OLED_BLACK" to "Pure OLED Black"
                )
                themes.forEach { (key, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.updateThemeMode(key) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settings.themeMode == key,
                            onClick = { viewModel.updateThemeMode(key) }
                        )
                        Text(text = label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            HorizontalDivider()

            // Typography Section
            SettingsSection(title = "Reader Typography") {
                Text(
                    text = "Font Size: ${settings.fontSizeSp.toInt()} sp",
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = settings.fontSizeSp,
                    onValueChange = { viewModel.updateFontSize(it) },
                    valueRange = 14f..30f,
                    steps = 7
                )

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = "Line Spacing: ${String.format("%.1f", settings.lineSpacingMultiplier)}x",
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = settings.lineSpacingMultiplier,
                    onValueChange = { viewModel.updateLineSpacing(it) },
                    valueRange = 1.1f..2.2f,
                    steps = 10
                )

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = "Side Margins: ${settings.horizontalPaddingDp} dp",
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = settings.horizontalPaddingDp.toFloat(),
                    onValueChange = { viewModel.updateHorizontalPadding(it.toInt()) },
                    valueRange = 8f..32f,
                    steps = 5
                )
            }

            HorizontalDivider()

            // Highlighting Section
            SettingsSection(title = "Speech Highlighting") {
                Text(text = "Highlighting Mode", style = MaterialTheme.typography.bodyMedium)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = settings.highlightMode == "SENTENCE",
                            onClick = { viewModel.updateHighlightMode("SENTENCE") }
                        )
                        Text("Sentence", style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = settings.highlightMode == "WORD",
                            onClick = { viewModel.updateHighlightMode("WORD") }
                        )
                        Text("Word-by-word", style = MaterialTheme.typography.bodyMedium)
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Text(text = "Highlight Color", style = MaterialTheme.typography.bodyMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    val colors = listOf(
                        "YELLOW" to Color(0xFFFFEB3B),
                        "GREEN" to Color(0xFF4CAF50),
                        "BLUE" to Color(0xFF2196F3),
                        "ORANGE" to Color(0xFFFF9800),
                        "PURPLE" to Color(0xFF9C27B0)
                    )
                    colors.forEach { (name, color) ->
                        val isSelected = settings.highlightColor.equals(name, ignoreCase = true)
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(color)
                                .border(
                                    width = if (isSelected) 3.dp else 0.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                    shape = CircleShape
                                )
                                .clickable { viewModel.updateHighlightColor(name) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "Auto-scrolling", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "Automatically scroll text to follow spoken speech",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.autoScrollEnabled,
                        onCheckedChange = { viewModel.updateAutoScroll(it) }
                    )
                }
            }

            HorizontalDivider()

            // Performance & CPU
            SettingsSection(title = "Hardware & Inference (Helio G100)") {
                Text(
                    text = "Inference Threads: ${settings.inferenceThreads}",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "Recommended: 2 threads (utilizes the 2 Cortex-A76 performance cores without overheating).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = settings.inferenceThreads.toFloat(),
                    onValueChange = { viewModel.updateInferenceThreads(it.toInt()) },
                    valueRange = 1f..4f,
                    steps = 2
                )
            }

            HorizontalDivider()

            // Audio Cache Management
            SettingsSection(title = "Audio Cache Management") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Current Cache Usage:", style = MaterialTheme.typography.bodyMedium)
                    Text(cacheSize, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                }

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "Max Cache Limit: ${settings.maxCacheSizeMb} MB",
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = settings.maxCacheSizeMb.toFloat(),
                    onValueChange = { viewModel.updateMaxCacheSizeMb(it.toInt()) },
                    valueRange = 50f..1000f,
                    steps = 18
                )

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedButton(
                    onClick = {
                        viewModel.clearAllAudioCache {
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar("All cached audio removed")
                            }
                        }
                    },
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = null)
                    Spacer(modifier = Modifier.size(8.dp))
                    Text("Clear All Cached Audio")
                }
            }

            Spacer(modifier = Modifier.height(30.dp))
        }
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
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

