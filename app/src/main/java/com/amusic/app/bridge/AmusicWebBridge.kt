package com.amusic.app.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.util.Log
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.amusic.app.resolver.HttpClients
import org.json.JSONObject
import java.net.URI

/**
 * WebView 容器桥接管理
 * 负责安全 Origin 白名单隔离、Document-Start JS 注入、状态/进度同步、文件上传下载与外设播控派发
 */
class AmusicWebBridge(
    private val webView: WebView,
    private val callbacks: BridgeCallbacks
) {

    interface BridgeCallbacks {
        fun onProgressChanged(progress: Int)
        fun onPageStarted()
        fun onPageFinished()
        fun onReceivedError(description: String)
        fun onRenderProcessGone()
        fun onSslErrorConfirm(url: String, handler: SslErrorHandler?)
        fun onShowFileChooser(
            filePathCallback: ValueCallback<Array<Uri>>,
            acceptTypes: Array<String>
        ): Boolean
        fun onDownloadRequested(
            url: String,
            userAgent: String,
            contentDisposition: String,
            mimeType: String
        )
        fun onSaveBase64Download(dataUrl: String, filename: String, mimeType: String)
        fun onTrackChanged(
            title: String,
            artist: String,
            album: String,
            artworkUrl: String,
            durationMs: Long
        )
        fun onTrackCleared()
        fun onPlaybackStateChanged(isPlaying: Boolean)
        fun onResolvingStateChanged(isResolving: Boolean)
        fun onPositionChanged(positionMs: Long, durationMs: Long)
        fun onOpenSettings()
        fun onResolveSong(reqId: String, payloadJson: String)
        fun onCancelResolve(reqId: String)
        fun onGetSourcesRanking(reqId: String)
        fun onGetStreetVoiceLyrics(reqId: String, songId: String)
    }

    private val appContext: Context = webView.context.applicationContext

    @Volatile
    private var allowedOrigin: String? = null

    @Volatile
    private var allowedHost: String? = null

    @Volatile
    private var allowedScheme: String? = null

    @Volatile
    private var allowedPort: Int = -1

    @Volatile
    private var currentMainOrigin: String? = null

    private var docStartScriptHandler: ScriptHandler? = null

    init {
        setupWebView()
    }

    private fun normalizePort(scheme: String, port: Int): Int {
        return when {
            scheme == "http" && port == 80 -> -1
            scheme == "https" && port == 443 -> -1
            else -> port
        }
    }

    fun setAllowedServerUrl(serverUrl: String) {
        try {
            val uri = URI(serverUrl.trim())
            val scheme = uri.scheme?.lowercase() ?: return
            val host = uri.host?.lowercase() ?: return
            val port = normalizePort(scheme, uri.port)
            val origin = if (port > 0) "$scheme://$host:$port" else "$scheme://$host"

            allowedScheme = scheme
            allowedHost = host
            allowedPort = port
            allowedOrigin = origin
            currentMainOrigin = origin

            registerDocumentStartScript(origin)
        } catch (e: Exception) {
            Log.w("AmusicWebBridge", "解析服务器 Origin 失败: ${e.message}")
        }
    }

    private fun registerDocumentStartScript(origin: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        try {
            docStartScriptHandler?.remove()
            val rules = mutableSetOf(origin)
            // 若默认配置为 http 且无自定义端口，兼容服务端自动跳转 https 同域升级
            if (allowedScheme == "http" && allowedPort <= 0 && !allowedHost.isNullOrBlank()) {
                rules.add("https://$allowedHost")
            }
            docStartScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                webView,
                buildBridgeJs(),
                rules
            )
        } catch (e: Exception) {
            Log.w("AmusicWebBridge", "注册 DocumentStartScript 失败: ${e.message}")
        }
    }

    internal fun isAllowedPageUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase() ?: return false
            val port = normalizePort(scheme, uri.port)
            val targetHost = allowedHost ?: return false
            if (host != targetHost) return false
            if (scheme == allowedScheme && port == allowedPort) return true
            // 仅允许同一主机的 http -> https 升级
            allowedScheme == "http" && allowedPort <= 0 && scheme == "https" && port <= 0
        } catch (_: Exception) {
            false
        }
    }

    private fun extractOrigin(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            val port = normalizePort(scheme, uri.port)
            if (port > 0) "$scheme://$host:$port" else "$scheme://$host"
        } catch (_: Exception) {
            null
        }
    }

    private fun isBridgeContextTrusted(): Boolean {
        val current = currentMainOrigin ?: return false
        val hostOk = allowedHost != null && try {
            URI(current).host?.lowercase() == allowedHost
        } catch (_: Exception) {
            false
        }
        return hostOk
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.textZoom = 100
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, false)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            settings.forceDark = WebSettings.FORCE_DARK_OFF
        }
        settings.allowFileAccess = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        val versionName = getAppVersionName()
        val defaultUserAgent = settings.userAgentString
        settings.userAgentString = "$defaultUserAgent AmusicAndroidApp/$versionName"

        webView.addJavascriptInterface(
            WebAppInterface(
                onTrackChangedCallback = { t, a, al, art, dur ->
                    if (isBridgeContextTrusted()) callbacks.onTrackChanged(t, a, al, art, dur)
                },
                onTrackClearedCallback = {
                    if (isBridgeContextTrusted()) callbacks.onTrackCleared()
                },
                onPlaybackStateChangedCallback = { playing ->
                    if (isBridgeContextTrusted()) callbacks.onPlaybackStateChanged(playing)
                },
                onResolvingStateChangedCallback = { resolving ->
                    if (isBridgeContextTrusted()) callbacks.onResolvingStateChanged(resolving)
                },
                onPositionChangedCallback = { pos, dur ->
                    if (isBridgeContextTrusted()) callbacks.onPositionChanged(pos, dur)
                },
                onOpenSettingsCallback = {
                    if (isBridgeContextTrusted()) callbacks.onOpenSettings()
                },
                onResolveSongCallback = { reqId, payload ->
                    if (isBridgeContextTrusted()) callbacks.onResolveSong(reqId, payload)
                },
                onCancelResolveCallback = { reqId ->
                    if (isBridgeContextTrusted()) callbacks.onCancelResolve(reqId)
                },
                onGetSourcesRankingCallback = { reqId ->
                    if (isBridgeContextTrusted()) callbacks.onGetSourcesRanking(reqId)
                },
                onGetStreetVoiceLyricsCallback = { reqId, songId ->
                    if (isBridgeContextTrusted()) callbacks.onGetStreetVoiceLyrics(reqId, songId)
                },
                onSaveBase64DownloadCallback = { dataUrl, filename, mime ->
                    if (isBridgeContextTrusted()) callbacks.onSaveBase64Download(dataUrl, filename, mime)
                }
            ),
            "AmusicNative"
        )

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (!url.isNullOrBlank() && !url.startsWith("blob:")) {
                callbacks.onDownloadRequested(url, userAgent ?: "", contentDisposition ?: "", mimeType ?: "application/octet-stream")
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                callbacks.onProgressChanged(newProgress)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) return false
                val acceptTypes = fileChooserParams?.acceptTypes ?: arrayOf("application/json")
                return callbacks.onShowFileChooser(filePathCallback, acceptTypes)
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (request.isForMainFrame) {
                    if (isAllowedPageUrl(url)) {
                        currentMainOrigin = extractOrigin(url)
                        return false
                    }
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        try {
                            val extIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            appContext.startActivity(extIntent)
                        } catch (_: Exception) {
                        }
                    }
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val lastSegment = request?.url?.lastPathSegment
                if (lastSegment == "hls.min.js" || lastSegment == "hls.js") {
                    try {
                        val input = appContext.assets.open("hls.min.js")
                        val response = WebResourceResponse("application/javascript", "UTF-8", input)
                        response.responseHeaders = mapOf(
                            "Access-Control-Allow-Origin" to "*",
                            "Cache-Control" to "public, max-age=31536000"
                        )
                        Log.i("AmusicNative", "✓ 端侧 0ms 本地拦截命中 hls.min.js")
                        return response
                    } catch (e: Exception) {
                        Log.w("AmusicNative", "从本地 assets 加载 hls.min.js 失败", e)
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (isAllowedPageUrl(url)) {
                    currentMainOrigin = extractOrigin(url)
                }
                callbacks.onPageStarted()
                if (isAllowedPageUrl(url) && !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    injectNativeBridge(view)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (isAllowedPageUrl(url)) {
                    currentMainOrigin = extractOrigin(url)
                    injectNativeBridge(view)
                }
                CookieManager.getInstance().flush()
                callbacks.onPageFinished()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    callbacks.onReceivedError(error?.description?.toString() ?: "网络连接异常")
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                val status = errorResponse?.statusCode ?: 0
                if (request?.isForMainFrame == true && status >= 400) {
                    callbacks.onReceivedError("服务器响应异常 (HTTP $status)")
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                val url = error?.url ?: ""
                if (isExactConfiguredLanOrLocalHost(url)) {
                    callbacks.onSslErrorConfirm(url, handler)
                } else {
                    handler?.cancel()
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                callbacks.onRenderProcessGone()
                return true
            }
        }
    }

    private fun getAppVersionName(): String {
        return try {
            @Suppress("DEPRECATION")
            val pInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            pInfo.versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
    }

    internal fun isExactConfiguredLanOrLocalHost(url: String): Boolean {
        if (!isAllowedPageUrl(url)) return false
        return isStrictLocalOrPrivateHost(url)
    }

    companion object {
        internal fun isStrictLocalOrPrivateHost(url: String): Boolean {
            if (url.isBlank()) return false
            return try {
                val host = URI(url).host?.trim()?.lowercase() ?: return false
                HttpClients.isExactPrivateOrLocalIpLiteral(host)
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun buildBridgeJs(): String {
        return """
            (function() {
                if (!window.__amusic_bridge_injected) {
                    window.__amusic_bridge_injected = true;
                    window.__amusic_sv_lyrics_cache = window.__amusic_sv_lyrics_cache || {};

                    function reportAudioError(audio) {
                        try {
                            var err = audio ? audio.error : null;
                            var errCode = err ? err.code : 'unknown';
                            var errMsg = err ? (err.message || '') : '';
                            var src = (audio && (audio.currentSrc || audio.src)) || '';
                            var codeMap = {
                                1: 'MEDIA_ERR_ABORTED',
                                2: 'MEDIA_ERR_NETWORK',
                                3: 'MEDIA_ERR_DECODE',
                                4: 'MEDIA_ERR_SRC_NOT_SUPPORTED'
                            };
                            var codeLabel = codeMap[errCode] ? (' (' + codeMap[errCode] + ')') : '';
                            var logMsg = "[AudioError] 播放失败: code=" + errCode + codeLabel + ", message=" + errMsg + ", src=" + src;
                            if (window.AmusicNative && typeof window.AmusicNative.log === 'function') {
                                window.AmusicNative.log(logMsg);
                            } else {
                                console.error(logMsg);
                            }
                        } catch(ex) {}
                    }

                    document.addEventListener('error', function(e) {
                        var target = e.target;
                        if (target) {
                            if (target.tagName && target.tagName.toLowerCase() === 'audio') {
                                reportAudioError(target);
                            } else if (target.tagName && target.tagName.toLowerCase() === 'source' && target.parentElement && target.parentElement.tagName.toLowerCase() === 'audio') {
                                reportAudioError(target.parentElement);
                            }
                        }
                    }, true);

                    // 1. 幂等原生控制指令派发
                    window.__amusic_dispatch = function(action, arg) {
                        try {
                            if (window.player) {
                                if (action === 'togglePlay') {
                                    window.player.togglePlay();
                                } else if (action === 'play') {
                                    if (window.player.audio && window.player.audio.paused) {
                                        window.player.togglePlay();
                                    }
                                } else if (action === 'pause') {
                                    if (window.player.audio && !window.player.audio.paused) {
                                        window.player.togglePlay();
                                    }
                                } else if (action === 'next') {
                                    window.player.next();
                                } else if (action === 'prev') {
                                    window.player.prev();
                                } else if (action === 'seekTo' && typeof arg === 'number' && window.player.audio) {
                                    var targetSec = Math.max(0, arg / 1000);
                                    if (!isNaN(window.player.audio.duration) && isFinite(window.player.audio.duration)) {
                                        targetSec = Math.min(targetSec, window.player.audio.duration);
                                    }
                                    window.player.audio.currentTime = targetSec;
                                    syncPosition(true);
                                }
                                return;
                            }

                            if (action === 'togglePlay' || action === 'play' || action === 'pause') {
                                var playBtn = document.querySelector('#btnPlayPause');
                                if (playBtn) playBtn.click();
                            }
                        } catch(e) {
                            console.error("[AmusicNative] dispatch error:", e);
                        }
                    };

                    // 2. 返回键联动 SPA 弹层/抽屉关闭
                    window.__amusic_handle_back = function() {
                        try {
                            var ctxMenu = document.querySelector('#trackContextMenu.open, .context-menu.open');
                            if (ctxMenu) {
                                if (window.ContextMenu && typeof window.ContextMenu.hide === 'function') {
                                    window.ContextMenu.hide();
                                } else {
                                    ctxMenu.classList.remove('open');
                                }
                                return true;
                            }

                            var modals = document.querySelectorAll('.modal-overlay.open:not(#authGateOverlay)');
                            if (modals && modals.length > 0) {
                                var lastModal = modals[modals.length - 1];
                                var closeBtn = lastModal.querySelector('.modal-close-btn');
                                if (closeBtn) closeBtn.click();
                                else lastModal.classList.remove('open');
                                return true;
                            }

                            var lyricDock = document.getElementById('lyricDock');
                            if (lyricDock && (lyricDock.classList.contains('fullscreen') || lyricDock.classList.contains('expanded'))) {
                                if (window.Shell && typeof window.Shell.collapseLyricDock === 'function') {
                                    window.Shell.collapseLyricDock();
                                } else {
                                    lyricDock.classList.remove('fullscreen', 'expanded');
                                }
                                return true;
                            }

                            var queueOrSource = document.querySelector('#queueDrawer.open, #sourceDrawer.open');
                            if (queueOrSource) {
                                if (window.Shell && typeof window.Shell.closeAllDrawers === 'function') {
                                    window.Shell.closeAllDrawers();
                                } else {
                                    queueOrSource.classList.remove('open');
                                }
                                return true;
                            }

                            var listPanel = document.getElementById('listPanel');
                            if (listPanel && listPanel.classList.contains('open')) {
                                if (window.LeftPanel && typeof window.LeftPanel.closeDrawer === 'function') {
                                    window.LeftPanel.closeDrawer();
                                } else {
                                    listPanel.classList.remove('open');
                                }
                                return true;
                            }

                            var clearBtn = document.getElementById('clearBtn');
                            if (clearBtn && clearBtn.style.display !== 'none') {
                                if (window.Shell && typeof window.Shell.clearSearch === 'function') {
                                    window.Shell.clearSearch();
                                    return true;
                                }
                            }
                        } catch(e) {}
                        return false;
                    };

                    // 3. 歌曲元数据、播放/解析状态与进度同步（事件驱动，无定时轮询）
                    function getCurrentSong() {
                        if (!window.player) return null;
                        if (window.player.playlist && window.player.currentIndex >= 0 && window.player.currentIndex < window.player.playlist.length) {
                            return window.player.playlist[window.player.currentIndex];
                        }
                        return null;
                    }

                    var lastSentKey = "";
                    var lastSentState = null;
                    var lastSentResolving = null;
                    var lastPosSyncTs = 0;

                    function syncPosition(force) {
                        try {
                            if (!window.AmusicNative || typeof window.AmusicNative.onPositionChanged !== 'function') return;
                            var now = Date.now();
                            if (!force && (now - lastPosSyncTs) < 1000) return;
                            var audio = window.player && window.player.audio;
                            if (!audio) return;
                            var posMs = Math.max(0, Math.round((audio.currentTime || 0) * 1000));
                            var s = getCurrentSong();
                            var durSec = (audio.duration && isFinite(audio.duration) && audio.duration > 0)
                                ? audio.duration
                                : (s ? (s.duration || (s.durationMillis ? s.durationMillis / 1000 : 0)) : 0);
                            var durMs = Math.max(0, Math.round(durSec * 1000));
                            lastPosSyncTs = now;
                            window.AmusicNative.onPositionChanged(posMs, durMs);
                        } catch(e) {}
                    }

                    function syncState() {
                        try {
                            if (!window.AmusicNative) return;
                            var s = getCurrentSong();
                            if (s) {
                                var title = s.title || s.name || "未知曲目";
                                var artist = s.artist || "Apple Music";
                                var album = s.album || "Amusic";
                                var artwork = s.artwork || s.cover || s.picUrl || "";
                                var durMs = Math.max(0, Math.round((s.durationMillis || (s.duration ? s.duration * 1000 : 0)) || 0));
                                var songKey = title + "|" + artist + "|" + album + "|" + artwork + "|" + durMs;
                                if (songKey !== lastSentKey) {
                                    lastSentKey = songKey;
                                    window.AmusicNative.onTrackChanged(title, artist, album, artwork, durMs);
                                }
                            } else if (lastSentKey !== "") {
                                lastSentKey = "";
                                lastSentState = false;
                                if (typeof window.AmusicNative.onTrackCleared === 'function') {
                                    window.AmusicNative.onTrackCleared();
                                }
                            }

                            var resolving = !!(window.player && window.player.isResolving);
                            if (resolving !== lastSentResolving && typeof window.AmusicNative.onResolvingStateChanged === 'function') {
                                lastSentResolving = resolving;
                                window.AmusicNative.onResolvingStateChanged(resolving);
                            }

                            var audio = window.player && window.player.audio;
                            var audioSrc = (audio && (audio.currentSrc || audio.src)) || "";
                            if (audioSrc.indexOf("data:audio/wav") === 0) {
                                return;
                            }

                            var isPlaying = !!(audio && !audio.paused && !audio.ended && audioSrc);
                            if (isPlaying !== lastSentState) {
                                lastSentState = isPlaying;
                                window.AmusicNative.onPlaybackStateChanged(isPlaying);
                                syncPosition(true);
                            }

                            if (audio && !audio.__amusic_error_hooked) {
                                audio.__amusic_error_hooked = true;
                                audio.addEventListener('error', function() {
                                    reportAudioError(this);
                                });
                            }
                        } catch(e) {
                            console.error("[AmusicNative] sync error:", e);
                        }
                    }

                    window.__amusic_sync_state = syncState;
                    window.__amusic_sync_position = syncPosition;

                    ['play', 'playing', 'pause', 'ended', 'loadedmetadata', 'durationchange', 'seeked'].forEach(function(evtName) {
                        document.addEventListener(evtName, function() {
                            syncState();
                            if (evtName === 'seeked' || evtName === 'loadedmetadata' || evtName === 'durationchange') {
                                syncPosition(true);
                            }
                        }, true);
                    });

                    // 4. 拦截 blob: 下载链接（适配歌曲下载、ZIP 打包下载与备份 JSON 导出）
                    if (!window.__amusic_blob_dl_hooked) {
                        window.__amusic_blob_dl_hooked = true;
                        var _origAnchorClick = HTMLAnchorElement.prototype.click;
                        HTMLAnchorElement.prototype.click = function() {
                            try {
                                var href = this.getAttribute('href') || this.href || '';
                                if (href.indexOf('blob:') === 0 && window.AmusicNative && typeof window.AmusicNative.saveBase64Download === 'function') {
                                    var filename = this.download || 'amusic_export';
                                    fetch(href).then(function(r) { return r.blob(); }).then(function(blob) {
                                        var fr = new FileReader();
                                        fr.onload = function() {
                                            if (typeof fr.result === 'string') {
                                                window.AmusicNative.saveBase64Download(fr.result, filename, blob.type || 'application/octet-stream');
                                            }
                                        };
                                        fr.readAsDataURL(blob);
                                    }).catch(function(err) {
                                        console.warn("[AmusicNative] blob download bridge error:", err);
                                    });
                                    return;
                                }
                            } catch(e) {}
                            return _origAnchorClick.apply(this, arguments);
                        };
                    }

                    // 5. 拦截 fetch 请求
                    if (!window.__amusic_fetch_hooked) {
                        window.__amusic_fetch_hooked = true;
                        var _origFetch = window.fetch;
                        window.fetch = async function(input, init) {
                            var url = typeof input === 'string' ? input : (input && input.url ? input.url : '');
                            var signal = init && init.signal;
                            if (signal && signal.aborted) {
                                var abortErr = new Error("The user aborted a request.");
                                abortErr.name = "AbortError";
                                throw abortErr;
                            }

                            var isAuthed = (!window.AuthManager || typeof window.AuthManager.isAuthenticated !== 'function' || window.AuthManager.isAuthenticated());

                            // 解包 127.0.0.1 本地代理 URL，防止前端降级 /api/stream_proxy 时触发后端 SSRF 403
                            if (url.indexOf('/api/stream_proxy') !== -1) {
                                try {
                                    var qPart = url.split('?')[1] || '';
                                    var uMatch = qPart.match(/(?:^|&)url=([^&]+)/);
                                    if (uMatch) {
                                        var innerUrl = decodeURIComponent(uMatch[1]);
                                        if (innerUrl.indexOf('http://127.0.0.1:') === 0 && innerUrl.indexOf('/stream?') !== -1) {
                                            var innerQ = innerUrl.split('?')[1] || '';
                                            var realMatch = innerQ.match(/(?:^|&)url=([^&]+)/);
                                            if (realMatch) {
                                                url = '/api/stream_proxy?url=' + realMatch[1];
                                                if (typeof input === 'string') input = url;
                                            }
                                        }
                                    }
                                } catch(_) {}
                            }

                            // A. 拦截 /api/resolve: 端侧极速直连与街声双线竞速（自愈 force_refresh 直接放行云端）
                            if (isAuthed && url.indexOf('/api/resolve') !== -1 && init && init.method === 'POST') {
                                try {
                                    var payloadStr = typeof init.body === 'string' ? init.body : JSON.stringify(init.body || {});
                                    var parsedReq = {};
                                    try { parsedReq = JSON.parse(payloadStr); } catch(_) {}

                                    if (!parsedReq.force_refresh && window.AmusicNative && typeof window.AmusicNative.resolveSong === 'function') {
                                        var reqSongId = String(parsedReq.id || parsedReq.songId || parsedReq.song_id || parsedReq.mid || '');

                                        var localRes = await new Promise(function(resolve, reject) {
                                            var reqId = 'req_' + Date.now() + '_' + Math.random().toString(36).slice(2);
                                            window.__amusic_resolve_callbacks = window.__amusic_resolve_callbacks || {};

                                            var timerId = setTimeout(function() {
                                                if (window.__amusic_resolve_callbacks[reqId]) {
                                                    delete window.__amusic_resolve_callbacks[reqId];
                                                    if (window.AmusicNative && typeof window.AmusicNative.cancelResolve === 'function') {
                                                        window.AmusicNative.cancelResolve(reqId);
                                                    }
                                                    resolve(null);
                                                }
                                            }, 5500);

                                            window.__amusic_resolve_callbacks[reqId] = function(val) {
                                                clearTimeout(timerId);
                                                resolve(val);
                                            };

                                            if (signal) {
                                                signal.addEventListener('abort', function() {
                                                    clearTimeout(timerId);
                                                    if (window.__amusic_resolve_callbacks[reqId]) {
                                                        delete window.__amusic_resolve_callbacks[reqId];
                                                    }
                                                    if (window.AmusicNative && typeof window.AmusicNative.cancelResolve === 'function') {
                                                        window.AmusicNative.cancelResolve(reqId);
                                                    }
                                                    var err = new Error("The user aborted a request.");
                                                    err.name = "AbortError";
                                                    reject(err);
                                                }, { once: true });
                                            }

                                            window.AmusicNative.resolveSong(reqId, payloadStr);
                                        });

                                        if (localRes && localRes.success && localRes.url) {
                                            if (reqSongId && Array.isArray(localRes.lyrics) && localRes.lyrics.length > 0) {
                                                window.__amusic_sv_lyrics_cache[reqSongId] = localRes.lyrics;
                                            }
                                            return new Response(JSON.stringify(localRes), {
                                                status: 200,
                                                headers: { 'Content-Type': 'application/json' }
                                            });
                                        }
                                    }
                                } catch(e) {
                                    if (e && e.name === 'AbortError') throw e;
                                    console.warn("[AmusicNative] 端侧寻链异常，回退云端:", e);
                                }
                            }

                            // B. 拦截 /api/lyric: 街声歌词
                            if (isAuthed && url.indexOf('/api/lyric') !== -1 && (url.indexOf('platform=streetvoice') !== -1 || url.indexOf('platform=sv') !== -1)) {
                                try {
                                    var queryStr = url.split('?')[1] || '';
                                    var match = queryStr.match(/(?:^|&)(?:id|songId|song_id)=([^&]+)/);
                                    var sid = match ? decodeURIComponent(match[1]) : null;
                                    if (sid) {
                                        if (window.__amusic_sv_lyrics_cache[sid]) {
                                            return new Response(JSON.stringify(window.__amusic_sv_lyrics_cache[sid]), {
                                                status: 200,
                                                headers: { 'Content-Type': 'application/json' }
                                            });
                                        }
                                        if (window.AmusicNative && typeof window.AmusicNative.getStreetVoiceLyrics === 'function') {
                                            var lrcRes = await new Promise(function(resolve) {
                                                var reqId = 'lrc_' + Date.now() + '_' + Math.random().toString(36).slice(2);
                                                window.__amusic_lrc_callbacks = window.__amusic_lrc_callbacks || {};
                                                var timerId = setTimeout(function() {
                                                    if (window.__amusic_lrc_callbacks[reqId]) {
                                                        delete window.__amusic_lrc_callbacks[reqId];
                                                        resolve(null);
                                                    }
                                                }, 4500);
                                                window.__amusic_lrc_callbacks[reqId] = function(val) {
                                                    clearTimeout(timerId);
                                                    resolve(val);
                                                };
                                                window.AmusicNative.getStreetVoiceLyrics(reqId, sid);
                                            });
                                            if (lrcRes && Array.isArray(lrcRes)) {
                                                if (lrcRes.length > 0) {
                                                    window.__amusic_sv_lyrics_cache[sid] = lrcRes;
                                                }
                                                return new Response(JSON.stringify(lrcRes), {
                                                    status: 200,
                                                    headers: { 'Content-Type': 'application/json' }
                                                });
                                            }
                                        }
                                    }
                                } catch(e) {
                                    console.warn("[AmusicNative] 端侧街声歌词异常，回退云端:", e);
                                }
                            }

                            // C. 拦截 /api/sources: 手机端实测延迟清单
                            if (isAuthed && url.indexOf('/api/sources') !== -1 && (!init || !init.method || init.method === 'GET')) {
                                try {
                                    if (window.AmusicNative && typeof window.AmusicNative.getSourcesRanking === 'function') {
                                        var localRanking = await new Promise(function(resolve) {
                                            var reqId = 'rank_' + Date.now() + '_' + Math.random().toString(36).slice(2);
                                            window.__amusic_rank_callbacks = window.__amusic_rank_callbacks || {};
                                            var timerId = setTimeout(function() {
                                                if (window.__amusic_rank_callbacks[reqId]) {
                                                    delete window.__amusic_rank_callbacks[reqId];
                                                    resolve(null);
                                                }
                                            }, 5500);
                                            window.__amusic_rank_callbacks[reqId] = function(val) {
                                                clearTimeout(timerId);
                                                resolve(val);
                                            };
                                            window.AmusicNative.getSourcesRanking(reqId);
                                        });

                                        if (localRanking && localRanking.sources) {
                                            return new Response(JSON.stringify(localRanking), {
                                                status: 200,
                                                headers: { 'Content-Type': 'application/json' }
                                            });
                                        }
                                    }
                                } catch(e) {
                                    console.warn("[AmusicNative] 获取端侧音源测速异常，回退云端:", e);
                                }
                            }

                            return _origFetch.apply(this, arguments);
                        };
                    }
                }

                // 6. 绑定 window.player 事件与注入「切换服务器」入口
                if (window.player && typeof window.player.on === 'function' && !window.player.__amusic_hooks_attached) {
                    window.player.__amusic_hooks_attached = true;
                    window.player.on('trackChange', function() {
                        window.__amusic_sync_state && window.__amusic_sync_state();
                    });
                    window.player.on('stateChange', function() {
                        window.__amusic_sync_state && window.__amusic_sync_state();
                    });
                    window.player.on('playlistChange', function() {
                        window.__amusic_sync_state && window.__amusic_sync_state();
                    });
                    window.player.on('timeUpdate', function() {
                        window.__amusic_sync_position && window.__amusic_sync_position(false);
                    });
                }

                // 在登录面板和用户下拉菜单注入「切换服务器」入口，确保任意状态均可触达 ServerConfigDialog
                if (window.AmusicNative && typeof window.AmusicNative.openServerSettings === 'function') {
                    var userMenu = document.getElementById('userDropdownMenu');
                    if (userMenu && !document.getElementById('btnNativeSwitchServer')) {
                        var item = document.createElement('button');
                        item.type = 'button';
                        item.id = 'btnNativeSwitchServer';
                        item.className = 'user-dropdown-item';
                        item.setAttribute('role', 'menuitem');
                        item.textContent = '🌐 切换服务器';
                        item.onclick = function() {
                            window.AmusicNative.openServerSettings();
                        };
                        var logoutBtn = document.getElementById('btnLogout');
                        if (logoutBtn && logoutBtn.parentNode === userMenu) {
                            userMenu.insertBefore(item, logoutBtn);
                        } else {
                            userMenu.appendChild(item);
                        }
                    }
                    var authForm = document.getElementById('authFormWrap');
                    if (authForm && !document.getElementById('btnAuthSwitchServer')) {
                        var srvBtn = document.createElement('button');
                        srvBtn.type = 'button';
                        srvBtn.id = 'btnAuthSwitchServer';
                        srvBtn.className = 'btn btn-sm btn-outline';
                        srvBtn.style.cssText = 'width:100%;margin-top:8px;';
                        srvBtn.textContent = '🌐 切换服务器地址';
                        srvBtn.onclick = function() {
                            window.AmusicNative.openServerSettings();
                        };
                        authForm.appendChild(srvBtn);
                    }
                }

                window.__amusic_sync_state && window.__amusic_sync_state();
            })();
        """.trimIndent()
    }

    private fun injectNativeBridge(view: WebView?) {
        view?.evaluateJavascript(buildBridgeJs(), null)
    }

    private fun dispatchCallback(mapName: String, reqId: String, resultJson: String?) {
        val payload = resultJson ?: "null"
        val quotedId = JSONObject.quote(reqId)
        val js = "(function(){ var m = window['$mapName']; if(m && m[$quotedId]) { m[$quotedId]($payload); delete m[$quotedId]; } })();"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun sendResolveResult(reqId: String, resultJson: String?) {
        dispatchCallback("__amusic_resolve_callbacks", reqId, resultJson)
    }

    fun sendRankingResult(reqId: String, resultJson: String?) {
        dispatchCallback("__amusic_rank_callbacks", reqId, resultJson)
    }

    fun sendLyricResult(reqId: String, resultJson: String?) {
        dispatchCallback("__amusic_lrc_callbacks", reqId, resultJson)
    }

    fun dispatchAction(action: String, arg: Long? = null) {
        val argJs = arg?.toString() ?: "undefined"
        webView.post {
            webView.evaluateJavascript("window.__amusic_dispatch && window.__amusic_dispatch('$action', $argJs);", null)
        }
    }

    fun handleSpaBack(onResult: (Boolean) -> Unit) {
        webView.post {
            webView.evaluateJavascript("window.__amusic_handle_back ? window.__amusic_handle_back() : false") { value ->
                onResult(value == "true")
            }
        }
    }

    fun loadUrl(url: String) {
        setAllowedServerUrl(url)
        webView.post {
            webView.loadUrl(url)
        }
    }

    fun reload() {
        webView.post {
            webView.reload()
        }
    }

    fun clearHistory() {
        webView.post {
            webView.clearHistory()
        }
    }

    fun currentUrl(): String? = webView.url

    fun canGoBack(): Boolean = webView.canGoBack()

    fun goBack() {
        webView.goBack()
    }

    fun destroy() {
        docStartScriptHandler?.remove()
        docStartScriptHandler = null
        webView.stopLoading()
        webView.removeJavascriptInterface("AmusicNative")
        webView.webChromeClient = null
        webView.webViewClient = WebViewClient()
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
    }
}
