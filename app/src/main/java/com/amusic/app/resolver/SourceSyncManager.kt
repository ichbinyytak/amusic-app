package com.amusic.app.resolver

import android.content.Context
import android.util.Log
import com.amusic.app.resolver.HttpClients.executeCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File

data class SourceEndpoint(
    val id: String,
    val name: String,
    val platform: String,
    val matchMode: String, // "id" 或 "search"
    val type: String = "json", // "json" 或 "redirect"
    val method: String,
    val urlTemplate: String,
    val bodyTemplate: String?,
    val headers: Map<String, String>,
    val responseExtractor: String,
    val urlPrefix: String = "",
    val metaFields: Map<String, String> = emptyMap(),
    val sampleLatencyMs: Int
)

/**
 * 负责从 yy-lx-hub GitHub Release 同步最新音源规则并原子持久化到本地
 */
class SourceSyncManager(context: Context) {

    companion object {
        private const val TAG = "SourceSyncManager"
        private const val SYNC_PREFS = "amusic_source_sync"
        private const val KEY_LAST_SYNC_TS = "last_sync_timestamp"
        private const val SYNC_INTERVAL_MS = 24 * 60 * 60 * 1000L // 24小时同步一次

        private const val PRIMARY_URL = "https://github.com/ichbinyytak/yy-lx-hub/releases/download/amusic-sync/extracted_apis.enc"
        private const val MIRROR_URL = "https://ghfast.top/https://github.com/ichbinyytak/yy-lx-hub/releases/download/amusic-sync/extracted_apis.enc"

        internal fun parseEndpoints(jsonStr: String): List<SourceEndpoint> {
            val res = mutableListOf<SourceEndpoint>()
            try {
                val root = JSONObject(jsonStr)
                val arr = root.optJSONArray("endpoints") ?: return emptyList()
                for (i in 0 until arr.length()) {
                    try {
                        val obj = arr.getJSONObject(i)
                        if (obj.optString("verifiedStatus").equals("failed", ignoreCase = true)) {
                            continue
                        }

                        val urlTemplate = obj.optString("urlTemplate", "").trim()
                        if (!HttpClients.isPublicHttpUrl(urlTemplate, resolveDns = false)) {
                            Log.w(TAG, "拦截非法音源模板 URL: $urlTemplate")
                            continue
                        }

                        val headersMap = mutableMapOf<String, String>()
                        val headersObj = obj.optJSONObject("headers")
                        headersObj?.keys()?.forEach { k ->
                            val valStr = headersObj.optString(k, "")
                            if (valStr.isNotEmpty()) {
                                headersMap[k] = valStr
                            }
                        }

                        val metaMap = mutableMapOf<String, String>()
                        val metaObj = obj.optJSONObject("metaFields")
                        metaObj?.keys()?.forEach { k ->
                            val valStr = metaObj.optString(k, "")
                            if (valStr.isNotEmpty()) {
                                metaMap[k] = valStr
                            }
                        }

                        val bodyTpl = if (obj.isNull("bodyTemplate")) {
                            null
                        } else {
                            obj.optString("bodyTemplate", "").takeIf { it.isNotBlank() }
                        }

                        res.add(
                            SourceEndpoint(
                                id = obj.optString("id", "src_$i"),
                                name = obj.optString("name", "自定义音源"),
                                platform = obj.optString("platform", "kw").lowercase(),
                                matchMode = obj.optString("matchMode", "id").lowercase(),
                                type = obj.optString("type", "json").lowercase(),
                                method = obj.optString("method", "GET").uppercase(),
                                urlTemplate = urlTemplate,
                                bodyTemplate = bodyTpl,
                                headers = headersMap,
                                responseExtractor = obj.optString("responseExtractor", "url"),
                                urlPrefix = if (obj.isNull("urlPrefix")) "" else obj.optString("urlPrefix", ""),
                                metaFields = metaMap,
                                sampleLatencyMs = obj.optInt("sampleLatencyMs", 999)
                            )
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "跳过异常端点 #$i: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "parseEndpoints error", e)
            }
            return res
        }
    }

    private val appContext = context.applicationContext
    private val cacheFile = File(appContext.filesDir, "extracted_apis.json")
    private val fileMutex = Mutex()

    /**
     * 载入当前可用的音源端点列表（本地缓存优先，若损坏则自动清理并回退内置 assets 密文）
     */
    suspend fun loadEndpoints(): List<SourceEndpoint> = withContext(Dispatchers.IO) {
        fileMutex.withLock {
            if (cacheFile.exists()) {
                try {
                    val cached = parseEndpoints(cacheFile.readText(Charsets.UTF_8))
                    if (cached.isNotEmpty()) {
                        return@withLock cached
                    }
                    Log.w(TAG, "本地音源缓存损坏或为空，清理并回退内置包")
                    cacheFile.delete()
                } catch (e: Exception) {
                    Log.w(TAG, "读取本地音源缓存异常，清理并回退内置包: ${e.message}")
                    cacheFile.delete()
                }
            }

            try {
                val encStr = appContext.assets.open("extracted_apis.enc").bufferedReader().use { it.readText() }
                val plain = ApiCrypto.decrypt(encStr)
                val bundled = parseEndpoints(plain)
                if (bundled.isNotEmpty()) {
                    writeAtomic(plain)
                }
                bundled
            } catch (e: Exception) {
                Log.e(TAG, "载入内置音源失败", e)
                emptyList()
            }
        }
    }

    /**
     * 检查并尝试后台异步同步最新音源
     * 返回 true 仅代表远端成功拉取并更新了本地缓存
     */
    suspend fun syncIfNeeded(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val prefs = appContext.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
        val lastSync = prefs.getLong(KEY_LAST_SYNC_TS, 0L)
        val now = System.currentTimeMillis()

        if (!force && (now - lastSync) < SYNC_INTERVAL_MS && cacheFile.exists()) {
            Log.d(TAG, "音源仍在新近有效期内，跳过网络同步")
            return@withContext false
        }

        Log.i(TAG, "开始从 yy-lx-hub 同步每日音源更新...")
        val encContent = fetchEncryptedPackage() ?: return@withContext false

        try {
            val plain = ApiCrypto.decrypt(encContent)
            val endpoints = parseEndpoints(plain)
            if (endpoints.isNotEmpty()) {
                fileMutex.withLock {
                    writeAtomic(plain)
                }
                prefs.edit().putLong(KEY_LAST_SYNC_TS, now).apply()
                Log.i(TAG, "音源包解密同步成功，已更新 ${endpoints.size} 个端点")
                true
            } else {
                Log.w(TAG, "解密后的音源包无有效端点，保留原有文件")
                false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "解析远端密文失败: ${e.message}", e)
            false
        }
    }

    private fun writeAtomic(content: String) {
        val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(cacheFile)) {
            cacheFile.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private suspend fun fetchEncryptedPackage(): String? {
        val urls = listOf(PRIMARY_URL, MIRROR_URL)
        for (url in urls) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "AmusicAndroid/1.0")
                    .build()
                HttpClients.syncClient.executeCancellable(req).use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            return body
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "尝试拉取 $url 失败: ${e.message}")
            }
        }
        return null
    }
}
