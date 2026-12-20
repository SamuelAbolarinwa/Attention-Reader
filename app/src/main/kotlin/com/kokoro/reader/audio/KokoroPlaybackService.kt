package com.kokoro.reader.audio

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.MainActivity
import com.kokoro.reader.R

/**
 * KokoroPlaybackService is the authoritative AndroidX Media3 MediaSessionService managing
 * background narration, lock-screen controls, notification actions, and Bluetooth media keys.
 */
@OptIn(UnstableApi::class)
class KokoroPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val app = application as KokoroReaderApp

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelName(R.string.notification_channel_name)
                .build().apply {
                    setSmallIcon(R.drawable.ic_stat_attention_reader)
                }
        )

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val player = KokoroMedia3Player(app.narrationCoordinator)
        mediaSession = MediaSession.Builder(this, player)
            .setId("AttentionReaderMediaSession")
            .setSessionActivity(openAppPendingIntent)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.playbackState == androidx.media3.common.Player.STATE_ENDED) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        (application as? KokoroReaderApp)?.narrationCoordinator?.releaseNarrationWakeLock()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }
}
