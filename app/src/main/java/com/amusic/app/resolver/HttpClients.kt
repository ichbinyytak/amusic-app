package com.amusic.app.resolver

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 全局共享 HTTP 客户端池与可取消协程扩展、SSRF/IP 校验工具
 * 避免模块各自创建独立 OkHttpClient 导致的连接池与线程资源浪费
 */
object HttpClients {

    private val sharedDispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 16
    }

    private val sharedPool = ConnectionPool(12, 2, TimeUnit.MINUTES)

    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(sharedDispatcher)
        .connectionPool(sharedPool)
        .build()

    private val blockPrivateNetworkInterceptor = okhttp3.Interceptor { chain ->
        val req = chain.request()
        val remoteAddr = chain.connection()?.socket()?.inetAddress
        if (remoteAddr != null && isDisallowedInetAddress(remoteAddr)) {
            throw IOException("Blocked connection to disallowed address: ${remoteAddr.hostAddress}")
        }
        val host = req.url.host
        if (isExactPrivateOrLocalIpLiteral(host)) {
            throw IOException("Blocked connection to disallowed host: $host")
        }
        chain.proceed(req)
    }

    val apiClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .addNetworkInterceptor(blockPrivateNetworkInterceptor)
        .build()

    val syncClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .addNetworkInterceptor(blockPrivateNetworkInterceptor)
        .build()

    val proxyClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor(blockPrivateNetworkInterceptor)
        .build()

    private val IPV4_REGEX = Regex(
        """^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)$"""
    )

    suspend fun OkHttpClient.executeCancellable(request: Request): Response {
        val call = newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isActive) {
                        continuation.resume(response)
                    } else {
                        response.close()
                    }
                }
            })
        }
    }

    fun isStrictIpv4Literal(host: String): Boolean = IPV4_REGEX.matches(host)

    fun isExactPrivateOrLocalIpLiteral(host: String): Boolean {
        val clean = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (clean == "localhost" || clean.endsWith(".localhost") || clean == "::1" || clean == "::") {
            return true
        }
        if (isStrictIpv4Literal(clean)) {
            val parts = clean.split(".").map { it.toInt() }
            val b0 = parts[0]
            val b1 = parts[1]
            return b0 == 0 ||
                b0 == 10 ||
                b0 == 127 ||
                (b0 == 169 && b1 == 254) ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168) ||
                (b0 == 100 && (b1 and 0xC0) == 64)
        }
        return false
    }

    fun isDisallowedInetAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val bytes = addr.address
        if (addr is Inet4Address && bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0 || b0 == 10 || b0 == 127 ||
                (b0 == 169 && b1 == 254) ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168) ||
                (b0 == 100 && (b1 and 0xC0) == 64)
            ) {
                return true
            }
        }
        if (addr is Inet6Address && bytes.size == 16) {
            val first = bytes[0].toInt() and 0xFF
            // Unique Local IPv6 (fc00::/7)
            if ((first and 0xFE) == 0xFC) return true
        }
        return false
    }

    fun isPublicHttpUrl(rawUrl: String, resolveDns: Boolean = true): Boolean {
        return try {
            // 模板可能包含 {id} 等占位符，提取 scheme://authority 进行解析
            val schemeEnd = rawUrl.indexOf("://")
            if (schemeEnd <= 0) return false
            val scheme = rawUrl.substring(0, schemeEnd).lowercase()
            if (scheme != "http" && scheme != "https") return false

            val authorityEnd = rawUrl.indexOfAny(charArrayOf('/', '?', '#'), schemeEnd + 3)
            val authority = if (authorityEnd == -1) {
                rawUrl.substring(schemeEnd + 3)
            } else {
                rawUrl.substring(schemeEnd + 3, authorityEnd)
            }
            if (authority.isBlank() || authority.contains("@")) return false

            val uri = URI("$scheme://$authority")
            val host = uri.host?.trim()?.lowercase() ?: return false
            if (isExactPrivateOrLocalIpLiteral(host)) return false

            if (resolveDns) {
                val addrs = InetAddress.getAllByName(host)
                if (addrs.isEmpty() || addrs.any { isDisallowedInetAddress(it) }) {
                    return false
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
