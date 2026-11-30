package com.amusic.app.media

import android.content.Context
import android.graphics.Bitmap
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat

/**
 * 封装 MediaSessionCompat 契约，桥接系统锁屏、通知栏及外设（蓝牙耳机/线控）媒体按键事件
 * 按需激活：未加载曲目或已停止时不主动抢占其他音乐 App 的蓝牙/线控按键焦点
 */
class MediaSessionManager(
    context: Context,
    private val controlListenerProvider: () -> ControlListener?
) {
    interface ControlListener {
        fun onCommandPlay()
        fun onCommandPause()
        fun onCommandTogglePlay()
        fun onCommandPrev()
        fun onCommandNext()
        fun onCommandStop()
        fun onCommandSeekTo(positionMs: Long)
    }

    private var currentDurationMs: Long = 0L
    private var currentPositionMs: Long = PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN

    val mediaSession: MediaSessionCompat = MediaSessionCompat(context, "AmusicMediaSession").apply {
        setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() {
                controlListenerProvider()?.onCommandPlay()
            }

            override fun onPause() {
                controlListenerProvider()?.onCommandPause()
            }

            override fun onSkipToNext() {
                controlListenerProvider()?.onCommandNext()
            }

            override fun onSkipToPrevious() {
                controlListenerProvider()?.onCommandPrev()
            }

            override fun onStop() {
                controlListenerProvider()?.onCommandStop()
            }

            override fun onSeekTo(pos: Long) {
                controlListenerProvider()?.onCommandSeekTo(pos)
            }
        })
        isActive = false
    }

    fun updatePlaybackState(isPlaying: Boolean, positionMs: Long = currentPositionMs) {
        if (positionMs >= 0L) {
            currentPositionMs = positionMs
        }
        val state = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        var actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP
        if (currentDurationMs > 0L) {
            actions = actions or PlaybackStateCompat.ACTION_SEEK_TO
        }

        val playbackState = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(state, currentPositionMs, if (isPlaying) 1.0f else 0.0f)
            .build()

        mediaSession.setPlaybackState(playbackState)
        if (isPlaying && !mediaSession.isActive) {
            mediaSession.isActive = true
        }
    }

    fun updatePosition(positionMs: Long, durationMs: Long, isPlaying: Boolean) {
        if (durationMs > 0L) {
            currentDurationMs = durationMs
        }
        if (positionMs >= 0L) {
            currentPositionMs = positionMs
        }
        updatePlaybackState(isPlaying, currentPositionMs)
    }

    fun updateMetadata(
        title: String,
        artist: String,
        album: String,
        artwork: Bitmap?,
        durationMs: Long = currentDurationMs
    ) {
        if (durationMs > 0L) {
            currentDurationMs = durationMs
        }
        val metadataBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title.ifEmpty { "Amusic" })
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist.ifEmpty { "Apple Music" })
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album.ifEmpty { "Amusic" })

        if (currentDurationMs > 0L) {
            metadataBuilder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, currentDurationMs)
        }
        if (artwork != null) {
            // 仅写入 ALBUM_ART 避免同一 Bitmap 在 Bundle 内翻倍占用 Binder 缓冲区
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork)
        }

        mediaSession.setMetadata(metadataBuilder.build())
        if (!mediaSession.isActive) {
            mediaSession.isActive = true
        }
    }

    fun updateStopped() {
        currentDurationMs = 0L
        currentPositionMs = PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PLAY_PAUSE)
            .setState(PlaybackStateCompat.STATE_STOPPED, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 0.0f)
            .build()
        mediaSession.setPlaybackState(playbackState)
        mediaSession.isActive = false
    }

    fun release() {
        mediaSession.isActive = false
        mediaSession.release()
    }
}
