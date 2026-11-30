package com.amusic.app.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.amusic.app.MainActivity
import com.amusic.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 音乐前台常驻服务
 * 1. 按需升前台：仅在播放期间持有 FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK，暂停时 detach 允许划除通知
 * 2. 协调 MediaSessionManager 与 ArtworkLoader（音频焦点由 WebView Chromium 独占托管，避免同进程双焦点互抢）
 * 3. 监听 ACTION_AUDIO_BECOMING_NOISY 并在跨曲解析期间保持 WakeLock/WifiLock 不断网
 */
typealias MusicControlListener = MediaSessionManager.ControlListener

class MusicService : Service() {

    companion object {
        const val CHANNEL_ID = "amusic_playback_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_PLAY = "com.amusic.app.ACTION_PLAY"
        const val ACTION_PAUSE = "com.amusic.app.ACTION_PAUSE"
        const val ACTION_TOGGLE_PLAY = "com.amusic.app.ACTION_TOGGLE_PLAY"
        const val ACTION_PREV = "com.amusic.app.ACTION_PREV"
        const val ACTION_NEXT = "com.amusic.app.ACTION_NEXT"
        const val ACTION_STOP = "com.amusic.app.ACTION_STOP"

        private const val WAKELOCK_TIMEOUT_MS = 15 * 60 * 1000L
    }

    private val binder = LocalBinder()
    private var controlListener: MusicControlListener? = null

    private lateinit var notificationManager: NotificationManager
    private lateinit var mediaSessionManager: MediaSessionManager
    private lateinit var artworkLoader: ArtworkLoader

    private var currentTitle: String = "Amusic"
    private var currentArtist: String = "Apple Music"
    private var currentAlbum: String = "Amusic"
    private var currentArtworkUrl: String = ""
    private var hasActiveTrack: Boolean = false
    private var isPlaying: Boolean = false
    private var isResolving: Boolean = false
    private var isForegroundStarted: Boolean = false
    private var cachedArtwork: Bitmap? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var noisyReceiverRegistered: Boolean = false

    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())
    private var imageLoadingJob: Job? = null

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isPlaying) {
                controlListener?.onCommandPause()
            }
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): MusicService = this@MusicService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun setControlListener(listener: MusicControlListener?) {
        this.controlListener = listener
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        artworkLoader = ArtworkLoader(this)

        initWakeAndWifiLocks()
        createNotificationChannel()

        mediaSessionManager = MediaSessionManager(this) { controlListener }
        registerNoisyReceiver()
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                becomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyReceiverRegistered = true
        } catch (e: Exception) {
            Log.w("MusicService", "注册耳机拔出监听失败: ${e.message}")
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: Exception) {
        }
        noisyReceiverRegistered = false
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundSafely(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundStarted = true
        } catch (e: Exception) {
            Log.w("MusicService", "启动前台通知失败: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        // 遵守 ForegroundService PendingIntent 5 秒契约：若以前台服务唤醒时未在前台，先行挂载通知
        if (action != null && !isForegroundStarted) {
            startForegroundSafely(buildNotification())
        }

        if (action == ACTION_STOP || (action != null && controlListener == null)) {
            stopPlaybackAndNotification(notifyPause = action == ACTION_STOP)
            return START_NOT_STICKY
        }

        when (action) {
            ACTION_PLAY -> controlListener?.onCommandPlay()
            ACTION_PAUSE -> controlListener?.onCommandPause()
            ACTION_TOGGLE_PLAY -> controlListener?.onCommandTogglePlay()
            ACTION_PREV -> controlListener?.onCommandPrev()
            ACTION_NEXT -> controlListener?.onCommandNext()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        stopPlaybackAndNotification(notifyPause = false)
    }

    fun stopPlaybackAndNotification(notifyPause: Boolean) {
        if (notifyPause) {
            controlListener?.onCommandPause()
        }
        isPlaying = false
        isResolving = false
        releaseLocks()
        mediaSessionManager.updateStopped()
        if (isForegroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForegroundStarted = false
        }
        notificationManager.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    fun updateResolvingState(resolving: Boolean) {
        this.isResolving = resolving
        if (isPlaying || isResolving) {
            acquireLocks()
        } else {
            releaseLocks()
        }
    }

    fun updatePlaybackPosition(positionMs: Long, durationMs: Long) {
        if (!hasActiveTrack) return
        mediaSessionManager.updatePosition(positionMs, durationMs, isPlaying)
    }

    fun updatePlaybackState(playing: Boolean) {
        this.isPlaying = playing

        if (playing || isResolving) {
            acquireLocks()
        } else {
            releaseLocks()
        }

        if (!hasActiveTrack && !playing) {
            mediaSessionManager.updateStopped()
            if (isForegroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                isForegroundStarted = false
            }
            notificationManager.cancel(NOTIFICATION_ID)
            return
        }

        mediaSessionManager.updatePlaybackState(playing)
        val notification = buildNotification()
        if (playing) {
            if (!isForegroundStarted) {
                startForegroundSafely(notification)
            } else {
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
        } else {
            // 暂停时先更新不可常驻通知，再 detach 前台状态以便用户在 Android 13+ 划掉通知
            if (isForegroundStarted) {
                stopForeground(STOP_FOREGROUND_DETACH)
                isForegroundStarted = false
            }
            if (hasActiveTrack) {
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    fun clearTrackMetadata() {
        hasActiveTrack = false
        currentTitle = "Amusic"
        currentArtist = "Apple Music"
        currentAlbum = "Amusic"
        currentArtworkUrl = ""
        cachedArtwork = null
        imageLoadingJob?.cancel()
        updatePlaybackState(false)
    }

    fun updateTrackMetadata(
        title: String,
        artist: String,
        album: String,
        artworkUrl: String,
        durationMs: Long = 0L
    ) {
        hasActiveTrack = true
        this.currentTitle = title.ifEmpty { "Amusic" }
        this.currentArtist = artist.ifEmpty { "Apple Music" }
        this.currentAlbum = album.ifEmpty { "Amusic" }

        if (cachedArtwork != null && artworkUrl == currentArtworkUrl) {
            mediaSessionManager.updateMetadata(currentTitle, currentArtist, currentAlbum, cachedArtwork, durationMs)
            refreshActiveNotification()
            return
        }

        this.currentArtworkUrl = artworkUrl
        this.cachedArtwork = null
        imageLoadingJob?.cancel()
        mediaSessionManager.updateMetadata(currentTitle, currentArtist, currentAlbum, null, durationMs)
        refreshActiveNotification()

        if (artworkUrl.isNotEmpty()) {
            imageLoadingJob = serviceScope.launch {
                val bitmap = artworkLoader.loadArtwork(artworkUrl)
                if (bitmap != null && artworkUrl == currentArtworkUrl) {
                    cachedArtwork = bitmap
                    mediaSessionManager.updateMetadata(currentTitle, currentArtist, currentAlbum, cachedArtwork, durationMs)
                    refreshActiveNotification()
                }
            }
        }
    }

    private fun refreshActiveNotification() {
        if (!hasActiveTrack) return
        val notification = buildNotification()
        if (isPlaying && !isForegroundStarted) {
            startForegroundSafely(notification)
        } else if (isForegroundStarted || isPlaying) {
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun buildServicePendingIntent(requestCode: Int, action: String): PendingIntent {
        val intent = Intent(this, MusicService::class.java).apply { this.action = action }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingOpenApp = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val prevPending = buildServicePendingIntent(1, ACTION_PREV)
        val playPausePending = buildServicePendingIntent(
            2,
            if (isPlaying) ACTION_PAUSE else ACTION_PLAY
        )
        val nextPending = buildServicePendingIntent(3, ACTION_NEXT)
        val stopPending = buildServicePendingIntent(4, ACTION_STOP)

        val playPauseIcon = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        val playPauseTitle = if (isPlaying) "暂停" else "播放"

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(currentTitle)
            .setContentText(currentArtist)
            .setSubText(currentAlbum)
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentIntent(pendingOpenApp)
            .setDeleteIntent(stopPending)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(isPlaying)
            .addAction(R.drawable.ic_prev, "上一曲", prevPending)
            .addAction(playPauseIcon, playPauseTitle, playPausePending)
            .addAction(R.drawable.ic_next, "下一曲", nextPending)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSessionManager.mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )

        if (cachedArtwork != null) {
            builder.setLargeIcon(cachedArtwork)
        }

        return builder.build()
    }

    private fun initWakeAndWifiLocks() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Amusic:PlaybackWakeLock")?.apply {
                setReferenceCounted(false)
            }

            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Amusic:WifiLock")
            } else {
                @Suppress("DEPRECATION")
                wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Amusic:WifiLock")
            }?.apply {
                setReferenceCounted(false)
            }
        } catch (e: Exception) {
            Log.w("MusicService", "初始化 WakeLock / WifiLock 失败: ${e.message}")
        }
    }

    private fun acquireLocks() {
        try {
            wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w("MusicService", "获取 WakeLock / WifiLock 异常: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (e: Exception) {
            Log.w("MusicService", "释放 WakeLock / WifiLock 异常: ${e.message}")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterNoisyReceiver()
        releaseLocks()
        imageLoadingJob?.cancel()
        serviceScope.cancel()
        isForegroundStarted = false
        mediaSessionManager.release()
    }
}
