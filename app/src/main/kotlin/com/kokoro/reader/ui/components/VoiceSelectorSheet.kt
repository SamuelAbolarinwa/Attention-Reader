package com.kokoro.reader.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetState
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.VoiceCategory
import kotlin.math.roundToInt

enum class PreviewPhase {
    IDLE,
    LOADING,
    PLAYING
}

private enum class VoiceCategoryFilter(val label: String) {
    ALL("All"),
    FAVOURITES("Favourites"),
    RECENT("Recent"),
    MALE("Male"),
    FEMALE("Female"),
    CHARACTERS("Characters")
}

private enum class AccentFilter(val label: String) {
    ALL("All accents"),
    AMERICAN("American"),
    BRITISH("British")
}

private data class PitchPreset(val label: String, val semitones: Float)

private val PITCH_PRESETS = listOf(
    PitchPreset("Deep (-3)", -3f),
    PitchPreset("Warm (-2)", -2f),
    PitchPreset("Lower (-1)", -1f),
    PitchPreset("Natural", 0f),
    PitchPreset("Higher (+1)", 1f),
    PitchPreset("Bright (+2)", 2f)
)

fun formatPitchLabel(semitones: Float): String = when (semitones) {
    -3f -> "Deep (-3 st)"
    -2f -> "Warm (-2 st)"
    -1f -> "Slightly lower (-1 st)"
    0f -> "Natural (0 st)"
    1f -> "Slightly higher (+1 st)"
    2f -> "Bright (+2 st)"
    else -> "${if (semitones > 0f) "+" else ""}$semitones st"
}

/**
 * Shared voice catalog & management UI reused by:
 * - Library -> Voices (full-page)
 * - Settings -> Default narrator (full-page)
 * - Reader -> Waveform icon (modal sheet)
 */
@Composable
fun VoiceManagementContent(
    selectedVoiceId: String,
    defaultVoiceId: String,
    previewingVoiceId: String?,
    previewPhase: PreviewPhase,
    favouriteVoiceIds: Set<String> = emptySet(),
    recentVoiceIds: List<String> = emptyList(),
    currentPitchSemitones: Float = 0f,
    showHeaderTitle: Boolean = true,
    onVoiceRowTap: (KokoroVoice) -> Unit,
    onSetDefaultVoice: (KokoroVoice) -> Unit,
    onPreviewVoice: (KokoroVoice) -> Unit,
    onToggleFavourite: (String) -> Unit = {},
    onPitchChanged: (voiceId: String, semitones: Float) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val allVoices = remember { KokoroVoice.ALL_VOICES }
    val currentVoice = remember(selectedVoiceId, allVoices) {
        KokoroVoice.findById(selectedVoiceId)
    }

    var categoryFilter by remember { mutableStateOf(VoiceCategoryFilter.ALL) }
    var accentFilter by remember { mutableStateOf(AccentFilter.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var showPitchControls by remember { mutableStateOf(false) }

    val recentVoicesOrdered = remember(allVoices, recentVoiceIds) {
        recentVoiceIds.mapNotNull { id -> allVoices.firstOrNull { it.id == id } }
    }

    val filteredVoices = remember(allVoices, categoryFilter, accentFilter, searchQuery, favouriteVoiceIds, recentVoicesOrdered) {
        val q = searchQuery.trim().lowercase()
        val base = if (categoryFilter == VoiceCategoryFilter.RECENT) recentVoicesOrdered else allVoices
        base.filter { v ->
            val catOk = when (categoryFilter) {
                VoiceCategoryFilter.ALL, VoiceCategoryFilter.RECENT -> true
                VoiceCategoryFilter.FAVOURITES -> favouriteVoiceIds.contains(v.id)
                VoiceCategoryFilter.MALE -> v.category == VoiceCategory.MALE
                VoiceCategoryFilter.FEMALE -> v.category == VoiceCategory.FEMALE
                VoiceCategoryFilter.CHARACTERS -> v.category == VoiceCategory.CHARACTER
            }
            val accentOk = if (categoryFilter == VoiceCategoryFilter.CHARACTERS || accentFilter == AccentFilter.ALL) {
                true
            } else {
                v.accent.equals(accentFilter.label, ignoreCase = true)
            }
            val searchOk = q.isEmpty() ||
                v.name.lowercase().contains(q) ||
                v.accent.lowercase().contains(q) ||
                v.description.lowercase().contains(q)
            catOk && accentOk && searchOk
        }
    }

    val recommendedVoices = remember(allVoices, categoryFilter, accentFilter, searchQuery) {
        if (categoryFilter == VoiceCategoryFilter.ALL && accentFilter == AccentFilter.ALL && searchQuery.isBlank()) {
            allVoices.filter { it.isRecommended }
        } else {
            emptyList()
        }
    }

    Column(modifier = modifier) {
        if (showHeaderTitle) {
            Text(
                text = "Narrators (${allVoices.size})",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
        }

        // Current / default narrator header + pitch controls
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = "Selected narrator",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = currentVoice.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (currentVoice.id == defaultVoiceId) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Default",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else if (currentVoice.accent.isNotBlank()) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = currentVoice.accent,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Text(
                            text = "Pitch: ${formatPitchLabel(currentPitchSemitones)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = { showPitchControls = !showPitchControls },
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = "Adjust pitch",
                            tint = if (showPitchControls || currentPitchSemitones != 0f) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                    IconButton(
                        onClick = { onToggleFavourite(currentVoice.id) },
                        modifier = Modifier.size(44.dp)
                    ) {
                        val isFav = favouriteVoiceIds.contains(currentVoice.id)
                        Icon(
                            imageVector = if (isFav) Icons.Default.Star else Icons.Default.StarBorder,
                            contentDescription = if (isFav) "Remove favourite" else "Add favourite",
                            tint = if (isFav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    PreviewActionButton(
                        voiceName = currentVoice.name,
                        phase = if (previewingVoiceId == currentVoice.id) previewPhase else PreviewPhase.IDLE,
                        onClick = { onPreviewVoice(currentVoice) }
                    )
                }

                if (currentVoice.id != defaultVoiceId) {
                    Spacer(modifier = Modifier.height(4.dp))
                    TextButton(
                        onClick = { onSetDefaultVoice(currentVoice) },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                    ) {
                        Text("Set as default", style = MaterialTheme.typography.labelMedium)
                    }
                }

                if (showPitchControls) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Voice pitch (independent of speed)",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (currentPitchSemitones != 0f) {
                            TextButton(onClick = { onPitchChanged(currentVoice.id, 0f) }) {
                                Text("Reset", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(vertical = 4.dp)
                    ) {
                        items(PITCH_PRESETS, key = { it.label }) { preset ->
                            FilterChip(
                                selected = currentPitchSemitones == preset.semitones,
                                onClick = { onPitchChanged(currentVoice.id, preset.semitones) },
                                label = { Text(preset.label, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                    Slider(
                        value = currentPitchSemitones,
                        onValueChange = { raw ->
                            val snapped = ((raw * 2f).roundToInt() / 2f).coerceIn(-3f, 2f)
                            onPitchChanged(currentVoice.id, snapped)
                        },
                        valueRange = -3f..2f,
                        steps = 9
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search name, accent, or tone") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(Icons.Default.Close, contentDescription = "Clear search")
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(VoiceCategoryFilter.entries, key = { it.name }) { filter ->
                val count = when (filter) {
                    VoiceCategoryFilter.ALL -> allVoices.size
                    VoiceCategoryFilter.FAVOURITES -> favouriteVoiceIds.size
                    VoiceCategoryFilter.RECENT -> recentVoicesOrdered.size
                    VoiceCategoryFilter.MALE -> allVoices.count { it.category == VoiceCategory.MALE }
                    VoiceCategoryFilter.FEMALE -> allVoices.count { it.category == VoiceCategory.FEMALE }
                    VoiceCategoryFilter.CHARACTERS -> allVoices.count { it.category == VoiceCategory.CHARACTER }
                }
                FilterChip(
                    selected = categoryFilter == filter,
                    onClick = { categoryFilter = filter },
                    label = { Text("${filter.label} ($count)") }
                )
            }
        }

        if (categoryFilter != VoiceCategoryFilter.CHARACTERS) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 2.dp)
            ) {
                items(AccentFilter.entries, key = { it.name }) { accent ->
                    FilterChip(
                        selected = accentFilter == accent,
                        onClick = { accentFilter = accent },
                        label = { Text(accent.label, style = MaterialTheme.typography.labelSmall) }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 24.dp)
        ) {
            if (recommendedVoices.isNotEmpty()) {
                item(key = "header_recommended") {
                    Text(
                        text = "Recommended for extended reading",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 6.dp)
                    )
                }
                items(recommendedVoices, key = { "rec_${it.id}" }) { voice ->
                    VoiceRow(
                        voice = voice,
                        isSelected = voice.id == currentVoice.id,
                        isDefault = voice.id == defaultVoiceId,
                        isFavourite = favouriteVoiceIds.contains(voice.id),
                        previewPhase = if (previewingVoiceId == voice.id) previewPhase else PreviewPhase.IDLE,
                        onSelect = { onVoiceRowTap(voice) },
                        onSetDefault = { onSetDefaultVoice(voice) },
                        onPreview = { onPreviewVoice(voice) },
                        onToggleFavourite = { onToggleFavourite(voice.id) }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                }
                item(key = "header_all") {
                    Text(
                        text = "All voices",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp, bottom = 6.dp)
                    )
                }
            }

            if (filteredVoices.isEmpty()) {
                item(key = "empty_filter") {
                    Text(
                        text = when (categoryFilter) {
                            VoiceCategoryFilter.FAVOURITES -> "No favourite voices yet."
                            VoiceCategoryFilter.RECENT -> "No recently used voices yet."
                            else -> "No matching voices found."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 24.dp)
                    )
                }
            }

            items(filteredVoices, key = { it.id }) { voice ->
                VoiceRow(
                    voice = voice,
                    isSelected = voice.id == currentVoice.id,
                    isDefault = voice.id == defaultVoiceId,
                    isFavourite = favouriteVoiceIds.contains(voice.id),
                    previewPhase = if (previewingVoiceId == voice.id) previewPhase else PreviewPhase.IDLE,
                    onSelect = { onVoiceRowTap(voice) },
                    onSetDefault = { onSetDefaultVoice(voice) },
                    onPreview = { onPreviewVoice(voice) },
                    onToggleFavourite = { onToggleFavourite(voice.id) }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceSelectorSheet(
    selectedVoiceId: String,
    defaultVoiceId: String = selectedVoiceId,
    previewingVoiceId: String?,
    previewPhase: PreviewPhase = if (previewingVoiceId != null) PreviewPhase.PLAYING else PreviewPhase.IDLE,
    favouriteVoiceIds: Set<String> = emptySet(),
    recentVoiceIds: List<String> = emptyList(),
    currentPitchSemitones: Float = 0f,
    onVoiceSelected: (KokoroVoice) -> Unit,
    onSetDefaultVoice: (KokoroVoice) -> Unit = {},
    onPreviewVoice: (KokoroVoice) -> Unit,
    onToggleFavourite: (String) -> Unit = {},
    onPitchChanged: (voiceId: String, semitones: Float) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
    sheetState: SheetState
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        VoiceManagementContent(
            selectedVoiceId = selectedVoiceId,
            defaultVoiceId = defaultVoiceId,
            previewingVoiceId = previewingVoiceId,
            previewPhase = previewPhase,
            favouriteVoiceIds = favouriteVoiceIds,
            recentVoiceIds = recentVoiceIds,
            currentPitchSemitones = currentPitchSemitones,
            showHeaderTitle = true,
            onVoiceRowTap = onVoiceSelected,
            onSetDefaultVoice = onSetDefaultVoice,
            onPreviewVoice = onPreviewVoice,
            onToggleFavourite = onToggleFavourite,
            onPitchChanged = onPitchChanged,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(horizontal = 16.dp)
        )
    }
}

@Composable
private fun PreviewActionButton(
    voiceName: String,
    phase: PreviewPhase,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(44.dp)
    ) {
        when (phase) {
            PreviewPhase.LOADING -> CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary
            )
            PreviewPhase.PLAYING -> Icon(
                imageVector = Icons.Default.Stop,
                contentDescription = "Stop preview of $voiceName",
                tint = MaterialTheme.colorScheme.primary
            )
            PreviewPhase.IDLE -> Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = "Preview $voiceName",
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun VoiceRow(
    voice: KokoroVoice,
    isSelected: Boolean,
    isDefault: Boolean,
    isFavourite: Boolean,
    previewPhase: PreviewPhase,
    onSelect: () -> Unit,
    onSetDefault: () -> Unit,
    onPreview: () -> Unit,
    onToggleFavourite: () -> Unit
) {
    var showMenu by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect() }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isSelected || isDefault) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = if (isDefault) "Default narrator" else "Selected narrator",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
        }

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = voice.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isSelected || isDefault) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected || isDefault) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (isDefault) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Default",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else if (voice.accent.isNotBlank()) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = voice.accent,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (voice.category == VoiceCategory.CHARACTER) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Character",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (voice.description.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = voice.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        PreviewActionButton(
            voiceName = voice.name,
            phase = previewPhase,
            onClick = onPreview
        )

        Box {
            IconButton(
                onClick = { showMenu = true },
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = "Voice actions for ${voice.name}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            DropdownMenu(
                expanded = showMenu,
                onDismissRequest = { showMenu = false }
            ) {
                DropdownMenuItem(
                    text = { Text(if (previewPhase == PreviewPhase.IDLE) "Preview voice" else "Stop preview") },
                    onClick = {
                        showMenu = false
                        onPreview()
                    }
                )
                DropdownMenuItem(
                    text = { Text(if (isFavourite) "Remove favourite" else "Add to favourites") },
                    onClick = {
                        showMenu = false
                        onToggleFavourite()
                    }
                )
                if (!isDefault) {
                    DropdownMenuItem(
                        text = { Text("Set as default") },
                        onClick = {
                            showMenu = false
                            onSetDefault()
                        }
                    )
                }
            }
        }
    }
}
