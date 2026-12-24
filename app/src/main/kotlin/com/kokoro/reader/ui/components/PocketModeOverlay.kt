package com.kokoro.reader.ui.components

import android.app.Activity
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kokoro.reader.audio.AudioPlaybackState

@Composable
fun PocketModeOverlay(
    documentTitle: String,
    playbackState: AudioPlaybackState,
    progressPercent: Int,
    keepScreenOn: Boolean,
    dimDisplay: Boolean,
    allowScreenSleepOverride: Boolean = false,
    onUnlock: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val unlockThresholdPx = with(density) { 120.dp.toPx() }
    var dragDistancePx by remember { mutableFloatStateOf(0f) }

    // Window-scoped keep-screen-on and dimming; sleep-timer expiry clears FLAG_KEEP_SCREEN_ON immediately
    val effectiveKeepScreenOn = keepScreenOn && !allowScreenSleepOverride
    DisposableEffect(effectiveKeepScreenOn, dimDisplay) {
        val window = (context as? Activity)?.window
        val prevBrightness = window?.attributes?.screenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (window != null) {
            if (effectiveKeepScreenOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            if (dimDisplay) {
                val lp = window.attributes
                lp.screenBrightness = 0.03f
                window.attributes = lp
            }
        }
        onDispose {
            if (window != null) {
                if (effectiveKeepScreenOn) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                if (dimDisplay) {
                    val lp = window.attributes
                    lp.screenBrightness = prevBrightness
                    window.attributes = lp
                }
            }
        }
    }

    val statusText = when (playbackState) {
        is AudioPlaybackState.Playing -> "Playing"
        is AudioPlaybackState.Buffering -> "Buffering"
        is AudioPlaybackState.Preparing -> "Preparing"
        is AudioPlaybackState.Paused -> "Paused"
        is AudioPlaybackState.Completed -> "Completed"
        else -> "Ready"
    }

    // Full-screen container with dedicated background touch absorber behind unlock controls
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF090A0C))
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
        )
        // Top deliberate downward-swipe unlock region
        Surface(
            color = Color(0xFF15181C),
            shape = RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .pointerInput(unlockThresholdPx) {
                    detectVerticalDragGestures(
                        onDragStart = { dragDistancePx = 0f },
                        onDragEnd = { dragDistancePx = 0f },
                        onDragCancel = { dragDistancePx = 0f },
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            if (dragAmount > 0f) {
                                dragDistancePx += dragAmount
                                if (dragDistancePx >= unlockThresholdPx) {
                                    dragDistancePx = 0f
                                    onUnlock()
                                }
                            }
                        }
                    )
                }
                .semantics { contentDescription = "Swipe down to unlock Pocket Mode" }
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(vertical = 20.dp, horizontal = 16.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    tint = Color(0xFF7ED4AD),
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Pocket Mode Active",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFE6E8E5)
                )
                Text(
                    text = "Swipe down here to unlock",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF8E949A)
                )
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = null,
                    tint = Color(0xFF8E949A),
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // Minimal centre status info
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 32.dp)
        ) {
            Text(
                text = documentTitle.replace('_', ' '),
                style = MaterialTheme.typography.titleMedium,
                color = Color(0xFFDCDFD9),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "$statusText • $progressPercent%",
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFF7ED4AD)
            )
        }

        // Accessible fallback unlock control at bottom
        OutlinedButton(
            onClick = onUnlock,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 28.dp)
        ) {
            Text("Unlock", color = Color(0xFF8E949A))
        }
    }
}
