package com.amusic.app

import android.Manifest
import android.app.DownloadManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.amusic.app.bridge.AmusicWebBridge
import com.amusic.app.databinding.ActivityMainBinding
import com.amusic.app.media.MediaSessionManager
import com.amusic.app.media.MusicService
import com.amusic.app.resolver.LocalAudioProxy
import com.amusic.app.resolver.LocalResolver
import com.amusic.app.ui.ServerConfigDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class MainActivity : AppCompatActivity(), MediaSessionManager.ControlListener {

    companion object {
        private const val TAG = "MainActivity"
    }

    private data class TrackSnapshot(
        val title: String,
        val artist: String,
        val album: String,
        val artworkUrl: String,
        val durationMs: Long
    )

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private lateinit var webBridge: AmusicWebBridge
    private lateinit var localResolver: LocalResolver

    private var activeWebView: WebView? = null
    private var musicService: MusicService? = null
    private var isBound = false
    private var pendingTrack: TrackSnapshot? = null
    private var pendingPlayingState: Boolean? = null
    private var pendingResolvingState: Boolean? = null
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    private val resolveJobs = ConcurrentHashMap<String, Job>()

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        if (callback != null) {
            callback.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as MusicService.LocalBinder
            val connectedService = binder.getService()
            musicService = connectedService
            connectedService.setControlListener(this@MainActivity)
            isBound = true

            pendingTrack?.let {
                connectedService.updateTrackMetadata(it.title, it.artist, it.album, it.artworkUrl, it.durationMs)
            }
            pendingResolvingState?.let {
                connectedService.updateResolvingState(it)
            }
            pendingPlayingState?.let {
                connectedService.updatePlaybackState(it)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            musicService?.setControlListener(null)
            musicService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = getSharedPreferences("amusic_prefs", Context.MODE_PRIVATE)
        localResolver = LocalResolver(applicationContext)
        activeWebView = binding.webView

        setupWindowInsets()
        bindMusicService()
        checkNotificationPermission()
        setupBridge(binding.webView)
        setupUIListeners()
        setupBackNavigation()

        loadCurrentServerUrl()
        initLocalResolverAsync()
    }

    private fun initLocalResolverAsync() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                localResolver.ensureInitialized()
                localResolver.syncSources(force = false)
            } catch (e: Exception) {
                Log.w(TAG, "端侧音源初始化/同步异常: ${e.message}")
            }
        }
    }

    private fun bindMusicService() {
        val serviceIntent = Intent(this, MusicService::class.java)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    101
                )
            }
        }
    }

    private fun setupWindowInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val sysBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(
                left = sysBars.left,
                top = sysBars.top,
                right = sysBars.right,
                bottom = maxOf(sysBars.bottom, ime.bottom)
            )
            windowInsets
        }
    }

    private fun setupBridge(targetWebView: WebView) {
        webBridge = AmusicWebBridge(
            webView = targetWebView,
            callbacks = object : AmusicWebBridge.BridgeCallbacks {
                override fun onProgressChanged(progress: Int) {
                    binding.loadProgressBar.progress = progress
                    binding.loadProgressBar.visibility = if (progress in 1..99) View.VISIBLE else View.GONE
                }

                override fun onPageStarted() {
                    binding.errorView.visibility = View.GONE
                }

                override fun onPageFinished() {
                    binding.errorView.visibility = View.GONE
                }

                override fun onReceivedError(description: String) {
                    showError(description)
                }

                override fun onRenderProcessGone() {
                    runOnUiThread {
                        Log.e(TAG, "WebView 渲染进程已退出，正在重建容器")
                        pendingPlayingState = false
                        pendingResolvingState = false
                        musicService?.updateResolvingState(false)
                        musicService?.updatePlaybackState(false)

                        recreateWebView()
                        showError("页面渲染进程已重置，请点击重试")
                    }
                }

                override fun onSslErrorConfirm(url: String, handler: SslErrorHandler?) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) {
                            handler?.cancel()
                            return@runOnUiThread
                        }
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("安全证书提示")
                            .setMessage("服务器 ($url) 的 HTTPS 证书未受系统信任。仅在确认这是你信任的局域网自建服务器时继续访问。")
                            .setPositiveButton("信任并继续") { _, _ -> handler?.proceed() }
                            .setNegativeButton("取消") { _, _ -> handler?.cancel() }
                            .setOnCancelListener { handler?.cancel() }
                            .show()
                    }
                }

                override fun onShowFileChooser(
                    filePathCallback: ValueCallback<Array<Uri>>,
                    acceptTypes: Array<String>
                ): Boolean {
                    pendingFileCallback?.onReceiveValue(null)
                    pendingFileCallback = filePathCallback
                    return try {
                        val types = if (acceptTypes.any { it.contains("json", ignoreCase = true) }) {
                            arrayOf("application/json", "text/plain", "*/*")
                        } else {
                            arrayOf("*/*")
                        }
                        fileChooserLauncher.launch(types)
                        true
                    } catch (e: Exception) {
                        pendingFileCallback = null
                        false
                    }
                }

                override fun onDownloadRequested(
                    url: String,
                    userAgent: String,
                    contentDisposition: String,
                    mimeType: String
                ) {
                    enqueueSystemDownload(url, userAgent, contentDisposition, mimeType)
                }

                override fun onSaveBase64Download(
                    dataUrl: String,
                    filename: String,
                    mimeType: String
                ) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        saveBase64ToDownloads(dataUrl, filename, mimeType)
                    }
                }

                override fun onTrackChanged(
                    title: String,
                    artist: String,
                    album: String,
                    artworkUrl: String,
                    durationMs: Long
                ) {
                    runOnUiThread {
                        pendingTrack = TrackSnapshot(title, artist, album, artworkUrl, durationMs)
                        musicService?.updateTrackMetadata(title, artist, album, artworkUrl, durationMs)
                    }
                }

                override fun onTrackCleared() {
                    runOnUiThread {
                        pendingTrack = null
                        pendingPlayingState = false
                        pendingResolvingState = false
                        musicService?.clearTrackMetadata()
                    }
                }

                override fun onPlaybackStateChanged(isPlaying: Boolean) {
                    runOnUiThread {
                        pendingPlayingState = isPlaying
                        musicService?.updatePlaybackState(isPlaying)
                    }
                }

                override fun onResolvingStateChanged(isResolving: Boolean) {
                    runOnUiThread {
                        pendingResolvingState = isResolving
                        musicService?.updateResolvingState(isResolving)
                    }
                }

                override fun onPositionChanged(positionMs: Long, durationMs: Long) {
                    runOnUiThread {
                        musicService?.updatePlaybackPosition(positionMs, durationMs)
                    }
                }

                override fun onOpenSettings() {
                    runOnUiThread {
                        showServerConfigDialog()
                    }
                }

                override fun onResolveSong(reqId: String, payloadJson: String) {
                    resolveJobs.remove(reqId)?.cancel()
                    val job = lifecycleScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        try {
                            val payload = JSONObject(payloadJson)
                            val forceRefresh = payload.optBoolean("force_refresh", false)
                            if (forceRefresh) {
                                webBridge.sendResolveResult(reqId, null)
                                return@launch
                            }

                            val title = payload.optString("title").ifBlank { payload.optString("name") }
                            val artist = payload.optString("artist")
                            val album = payload.optString("album")
                            val durationSec = payload.optInt("duration", 0).let {
                                if (it > 0) it else (payload.optInt("durationMillis", 0) / 1000)
                            }
                            val platform = payload.optString("platform").ifBlank { payload.optString("source") }
                            val id = payload.optString("id").ifBlank {
                                payload.optString("songId").ifBlank {
                                    payload.optString("song_id").ifBlank {
                                        payload.optString("mid")
                                    }
                                }
                            }

                            val result = localResolver.resolve(title, artist, album, durationSec, platform, id, forceRefresh)
                            if (result != null && result.success && !result.url.isNullOrBlank()) {
                                val resJson = JSONObject().apply {
                                    put("success", true)
                                    put("url", result.url)
                                    put("source_name", result.sourceName)
                                    put("costMs", result.costMs)
                                    put("bytes", result.bytes)
                                    put("is_hls", result.url.contains(".m3u8"))
                                    put("platform", platform)
                                    if (result.lyrics != null && result.lyrics.length() > 0) {
                                        put("lyrics", result.lyrics)
                                    }
                                }.toString()
                                webBridge.sendResolveResult(reqId, resJson)
                            } else {
                                webBridge.sendResolveResult(reqId, null)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "端侧直链解析失败，回退云端: ${e.message}")
                            webBridge.sendResolveResult(reqId, null)
                        } finally {
                            resolveJobs.remove(reqId)
                        }
                    }
                    resolveJobs[reqId] = job
                    job.start()
                }

                override fun onCancelResolve(reqId: String) {
                    resolveJobs.remove(reqId)?.cancel()
                }

                override fun onGetSourcesRanking(reqId: String) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            val rankingJson = localResolver.getSourcesRanking()
                            webBridge.sendRankingResult(reqId, rankingJson)
                        } catch (e: Exception) {
                            Log.w(TAG, "获取端侧实测音源失败，回退云端: ${e.message}")
                            webBridge.sendRankingResult(reqId, null)
                        }
                    }
                }

                override fun onGetStreetVoiceLyrics(reqId: String, songId: String) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            val lyricsJson = localResolver.fetchStreetVoiceLyrics(songId)
                            webBridge.sendLyricResult(reqId, lyricsJson)
                        } catch (e: Exception) {
                            Log.w(TAG, "端侧拉取街声歌词失败，回退云端: ${e.message}")
                            webBridge.sendLyricResult(reqId, null)
                        }
                    }
                }
            }
        )
    }

    private fun recreateWebView() {
        val old = activeWebView
        if (old != null) {
            webBridge.destroy()
        }
        val fresh = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg_dark))
        }
        binding.rootContainer.addView(fresh, 0)
        activeWebView = fresh
        setupBridge(fresh)
        webBridge.setAllowedServerUrl(getServerUrl())
    }

    private fun enqueueSystemDownload(
        url: String,
        userAgent: String,
        contentDisposition: String,
        mimeType: String
    ) {
        try {
            val filename = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setMimeType(mimeType)
                val cookies = CookieManager.getInstance().getCookie(url)
                if (!cookies.isNullOrBlank()) {
                    addRequestHeader("Cookie", cookies)
                }
                if (userAgent.isNotBlank()) {
                    addRequestHeader("User-Agent", userAgent)
                }
                setTitle(filename)
                setDescription("正在下载 $filename")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(request)
            Toast.makeText(this, "开始下载: $filename", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.w(TAG, "系统下载调度失败: ${e.message}")
            Toast.makeText(this, "下载失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun saveBase64ToDownloads(dataUrl: String, rawFilename: String, mimeType: String) {
        try {
            val commaIdx = dataUrl.indexOf(',')
            val b64 = if (commaIdx >= 0) dataUrl.substring(commaIdx + 1) else dataUrl
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            val cleanName = rawFilename.replace(Regex("""[/\\:*?"<>|]"""), "_").ifBlank { "amusic_export" }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                }
            } else {
                val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = if ((publicDir.exists() || publicDir.mkdirs()) && publicDir.canWrite()) {
                    publicDir
                } else {
                    getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                }
                File(targetDir, cleanName).writeBytes(bytes)
            }

            withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, "已保存到下载目录: $cleanName", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Log.w(TAG, "保存导出文件失败: ${e.message}")
            withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, "保存文件失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupUIListeners() {
        binding.btnRetry.setOnClickListener {
            binding.errorView.visibility = View.GONE
            val current = webBridge.currentUrl()
            if (current.isNullOrBlank() || current == "about:blank" || current.startsWith("data:")) {
                loadCurrentServerUrl()
            } else {
                webBridge.reload()
            }
        }

        binding.btnChangeUrl.setOnClickListener {
            showServerConfigDialog()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            private var lastBackTime = 0L

            override fun handleOnBackPressed() {
                webBridge.handleSpaBack { consumed ->
                    if (consumed) return@handleSpaBack
                    if (webBridge.canGoBack()) {
                        webBridge.goBack()
                    } else {
                        val currentTime = System.currentTimeMillis()
                        if (currentTime - lastBackTime < 2000) {
                            moveTaskToBack(true)
                        } else {
                            lastBackTime = currentTime
                            Toast.makeText(this@MainActivity, "再按一次退出到后台", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        })
    }

    private fun getServerUrl(): String {
        return prefs.getString("server_url", getString(R.string.default_server_url))
            ?: getString(R.string.default_server_url)
    }

    private fun loadCurrentServerUrl() {
        val url = getServerUrl()
        binding.tvCurrentUrl.text = url
        LocalAudioProxy.setAllowedOrigin(url)
        webBridge.loadUrl(url)
    }

    private fun showError(description: String) {
        binding.tvErrorMsg.text = "无法访问 Amusic\n($description)"
        binding.tvCurrentUrl.text = getServerUrl()
        binding.errorView.visibility = View.VISIBLE
    }

    private fun showServerConfigDialog() {
        ServerConfigDialog.show(
            context = this,
            currentUrl = getServerUrl()
        ) { newUrl ->
            prefs.edit().putString("server_url", newUrl).apply()
            binding.errorView.visibility = View.GONE
            binding.tvCurrentUrl.text = newUrl
            LocalAudioProxy.setAllowedOrigin(newUrl)
            webBridge.clearHistory()
            webBridge.loadUrl(newUrl)
        }
    }

    // --- MediaSessionManager.ControlListener 回调 ---

    override fun onCommandPlay() {
        runOnUiThread {
            webBridge.dispatchAction("play")
        }
    }

    override fun onCommandPause() {
        runOnUiThread {
            webBridge.dispatchAction("pause")
        }
    }

    override fun onCommandTogglePlay() {
        runOnUiThread {
            webBridge.dispatchAction("togglePlay")
        }
    }

    override fun onCommandPrev() {
        runOnUiThread {
            webBridge.dispatchAction("prev")
        }
    }

    override fun onCommandNext() {
        runOnUiThread {
            webBridge.dispatchAction("next")
        }
    }

    override fun onCommandStop() {
        runOnUiThread {
            webBridge.dispatchAction("pause")
            musicService?.stopPlaybackAndNotification(notifyPause = false)
        }
    }

    override fun onCommandSeekTo(positionMs: Long) {
        runOnUiThread {
            webBridge.dispatchAction("seekTo", positionMs)
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onStop() {
        super.onStop()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        super.onDestroy()
        resolveJobs.values.forEach { it.cancel() }
        resolveJobs.clear()
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null

        musicService?.setControlListener(null)
        if (isFinishing) {
            musicService?.stopPlaybackAndNotification(notifyPause = false)
            LocalAudioProxy.stop()
        }
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        webBridge.destroy()
        activeWebView = null
    }
}
