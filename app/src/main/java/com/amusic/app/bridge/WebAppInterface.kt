package com.amusic.app.bridge

import android.webkit.JavascriptInterface

/**
 * 原生与前端 JS 交互契约
 */
class WebAppInterface(
    private val onTrackChangedCallback: (title: String, artist: String, album: String, artworkUrl: String, durationMs: Long) -> Unit,
    private val onTrackClearedCallback: () -> Unit,
    private val onPlaybackStateChangedCallback: (isPlaying: Boolean) -> Unit,
    private val onResolvingStateChangedCallback: (isResolving: Boolean) -> Unit,
    private val onPositionChangedCallback: (positionMs: Long, durationMs: Long) -> Unit,
    private val onOpenSettingsCallback: () -> Unit,
    private val onResolveSongCallback: (reqId: String, payloadJson: String) -> Unit,
    private val onCancelResolveCallback: (reqId: String) -> Unit,
    private val onGetSourcesRankingCallback: (reqId: String) -> Unit,
    private val onGetStreetVoiceLyricsCallback: (reqId: String, songId: String) -> Unit,
    private val onSaveBase64DownloadCallback: (dataUrl: String, filename: String, mimeType: String) -> Unit
) {

    @JavascriptInterface
    fun onTrackChanged(
        title: String?,
        artist: String?,
        album: String?,
        artworkUrl: String?,
        durationMs: Long
    ) {
        onTrackChangedCallback(
            title ?: "未知曲目",
            artist ?: "未知歌手",
            album ?: "Amusic",
            artworkUrl ?: "",
            durationMs.coerceAtLeast(0L)
        )
    }

    @JavascriptInterface
    fun onTrackCleared() {
        onTrackClearedCallback()
    }

    @JavascriptInterface
    fun onPlaybackStateChanged(isPlaying: Boolean) {
        onPlaybackStateChangedCallback(isPlaying)
    }

    @JavascriptInterface
    fun onResolvingStateChanged(isResolving: Boolean) {
        onResolvingStateChangedCallback(isResolving)
    }

    @JavascriptInterface
    fun onPositionChanged(positionMs: Long, durationMs: Long) {
        onPositionChangedCallback(positionMs.coerceAtLeast(0L), durationMs.coerceAtLeast(0L))
    }

    @JavascriptInterface
    fun openServerSettings() {
        onOpenSettingsCallback()
    }

    @JavascriptInterface
    fun resolveSong(reqId: String?, payloadJson: String?) {
        if (!reqId.isNullOrBlank() && !payloadJson.isNullOrBlank()) {
            onResolveSongCallback(reqId, payloadJson)
        }
    }

    @JavascriptInterface
    fun cancelResolve(reqId: String?) {
        if (!reqId.isNullOrBlank()) {
            onCancelResolveCallback(reqId)
        }
    }

    @JavascriptInterface
    fun getSourcesRanking(reqId: String?) {
        if (!reqId.isNullOrBlank()) {
            onGetSourcesRankingCallback(reqId)
        }
    }

    @JavascriptInterface
    fun getStreetVoiceLyrics(reqId: String?, songId: String?) {
        if (!reqId.isNullOrBlank() && !songId.isNullOrBlank()) {
            onGetStreetVoiceLyricsCallback(reqId, songId)
        }
    }

    @JavascriptInterface
    fun saveBase64Download(dataUrl: String?, filename: String?, mimeType: String?) {
        if (!dataUrl.isNullOrBlank()) {
            onSaveBase64DownloadCallback(
                dataUrl,
                filename?.ifBlank { "amusic_download" } ?: "amusic_download",
                mimeType ?: "application/octet-stream"
            )
        }
    }

    @JavascriptInterface
    fun log(message: String?) {
        android.util.Log.d("AmusicWeb", message ?: "")
    }
}
