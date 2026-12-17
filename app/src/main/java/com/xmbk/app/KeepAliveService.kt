package com.xmbk.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * Foreground service + notifikasi media: menampilkan judul lagu dan tombol
 * Sebelumnya / Jeda-Putar / Berikutnya, serta menjaga proses tetap hidup di latar belakang.
 */
class KeepAliveService : Service() {

    companion object {
        const val A_PREV = "com.xmbk.app.PREV"
        const val A_TOGGLE = "com.xmbk.app.TOGGLE"
        const val A_NEXT = "com.xmbk.app.NEXT"

        @Volatile
        private var inst: KeepAliveService? = null

        /** Dipanggil dari halaman web (lewat jembatan JS) tiap lagu/status berubah. */
        fun update(title: String, playing: Boolean) {
            val s = inst ?: return
            s.main.post { s.setNow(title, playing) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var session: MediaSession? = null
    private var title = ""
    private var playing = false
    private var fg = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        inst = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("xmbk", "XMB Musik", NotificationManager.IMPORTANCE_LOW)
        )
        session = MediaSession(this, "xmbk").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = send("play")
                override fun onPause() = send("pause")
                override fun onSkipToNext() = send("next")
                override fun onSkipToPrevious() = send("prev")
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_PREV -> send("prev")
            A_TOGGLE -> send("toggle")
            A_NEXT -> send("next")
        }
        refresh()
        if (wake == null) {
            val pm = getSystemService(PowerManager::class.java)
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xmbk:keep").apply { acquire() }
        }
        return START_STICKY
    }

    private fun send(cmd: String) {
        MainActivity.instance?.runJs("window.xmbCmd&&xmbCmd('$cmd')")
    }

    private fun setNow(t: String, p: Boolean) {
        if (t == title && p == playing) return
        title = t
        playing = p
        refresh()
    }

    private fun action(res: Int, label: String, act: String): Notification.Action {
        val pi = PendingIntent.getService(
            this, act.hashCode(),
            Intent(this, KeepAliveService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource(this, res), label, pi).build()
    }

    private fun refresh() {
        val label = if (title.isEmpty()) "XMB Launcher" else title
        session?.let { s ->
            s.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, label)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "XMB Launcher")
                    .build()
            )
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    )
                    .setState(
                        if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f
                    )
                    .build()
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, "xmbk")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(label)
            .setContentText(
                when {
                    title.isEmpty() -> "Belum ada lagu diputar"
                    playing -> "Sedang diputar"
                    else -> "Dijeda"
                }
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(android.R.drawable.ic_media_previous, "Sebelumnya", A_PREV))
            .addAction(
                action(
                    if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    if (playing) "Jeda" else "Putar", A_TOGGLE
                )
            )
            .addAction(action(android.R.drawable.ic_media_next, "Berikutnya", A_NEXT))
        session?.let {
            b.setStyle(
                Notification.MediaStyle()
                    .setMediaSession(it.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        }
        val n = b.build()
        if (!fg) {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(1, n)
            }
            fg = true
        } else {
            getSystemService(NotificationManager::class.java).notify(1, n)
        }
    }

    override fun onDestroy() {
        inst = null
        session?.release()
        session = null
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        super.onDestroy()
    }
}
