package com.kokoro.reader.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import com.kokoro.reader.MainActivity
import com.kokoro.reader.R

class KokoroPlaybackService : Service() {

    companion object {
        const val CHANNEL_ID = "kokoro_playback_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_PLAY = "com.kokoro.reader.ACTION_PLAY"
        const val ACTION_PAUSE = "com.kokoro.reader.ACTION_PAUSE"
        const val ACTION_PREV = "com.kokoro.reader.ACTION_PREV"
        const val ACTION_NEXT = "com.kokoro.reader.ACTION_NEXT"
        const val ACTION_STOP = "com.kokoro.reader.ACTION_STOP"
    }

    private val binder = LocalBinder()
    private var mediaSession: MediaSessionCompat? = null
    var progressiveQueue: AudioProgressiveQueue? = null

    inner class LocalBinder : Binder() {
        fun getService(): KokoroPlaybackService = this@KokoroPlaybackService
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        initMediaSession()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Kokoro Reader Audio Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows media controls for audio document reading"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun initMediaSession() {
        mediaSession = MediaSessionCompat(this, "KokoroMediaSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    progressiveQueue?.resume()
                    updateNotification(isPlaying = true)
                }

                override fun onPause() {
                    progressiveQueue?.pause()
                    updateNotification(isPlaying = false)
                }

                override fun onSkipToNext() {
                    progressiveQueue?.let { queue ->
                        val current = queue.currentActiveSegment.value?.index ?: 0
                        queue.seekToSegment(current + 1)
                    }
                }

                override fun onSkipToPrevious() {
                    progressiveQueue?.let { queue ->
                        val current = queue.currentActiveSegment.value?.index ?: 0
                        queue.seekToSegment((current - 1).coerceAtLeast(0))
                    }
                }

                override fun onStop() {
                    progressiveQueue?.stop()
                    stopForeground(true)
                    stopSelf()
                }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> progressiveQueue?.resume()
            ACTION_PAUSE -> progressiveQueue?.pause()
            ACTION_PREV -> {
                val current = progressiveQueue?.currentActiveSegment?.value?.index ?: 0
                progressiveQueue?.seekToSegment((current - 1).coerceAtLeast(0))
            }
            ACTION_NEXT -> {
                val current = progressiveQueue?.currentActiveSegment?.value?.index ?: 0
                progressiveQueue?.seekToSegment(current + 1)
            }
            ACTION_STOP -> {
                progressiveQueue?.stop()
                stopForeground(true)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    fun startForegroundWithNotification(title: String, subtitle: String, isPlaying: Boolean) {
        val notification = buildNotification(title, subtitle, isPlaying)
        startForeground(NOTIFICATION_ID, notification)
    }

    fun updateNotification(title: String = "Kokoro Reader", subtitle: String = "Reading document...", isPlaying: Boolean) {
        val notification = buildNotification(title, subtitle, isPlaying)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(title: String, subtitle: String, isPlaying: Boolean): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val playPauseAction = if (isPlaying) {
            val pauseIntent = Intent(this, KokoroPlaybackService::class.java).apply { action = ACTION_PAUSE }
            val pausePendingIntent = PendingIntent.getService(this, 1, pauseIntent, PendingIntent.FLAG_IMMUTABLE)
            NotificationCompat.Action(android.R.drawable.ic_media_pause, "Pause", pausePendingIntent)
        } else {
            val playIntent = Intent(this, KokoroPlaybackService::class.java).apply { action = ACTION_PLAY }
            val playPendingIntent = PendingIntent.getService(this, 2, playIntent, PendingIntent.FLAG_IMMUTABLE)
            NotificationCompat.Action(android.R.drawable.ic_media_play, "Play", playPendingIntent)
        }

        val prevIntent = Intent(this, KokoroPlaybackService::class.java).apply { action = ACTION_PREV }
        val prevPendingIntent = PendingIntent.getService(this, 3, prevIntent, PendingIntent.FLAG_IMMUTABLE)

        val nextIntent = Intent(this, KokoroPlaybackService::class.java).apply { action = ACTION_NEXT }
        val nextPendingIntent = PendingIntent.getService(this, 4, nextIntent, PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openAppPendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Previous", prevPendingIntent)
            .addAction(playPauseAction)
            .addAction(android.R.drawable.ic_media_next, "Next", nextPendingIntent)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .setOngoing(isPlaying)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        mediaSession?.release()
        mediaSession = null
    }
}
