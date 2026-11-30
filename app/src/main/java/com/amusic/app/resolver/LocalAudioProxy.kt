package com.amusic.app.resolver

import android.net.Uri
import android.util.Log
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 手机端侧 127.0.0.1 安全受控音频流转发代理
 * 1. 监听 127.0.0.1 随机端口，使用每次启动随机生成的 Token 鉴权，防止本机/跨域开放代理滥用
 * 2. 多跳重定向逐跳执行 SSRF 内网地址阻断，校验响应 MIME 类型
 * 3. 完整透传 Range 请求头与 206 Partial Content 响应头
 * 4. 准确重写 m3u8 分片、子清单与密钥 URI，并按改写后字节重新计算 Content-Length
 */
object LocalAudioProxy {

    private const val TAG = "LocalAudioProxy"
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val MAX_REDIRECTS = 5
    private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024

    private val secureRandom = SecureRandom()
    private val threadCounter = AtomicInteger(1)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var authToken: String = generateToken()

    @Volatile
    private var allowedOrigin: String? = null

    @Volatile
    private var executor: ThreadPoolExecutor? = null

    val port: Int
        get() {
            ensureStarted()
            return serverSocket?.localPort ?: -1
        }

    fun setAllowedOrigin(serverUrl: String?) {
        if (serverUrl.isNullOrBlank()) {
            allowedOrigin = null
            return
        }
        allowedOrigin = try {
            val uri = URI(serverUrl.trim())
            val scheme = uri.scheme?.lowercase() ?: return
            val host = uri.host?.lowercase() ?: return
            val normPort = when {
                scheme == "http" && uri.port == 80 -> -1
                scheme == "https" && uri.port == 443 -> -1
                else -> uri.port
            }
            if (normPort > 0) "$scheme://$host:$normPort" else "$scheme://$host"
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun start() {
        val current = serverSocket
        if (isRunning && current != null && !current.isClosed) return

        try {
            authToken = generateToken()
            ensureExecutor()
            val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            isRunning = true
            val assignedPort = ss.localPort
            Log.i(TAG, "✓ 端侧本地音频转发代理已启动: http://127.0.0.1:$assignedPort")

            val acceptThread = Thread({ acceptLoop(ss) }, "LocalAudioProxy-Accept").apply {
                isDaemon = true
            }
            acceptThread.start()
        } catch (e: Exception) {
            isRunning = false
            Log.e(TAG, "启动端侧本地音频转发代理失败", e)
        }
    }

    @Synchronized
    private fun ensureStarted() {
        val current = serverSocket
        if (!isRunning || current == null || current.isClosed) {
            start()
        }
    }

    @Synchronized
    private fun ensureExecutor(): ThreadPoolExecutor {
        val existing = executor
        if (existing != null && !existing.isShutdown && !existing.isTerminated) {
            return existing
        }
        val factory = ThreadFactory { r ->
            Thread(r, "LocalAudioProxy-Worker-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        return ThreadPoolExecutor(
            4,
            24,
            60L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(64),
            factory
        ).also { executor = it }
    }

    @Synchronized
    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            executor?.shutdownNow()
        } catch (_: Exception) {
        }
        executor = null
    }

    /**
     * 将真实音频链接包装为带会话鉴权 Token 的本地代理链接
     */
    fun buildProxyUrl(realUrl: String): String {
        if (realUrl.isBlank()) return realUrl
        ensureStarted()
        val currentPort = serverSocket?.localPort ?: -1
        if (currentPort <= 0) return realUrl
        if (realUrl.startsWith("http://127.0.0.1:$currentPort/stream")) return realUrl

        return try {
            val encoded = URLEncoder.encode(realUrl, "UTF-8")
            "http://127.0.0.1:$currentPort/stream?token=$authToken&url=$encoded"
        } catch (_: Exception) {
            realUrl
        }
    }

    private fun generateToken(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun acceptLoop(ss: ServerSocket) {
        var consecutiveErrors = 0
        while (isRunning && !ss.isClosed) {
            try {
                val clientSocket = ss.accept()
                consecutiveErrors = 0
                val pool = executor
                if (pool == null || pool.isShutdown) {
                    runCatching { clientSocket.close() }
                    break
                }
                try {
                    pool.execute { handleClient(clientSocket) }
                } catch (_: RejectedExecutionException) {
                    runCatching {
                        clientSocket.use { sendSimpleResponse(it.getOutputStream(), 503, "Service Unavailable") }
                    }
                }
            } catch (e: Exception) {
                if (!isRunning || ss.isClosed) break
                consecutiveErrors++
                Log.w(TAG, "acceptLoop 异常 ($consecutiveErrors): ${e.message}")
                if (consecutiveErrors >= 10) break
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { client ->
                client.soTimeout = 30_000
                val input = client.getInputStream()
                val output = client.getOutputStream()

                val reader = BufferedReader(InputStreamReader(input, Charsets.US_ASCII))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return

                val method = parts[0].uppercase()
                val rawUri = parts[1]

                var rangeHeader: String? = null
                var requestOrigin: String? = null
                var line = reader.readLine()
                while (!line.isNullOrEmpty()) {
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val name = line.substring(0, colon).trim().lowercase()
                        val value = line.substring(colon + 1).trim()
                        when (name) {
                            "range" -> rangeHeader = value
                            "origin" -> requestOrigin = value
                        }
                    }
                    line = reader.readLine()
                }

                val corsOrigin = resolveCorsOrigin(requestOrigin)

                // 处理跨域预检请求 OPTIONS
                if (method == "OPTIONS") {
                    if (requestOrigin != null && corsOrigin == null) {
                        sendSimpleResponse(output, 403, "Forbidden", null)
                        return
                    }
                    val corsLine = if (corsOrigin != null) {
                        "Access-Control-Allow-Origin: $corsOrigin\r\nVary: Origin\r\n"
                    } else {
                        ""
                    }
                    val preflight = "HTTP/1.1 204 No Content\r\n" +
                        corsLine +
                        "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                        "Access-Control-Allow-Headers: Range, Content-Type\r\n" +
                        "Access-Control-Max-Age: 86400\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    output.write(preflight.toByteArray(Charsets.US_ASCII))
                    output.flush()
                    return
                }

                if (requestOrigin != null && corsOrigin == null) {
                    sendSimpleResponse(output, 403, "Forbidden: origin not allowed", null)
                    return
                }

                if (method != "GET" && method != "HEAD") {
                    sendSimpleResponse(output, 405, "Method Not Allowed", corsOrigin)
                    return
                }

                val parsed = parseProxyRequest(rawUri)
                if (parsed == null) {
                    sendSimpleResponse(output, 400, "Bad Request", corsOrigin)
                    return
                }

                val (reqToken, targetUrl) = parsed
                if (!isTokenValid(reqToken)) {
                    sendSimpleResponse(output, 403, "Forbidden: invalid token", corsOrigin)
                    return
                }

                if (!isAllowedExternalAudioUrl(targetUrl)) {
                    sendSimpleResponse(output, 403, "Forbidden: disallowed target url", corsOrigin)
                    return
                }

                forwardRequest(targetUrl, method, rangeHeader, corsOrigin, output)
            }
        } catch (_: SocketException) {
            // 客户端主动断开连接，静默忽略
        } catch (e: Exception) {
            Log.w(TAG, "代理转发异常: ${e.message}")
        }
    }

    internal fun resolveCorsOrigin(requestOrigin: String?): String? {
        if (requestOrigin.isNullOrBlank()) return null
        val configured = allowedOrigin
        if (configured != null) {
            return if (requestOrigin.equals(configured, ignoreCase = true)) configured else null
        }
        val lower = requestOrigin.lowercase()
        return if (lower.startsWith("http://127.0.0.1") || lower.startsWith("http://localhost")) {
            requestOrigin
        } else {
            null
        }
    }

    internal fun isTokenValid(providedToken: String?): Boolean {
        if (providedToken.isNullOrEmpty()) return false
        val expectedBytes = authToken.toByteArray(StandardCharsets.UTF_8)
        val actualBytes = providedToken.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(expectedBytes, actualBytes)
    }

    internal fun parseProxyRequest(rawUri: String): Pair<String?, String>? {
        return try {
            val qIdx = rawUri.indexOf('?')
            val path = if (qIdx >= 0) rawUri.substring(0, qIdx) else rawUri
            if (path != "/stream") return null
            if (qIdx < 0 || qIdx == rawUri.length - 1) return null

            var token: String? = null
            var url: String? = null
            val query = rawUri.substring(qIdx + 1)
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val value = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                when (key) {
                    "token" -> token = value
                    "url" -> url = value
                }
            }
            if (url.isNullOrBlank()) return null
            token to url
        } catch (_: Exception) {
            null
        }
    }

    internal fun isAllowedExternalAudioUrl(targetUrl: String, resolveDns: Boolean = true): Boolean {
        return HttpClients.isPublicHttpUrl(targetUrl, resolveDns = resolveDns)
    }

    private fun isLikelyM3u8Url(url: String): Boolean {
        return try {
            val path = URI(url).path?.lowercase() ?: ""
            path.endsWith(".m3u8")
        } catch (_: Exception) {
            url.substringBefore('?').lowercase().endsWith(".m3u8")
        }
    }

    private fun executeWithValidatedRedirects(
        initialUrl: String,
        method: String,
        rangeHeader: String?
    ): Response {
        var currentUrl = initialUrl
        val isManifestUrl = isLikelyM3u8Url(initialUrl)

        for (hop in 0..MAX_REDIRECTS) {
            if (!isAllowedExternalAudioUrl(currentUrl)) {
                throw SecurityException("Blocked redirect to disallowed host")
            }

            val reqBuilder = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", DEFAULT_UA)

            if (!rangeHeader.isNullOrBlank() && !isManifestUrl) {
                reqBuilder.header("Range", rangeHeader)
            }
            if (method == "HEAD") {
                reqBuilder.head()
            }

            val resp = HttpClients.proxyClient.newCall(reqBuilder.build()).execute()
            if (resp.code in listOf(301, 302, 303, 307, 308)) {
                val location = resp.header("Location")
                resp.close()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redirect missing Location")
                }
                currentUrl = URI(currentUrl).resolve(location).toString()
                continue
            }
            return resp
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun forwardRequest(
        targetUrl: String,
        method: String,
        rangeHeader: String?,
        corsOrigin: String?,
        output: OutputStream
    ) {
        var headersSent = false
        try {
            executeWithValidatedRedirects(targetUrl, method, rangeHeader).use { resp ->
                val code = resp.code
                val statusText = if (resp.message.isNotBlank()) resp.message else {
                    when (code) {
                        206 -> "Partial Content"
                        200 -> "OK"
                        else -> "Status $code"
                    }
                }

                val contentType = resp.header("Content-Type") ?: "audio/mpeg"
                val lowerCt = contentType.lowercase()
                val finalUrl = resp.request.url.toString()

                // 拦截 2xx 下伪装为 HTML/JSON/XML 的错误响应页
                if (resp.isSuccessful && (
                        lowerCt.contains("text/html") ||
                            lowerCt.contains("application/json") ||
                            lowerCt.contains("application/xml") ||
                            lowerCt.contains("text/xml")
                        )
                ) {
                    sendSimpleResponse(output, 502, "Bad Gateway: invalid media content-type", corsOrigin)
                    return
                }

                val isM3u8 = resp.isSuccessful && (
                    lowerCt.contains("mpegurl") || isLikelyM3u8Url(finalUrl)
                    )

                val body = resp.body
                var rewrittenM3u8Bytes: ByteArray? = null
                var passthroughPrefixBytes: ByteArray? = null

                if (isM3u8 && method != "HEAD" && body != null) {
                    val rawBytes = readLimitedBytes(body.byteStream(), MAX_MANIFEST_BYTES)
                    val headStr = String(rawBytes, 0, minOf(rawBytes.size, 64), Charsets.UTF_8).trimStart()
                    if (lowerCt.contains("mpegurl") || headStr.startsWith("#EXTM3U")) {
                        val rewrittenText = rewriteM3u8(String(rawBytes, Charsets.UTF_8), finalUrl)
                        rewrittenM3u8Bytes = rewrittenText.toByteArray(Charsets.UTF_8)
                    } else {
                        passthroughPrefixBytes = rawBytes
                    }
                }

                val headerBuilder = StringBuilder()
                headerBuilder.append("HTTP/1.1 $code $statusText\r\n")
                headerBuilder.append("Content-Type: $contentType\r\n")

                if (rewrittenM3u8Bytes != null) {
                    headerBuilder.append("Content-Length: ${rewrittenM3u8Bytes.size}\r\n")
                } else if (!isM3u8 || passthroughPrefixBytes != null) {
                    resp.header("Content-Length")?.let {
                        headerBuilder.append("Content-Length: $it\r\n")
                    }
                    resp.header("Content-Range")?.let {
                        headerBuilder.append("Content-Range: $it\r\n")
                    }
                    headerBuilder.append("Accept-Ranges: bytes\r\n")
                }

                if (corsOrigin != null) {
                    headerBuilder.append("Access-Control-Allow-Origin: $corsOrigin\r\n")
                    headerBuilder.append("Vary: Origin\r\n")
                    headerBuilder.append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
                    headerBuilder.append("Access-Control-Allow-Headers: Range, Content-Type\r\n")
                }
                headerBuilder.append("Connection: close\r\n")
                headerBuilder.append("\r\n")

                output.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))
                output.flush()
                headersSent = true

                if (method == "HEAD" || body == null) return

                if (rewrittenM3u8Bytes != null) {
                    output.write(rewrittenM3u8Bytes)
                    output.flush()
                } else {
                    if (passthroughPrefixBytes != null && passthroughPrefixBytes.isNotEmpty()) {
                        output.write(passthroughPrefixBytes)
                    }
                    val inputStream = body.byteStream()
                    val buffer = ByteArray(16 * 1024)
                    var bytesRead: Int
                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                    }
                    output.flush()
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "阻断不安全上游请求: ${e.message}")
            if (!headersSent) {
                sendSimpleResponse(output, 403, "Forbidden", corsOrigin)
            }
        } catch (e: Exception) {
            Log.w(TAG, "OkHttp 转发音频流失败: ${e.message}")
            if (!headersSent) {
                sendSimpleResponse(output, 502, "Bad Gateway", corsOrigin)
            }
        }
    }

    private fun readLimitedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n == -1) break
            total += n
            if (total > maxBytes) {
                throw IllegalStateException("Manifest exceeds limit")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    internal fun rewriteM3u8(
        text: String,
        finalUrl: String,
        urlRewriter: (String) -> String = { resolved -> buildProxyUrl(resolved) }
    ): String {
        val baseUri = try {
            URI(finalUrl)
        } catch (_: Exception) {
            return text
        }
        val uriAttrRegex = Regex("""URI="([^"]+)"""")
        return text.lineSequence().map { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> uriAttrRegex.replace(line) { match ->
                    val raw = match.groupValues[1]
                    val resolved = try {
                        baseUri.resolve(raw).toString()
                    } catch (_: Exception) {
                        raw
                    }
                    val rewritten = if (resolved.startsWith("http")) urlRewriter(resolved) else resolved
                    """URI="$rewritten""""
                }
                else -> {
                    val resolved = try {
                        baseUri.resolve(trimmed).toString()
                    } catch (_: Exception) {
                        trimmed
                    }
                    if (resolved.startsWith("http")) urlRewriter(resolved) else resolved
                }
            }
        }.joinToString("\n")
    }

    private fun sendSimpleResponse(output: OutputStream, code: Int, message: String, corsOrigin: String? = null) {
        try {
            val corsHeader = if (corsOrigin != null) {
                "Access-Control-Allow-Origin: $corsOrigin\r\nVary: Origin\r\n"
            } else {
                ""
            }
            val response = "HTTP/1.1 $code $message\r\n" +
                corsHeader +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            output.write(response.toByteArray(Charsets.US_ASCII))
            output.flush()
        } catch (_: Exception) {
        }
    }
}
