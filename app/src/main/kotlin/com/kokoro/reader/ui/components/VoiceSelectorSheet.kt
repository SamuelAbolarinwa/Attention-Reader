package com.kokoro.reader.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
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

private enum class VoiceCategoryFilter(val label: String) {
    ALL("All"),
    FAVOURITES("Favourites"),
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceSelectorSheet(
    selectedVoiceId: String,
    previewingVoiceId: String?,
    favouriteVoiceIds: Set<String> = emptySet(),
    currentPitchSemitones: Float = 0f,
    onVoiceSelected: (KokoroVoice) -> Unit,
    onPreviewVoice: (KokoroVoice) -> Unit,
    onToggleFavourite: (String) -> Unit = {},
    onPitchChanged: (voiceId: String, semitones: Float) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
    sheetState: SheetState
) {
    val allVoices = remember { KokoroVoice.ALL_VOICES }
    val currentVoice = remember(selectedVoiceId, allVoices) {
        KokoroVoice.findById(selectedVoiceId)
    }

    var categoryFilter by remember { mutableStateOf(VoiceCategoryFilter.ALL) }
    var accentFilter by remember { mutableStateOf(AccentFilter.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var showPitchControls by remember { mutableStateOf(false) }

    val filteredVoices = remember(allVoices, categoryFilter, accentFilter, searchQuery, favouriteVoiceIds) {
        val q = searchQuery.trim().lowercase()
        allVoices.filter { v ->
            val catOk = when (categoryFilter) {
                VoiceCategoryFilter.ALL -> true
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

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(horizontal = 16.dp)
        ) {
            Text(
                text = "Narrators (${allVoices.size})",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))

            // A. Current Narrator Header + Pitch Toggle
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
                                if (currentVoice.accent.isNotBlank()) {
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
                            modifier = Modifier.size(48.dp)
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
                            modifier = Modifier.size(48.dp)
                        ) {
                            val isFav = favouriteVoiceIds.contains(currentVoice.id)
                            Icon(
                                imageVector = if (isFav) Icons.Default.Star else Icons.Default.StarBorder,
                                contentDescription = if (isFav) "Remove favourite" else "Add favourite",
                                tint = if (isFav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(
                            onClick = { onPreviewVoice(currentVoice) },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = if (previewingVoiceId == currentVoice.id) Icons.Default.Stop else Icons.Default.PlayArrow,
                                contentDescription = "Preview current narrator",
                                tint = MaterialTheme.colorScheme.primary
                            )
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
                                text = "Voice Pitch (independent of speed)",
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

            // D. Lightweight Offline Search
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

            // B. Category Filters
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(VoiceCategoryFilter.entries, key = { it.name }) { filter ->
                    val count = when (filter) {
                        VoiceCategoryFilter.ALL -> allVoices.size
                        VoiceCategoryFilter.FAVOURITES -> favouriteVoiceIds.size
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

            // C. Accent Filters (hidden for Characters since characters have no accent metadata)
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

            // E. Lazy Voice List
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
                            isFavourite = favouriteVoiceIds.contains(voice.id),
                            isPreviewing = previewingVoiceId == voice.id,
                            onSelect = { onVoiceSelected(voice) },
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

                items(filteredVoices, key = { it.id }) { voice ->
                    VoiceRow(
                        voice = voice,
                        isSelected = voice.id == currentVoice.id,
                        isFavourite = favouriteVoiceIds.contains(voice.id),
                        isPreviewing = previewingVoiceId == voice.id,
                        onSelect = { onVoiceSelected(voice) },
                        onPreview = { onPreviewVoice(voice) },
                        onToggleFavourite = { onToggleFavourite(voice.id) }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                }
            }
        }
    }
}

@Composable
private fun VoiceRow(
    voice: KokoroVoice,
    isSelected: Boolean,
    isFavourite: Boolean,
    isPreviewing: Boolean,
    onSelect: () -> Unit,
    onPreview: () -> Unit,
    onToggleFavourite: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect() }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isSelected) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = "Selected",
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
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                )
                if (voice.accent.isNotBlank()) {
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

        IconButton(
            onClick = onToggleFavourite,
            modifier = Modifier.size(48.dp)
        ) {
            Icon(
                imageVector = if (isFavourite) Icons.Default.Star else Icons.Default.StarBorder,
                contentDescription = if (isFavourite) "Unfavourite ${voice.name}" else "Favourite ${voice.name}",
                tint = if (isFavourite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        IconButton(
            onClick = onPreview,
            modifier = Modifier.size(48.dp)
        ) {
            if (isPreviewing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
            } else {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = "Preview ${voice.name}",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
