package com.kokoro.reader.audio

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * KokoroMedia3Player bridges the central NarrationCoordinator to AndroidX Media3 Player.
 *
 * This enables:
 * 1. Lock screen media controls with seekbar scrubber and metadata
 * 2. System notification media player with 15s skip back and forward
 * 3. Bluetooth headset / car AVRCP remote controls
 * 4. Audio focus management
 */
class KokoroMedia3Player(
    private val coordinator: NarrationCoordinator
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val scope = CoroutineScope(Dispatchers.Main + Job())

    init {
        scope.launch {
            coordinator.playbackState.collect {
                invalidateState()
            }
        }
        scope.launch {
            coordinator.currentActiveSegment.collect {
                invalidateState()
            }
        }
        scope.launch {
            coordinator.documentTitle.collect {
                invalidateState()
            }
        }
        scope.launch {
            coordinator.coverImagePath.collect {
                invalidateState()
            }
        }
    }

    override fun getState(): State {
        val state = coordinator.playbackState.value
        val isPlaying = state is AudioPlaybackState.Playing
        val isPaused = state is AudioPlaybackState.Paused
        val isBuffering = state is AudioPlaybackState.Buffering ||
            state is AudioPlaybackState.Preparing ||
            state is AudioPlaybackState.LoadingModel

        val playerState = when {
            isPlaying || isPaused -> Player.STATE_READY
            isBuffering -> Player.STATE_BUFFERING
            state is AudioPlaybackState.Stopped || state is AudioPlaybackState.Completed -> Player.STATE_ENDED
            else -> Player.STATE_IDLE
        }

        val title = coordinator.documentTitle.value.ifBlank { "Attention Reader" }
        val voiceName = coordinator.currentVoice.name

        val coverFile = coordinator.currentCoverImagePath?.let { java.io.File(it) }?.takeIf { it.exists() }
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist("Attention Reader • $voiceName")
            .apply {
                if (coverFile != null) {
                    setArtworkUri(android.net.Uri.fromFile(coverFile))
                }
            }
            .build()

        val mediaItem = MediaItem.Builder()
            .setMediaId("kokoro_active_document")
            .setMediaMetadata(metadata)
            .build()

        val itemData = MediaItemData.Builder("kokoro_active_document")
            .setMediaItem(mediaItem)
            .setMediaMetadata(metadata)
            .build()

        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SET_SPEED_AND_PITCH,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA
            )
            .build()

        return State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(isPlaying || isBuffering, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(playerState)
            .setSeekBackIncrementMs(NarrationCoordinator.SEEK_DELTA_MS)
            .setSeekForwardIncrementMs(NarrationCoordinator.SEEK_DELTA_MS)
            .setPlaylist(listOf(itemData))
            .setPlaybackParameters(PlaybackParameters(coordinator.currentSpeed))
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) {
            coordinator.resume()
        } else {
            coordinator.pause()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int
    ): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_BACK -> coordinator.seekRelativeMs(-NarrationCoordinator.SEEK_DELTA_MS)
            Player.COMMAND_SEEK_FORWARD -> coordinator.seekRelativeMs(NarrationCoordinator.SEEK_DELTA_MS)
            Player.COMMAND_SEEK_TO_NEXT -> coordinator.skipNextSegment()
            Player.COMMAND_SEEK_TO_PREVIOUS -> coordinator.skipPreviousSegment()
            else -> coordinator.seekRelativeMs(0L)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        coordinator.setSpeed(playbackParameters.speed)
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        coordinator.stop()
        return Futures.immediateVoidFuture()
    }
}

