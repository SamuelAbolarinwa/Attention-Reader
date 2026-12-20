package com.kokoro.reader.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kokoro.reader.audio.AudioPlaybackState
import com.kokoro.reader.data.model.KokoroVoice
import kotlin.math.ceil

@Composable
fun AudioControlsBar(
    playbackState: AudioPlaybackState,
    isBuffering: Boolean,
    currentVoice: KokoroVoice,
    currentSpeed: Float,
    progress: Float,
    totalWords: Int = 0,
    onPlayPauseClicked: () -> Unit,
    onPreviousClicked: () -> Unit,
    onNextClicked: () -> Unit,
    onSeekToFraction: (Float) -> Unit = {},
    onSpeedChanged: (Float) -> Unit,
    onVoiceSelectClicked: () -> Unit,
    onAppearanceClicked: () -> Unit = {},
    modifier: Modifier = Modifier,
    bufferedDurationSec: Float = 0f,
    onSeekBack15Clicked: () -> Unit = {},
    onSeekForward15Clicked: () -> Unit = {},
    onForceStartNow: () -> Unit = {},
    onCancelPrefill: () -> Unit = {},
    onPocketModeClicked: () -> Unit = {}
) {
    var showSpeedMenu by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var isDraggingSlider by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(progress) }
    val speedPresets = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

    val dockBg = MaterialTheme.colorScheme.surface
    val effectiveProgress = if (isDraggingSlider) dragFraction else progress.coerceIn(0f, 1f)
    val percentInt = (effectiveProgress * 100).toInt().coerceIn(0, 100)

    val wpm = (155f * currentSpeed.coerceAtLeast(0.5f))
    val totalMins = ceil(totalWords / wpm).toInt().coerceAtLeast(1)
    val elapsedMins = (totalMins * effectiveProgress).toInt()
    val remainingMins = (totalMins - elapsedMins).coerceAtLeast(0)

    Column(
        modifier = modifier.fillMaxWidth()
    ) {
        HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(dockBg)
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp)
        ) {
            // Loading / Preparing / Buffering / Error status banner
            val showBanner = playbackState is AudioPlaybackState.LoadingModel ||
                playbackState is AudioPlaybackState.Preparing ||
                playbackState is AudioPlaybackState.Buffering ||
                playbackState is AudioPlaybackState.Error

            AnimatedVisibility(
                visible = showBanner,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp)
                ) {
                    val statusMsg = when (playbackState) {
                        is AudioPlaybackState.LoadingModel -> playbackState.message
                        is AudioPlaybackState.Preparing -> playbackState.message
                        is AudioPlaybackState.Buffering -> playbackState.message
                        is AudioPlaybackState.Error -> playbackState.message
                        else -> ""
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = statusMsg,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (playbackState is AudioPlaybackState.Error) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.weight(1f)
                        )
                        if (playbackState is AudioPlaybackState.Preparing && playbackState.targetChunks > 1) {
                            TextButton(onClick = onForceStartNow) {
                                Text("Play now", style = MaterialTheme.typography.labelSmall)
                            }
                            TextButton(onClick = onCancelPrefill) {
                                Text("Cancel", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    if (playbackState !is AudioPlaybackState.Error) {
                        Spacer(modifier = Modifier.height(3.dp))
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
                        )
                    }
                }
            }

            // Elapsed & Remaining labels
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$elapsedMins min • $percentInt%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = if (totalWords > 0) "$remainingMins min left • $totalWords words" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Draggable Seek Slider
            Slider(
                value = effectiveProgress,
                onValueChange = {
                    isDraggingSlider = true
                    dragFraction = it
                },
                onValueChangeFinished = {
                    isDraggingSlider = false
                    onSeekToFraction(dragFraction)
                },
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.onBackground,
                    inactiveTrackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(28.dp)
            )

            Spacer(modifier = Modifier.height(4.dp))

            // Primary Transport Row: Voice, -15s, Play/Pause, +15s, Speed/More
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Voice selector
                IconButton(
                    onClick = onVoiceSelectClicked,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = "Select narrator (${currentVoice.name})",
                        tint = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.size(26.dp)
                    )
                }

                // Rewind 15s (actual 15 glyph, 48dp target)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable { onSeekBack15Clicked() }
                        .semantics { contentDescription = "Rewind 15 seconds" }
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.Replay,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = "-15",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Prominent Central Play/Pause Button
                Surface(
                    onClick = onPlayPauseClicked,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .size(62.dp)
                        .shadow(8.dp, CircleShape)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (isBuffering ||
                            playbackState is AudioPlaybackState.LoadingModel ||
                            playbackState is AudioPlaybackState.Buffering ||
                            playbackState is AudioPlaybackState.Preparing
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(26.dp),
                                color = MaterialTheme.colorScheme.primary,
                                strokeWidth = 2.5.dp
                            )
                        } else {
                            val isPlaying = playbackState is AudioPlaybackState.Playing
                            Icon(
                                imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = if (isPlaying) "Pause narration" else "Play narration",
                                modifier = Modifier.size(32.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }

                // Forward 15s (actual 15 glyph, 48dp target)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable { onSeekForward15Clicked() }
                        .semantics { contentDescription = "Forward 15 seconds" }
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = "+15",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Speed / Secondary Controls Menu
                Box {
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { showSpeedMenu = true }
                                .padding(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = "${currentSpeed}x",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                        }
                        IconButton(
                            onClick = { showMoreMenu = true },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreHoriz,
                                contentDescription = "More playback controls",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = showSpeedMenu,
                        onDismissRequest = { showSpeedMenu = false }
                    ) {
                        speedPresets.forEach { speed ->
                            DropdownMenuItem(
                                text = { Text("${speed}x") },
                                onClick = {
                                    onSpeedChanged(speed)
                                    showSpeedMenu = false
                                }
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = showMoreMenu,
                        onDismissRequest = { showMoreMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Previous sentence") },
                            leadingIcon = { Icon(Icons.Default.SkipPrevious, contentDescription = null) },
                            onClick = {
                                onPreviousClicked()
                                showMoreMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Next sentence") },
                            leadingIcon = { Icon(Icons.Default.SkipNext, contentDescription = null) },
                            onClick = {
                                onNextClicked()
                                showMoreMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Pocket Mode") },
                            leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null) },
                            onClick = {
                                showMoreMenu = false
                                onPocketModeClicked()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Reading appearance") },
                            leadingIcon = { Icon(Icons.Default.Tune, contentDescription = null) },
                            onClick = {
                                onAppearanceClicked()
                                showMoreMenu = false
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            // Footer: Elapsed / Total Reading Minutes
            Text(
                text = "$elapsedMins/$totalMins minutes read • ${currentVoice.name}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
        }
    }
}
