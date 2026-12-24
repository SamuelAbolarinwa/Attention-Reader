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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kokoro.reader.audio.AudioPlaybackState
import com.kokoro.reader.audio.BackgroundSoundMode
import com.kokoro.reader.audio.SleepTimerState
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
    onPreviousClicked: () -> Unit = {},
    onNextClicked: () -> Unit = {},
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
    onPocketModeClicked: () -> Unit = {},
    sleepTimerState: SleepTimerState = SleepTimerState(),
    onSleepTimerClicked: () -> Unit = {},
    backgroundSoundMode: BackgroundSoundMode = BackgroundSoundMode.OFF,
    onBackgroundSoundsClicked: () -> Unit = {},
    onBookmarkClicked: () -> Unit = {}
) {
    var showSpeedMenu by remember { mutableStateOf(false) }
    var isDraggingSlider by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(progress) }
    val speedPresets = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

    val dockBg = MaterialTheme.colorScheme.background
    val effectiveProgress = if (isDraggingSlider) dragFraction else progress.coerceIn(0f, 1f)

    val wpm = (155f * currentSpeed.coerceAtLeast(0.5f))
    val totalMins = ceil(totalWords / wpm).toInt().coerceAtLeast(1)
    val elapsedMins = (totalMins * effectiveProgress).toInt()
    val remainingMins = (totalMins - elapsedMins).coerceAtLeast(0)

    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(dockBg)
                .padding(horizontal = 20.dp, vertical = 6.dp)
        ) {
            // Compact status banner only during loading/preparing/buffering/error
            val showBanner = playbackState is AudioPlaybackState.LoadingModel ||
                playbackState is AudioPlaybackState.Preparing ||
                playbackState is AudioPlaybackState.Buffering ||
                playbackState is AudioPlaybackState.Error

            AnimatedVisibility(visible = showBanner, enter = fadeIn(), exit = fadeOut()) {
                Column(modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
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
                                MaterialTheme.colorScheme.onSurfaceVariant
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
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                            color = MaterialTheme.colorScheme.onBackground,
                            trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
                        )
                    }
                }
            }

            // Elapsed & Remaining time
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$elapsedMins min",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = if (totalWords > 0) "$remainingMins min left" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Thin neutral seek bar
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
                    thumbColor = MaterialTheme.colorScheme.onBackground,
                    activeTrackColor = MaterialTheme.colorScheme.onBackground,
                    inactiveTrackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(24.dp)
            )

            Spacer(modifier = Modifier.height(2.dp))

            // Primary Transport Row: Sleep timer, -15s, Play/Pause, +15s, Speed
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Sleep timer (moon icon + compact remaining badge when active)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable { onSleepTimerClicked() }
                        .semantics {
                            contentDescription = if (sleepTimerState.isActive) {
                                "Sleep timer ${sleepTimerState.formattedRemaining()}"
                            } else "Sleep timer"
                        }
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.Bedtime,
                            contentDescription = null,
                            tint = if (sleepTimerState.isActive) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(21.dp)
                        )
                        if (sleepTimerState.isActive) {
                            Text(
                                text = sleepTimerState.formattedRemaining(),
                                fontSize = 9.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1
                            )
                        }
                    }
                }

                // Rewind 15s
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
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Prominent neutral Play/Pause
                Surface(
                    onClick = onPlayPauseClicked,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(56.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (isBuffering ||
                            playbackState is AudioPlaybackState.LoadingModel ||
                            playbackState is AudioPlaybackState.Buffering ||
                            playbackState is AudioPlaybackState.Preparing
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                color = MaterialTheme.colorScheme.background,
                                strokeWidth = 2.5.dp
                            )
                        } else {
                            val isPlaying = playbackState is AudioPlaybackState.Playing
                            Icon(
                                imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = if (isPlaying) "Pause narration" else "Play narration",
                                modifier = Modifier.size(30.dp),
                                tint = MaterialTheme.colorScheme.background
                            )
                        }
                    }
                }

                // Forward 15s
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
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Playback speed
                Box {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(width = 48.dp, height = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { showSpeedMenu = true }
                            .semantics { contentDescription = "Playback speed ${currentSpeed}x" }
                    ) {
                        Text(
                            text = "${currentSpeed}x",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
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
                }
            }

            // Secondary Row: Background sounds, tappable narrator pill, Bookmark
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onBackgroundSoundsClicked,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.MusicNote,
                        contentDescription = "Background sounds",
                        tint = if (backgroundSoundMode != BackgroundSoundMode.OFF) {
                            MaterialTheme.colorScheme.onBackground
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Subtle directly tappable narrator selector displaying actual voice name
                Surface(
                    onClick = onVoiceSelectClicked,
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier.widthIn(max = 220.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.GraphicEq,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = currentVoice.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                IconButton(
                    onClick = onBookmarkClicked,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.BookmarkBorder,
                        contentDescription = "Save bookmark",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}
