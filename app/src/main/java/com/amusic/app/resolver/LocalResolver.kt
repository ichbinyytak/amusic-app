package com.amusic.app.resolver

import android.content.Context
import android.util.Log
import com.amusic.app.resolver.HttpClients.executeCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class CandidateSong(
    val platform: String,
    val id: String,
    val hash: String = "",
    val title: String,
    val artist: String,
    val album: String,
    val duration: Int,
    val score: Double = 0.0
)

data class ResolveResult(
    val success: Boolean,
    val url: String?,
    val sourceName: String,
    val costMs: Long,
    val bytes: Long = 0L,
    val lyrics: JSONArray? = null
)

internal data class VerifiedStream(
    val ok: Boolean,
    val finalUrl: String = "",
    val bytes: Long = 0L
)

/**
 * 手机端原生快速寻链中枢
 * 1. 全链路异步非阻塞 + 可取消并发竞速 (OkHttp enqueue + suspendCancellableCoroutine)
 * 2. 街声 (StreetVoice) 双域名真·竞速直通 + 歌词有界缓存
 * 3. 五大国内平台 (kw/kg/wy/tx/mg) 检索打分 + ID 精准直取 + extracted_apis 完整 Schema 解析
 * 4. 手机端侧真实音源测速引擎（绝不返回虚假 ok）
 */
class LocalResolver(context: Context) {

    companion object {
        private const val TAG = "LocalResolver"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
        private const val LYRIC_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val LYRIC_CACHE_MAX_SIZE = 100
        private const val MIN_FULL_AUDIO_BYTES = 1_200_000L
        private val FAKE_AUDIO_LENGTHS = setOf(81629L, 181521L, 81920L, 184320L)
        private const val RESOLVE_BUDGET_MS = 4_500L
        private const val UA_DESKTOP =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        private val FORBIDDEN_KEYWORDS = listOf(
            "cover", "翻唱", "伴奏", "伴奏版", "纯伴奏", "instrumental",
            "remix", "dj", "电音版", "慢摇", "降调", "升调", "片段", "铃声",
            "治愈版", "正式版", "抖音版", "热播版", "加速版"
        )

        private val TRAD_TO_SIMP = mapOf(
            '愛' to '爱', '憂' to '忧', '鬱' to '郁', '傷' to '伤', '懷' to '怀',
            '戀' to '恋', '聽' to '听', '說' to '说', '語' to '语', '夢' to '梦',
            '風' to '风', '雲' to '云', '雨' to '雨', '電' to '电', '飛' to '飞',
            '馬' to '马', '鳥' to '鸟', '魚' to '鱼', '龍' to '龙', '鳳' to '凤',
            '國' to '国', '華' to '华', '東' to '东', '車' to '车', '門' to '门',
            '開' to '开', '關' to '关', '間' to '间', '時' to '时', '書' to '书',
            '畫' to '画', '樂' to '乐', '歌' to '歌', '聲' to '声', '響' to '响',
            '學' to '学', '長' to '长', '張' to '张', '陳' to '陈', '劉' to '刘',
            '黃' to '黄', '楊' to '杨', '趙' to '赵', '孫' to '孙', '週' to '周',
            '鄧' to '邓', '謝' to '谢', '葉' to '叶', '盧' to '卢', '蘇' to '苏',
            '藍' to '蓝', '紅' to '红', '綠' to '绿', '黑' to '黑', '點' to '点',
            '線' to '线', '面' to '面', '體' to '体', '會' to '会', '個' to '个',
            '們' to '们', '來' to '来', '去' to '去', '這' to '这', '那' to '那',
            '裏' to '里', '後' to '后', '過' to '过', '為' to '为', '無' to '无',
            '與' to '与', '廣' to '广', '闊' to '阔', '見' to '见', '親' to '亲',
            '別' to '别', '離' to '离', '難' to '难', '歡' to '欢', '歲' to '岁',
            '舊' to '旧', '邊' to '边', '島' to '岛', '灣' to '湾'
        )

        internal fun parseStreetVoiceLyrics(rawLyrics: String, isLrc: Boolean): JSONArray {
            val arr = JSONArray()
            if (rawLyrics.isBlank()) return arr

            val unescaped = unescapeHtml(rawLyrics).trim()
            val normalized = unescaped.replace(Regex("""\[(\d{1,3}):(\d{2}):(\d{1,3})\]"""), "[$1:$2.$3]")

            val lrcTagRegex = Regex("""\[(\d{1,3}):(\d{2}(?:\.\d+)?)\]""")
            val offsetRegex = Regex("""^\[offset:\s*([+-]?\d+)\s*\]$""", RegexOption.IGNORE_CASE)
            val metaTagRegex = Regex("""^\[(ti|ar|al|by|offset):.*\]$""", RegexOption.IGNORE_CASE)
            val hasLrcTag = lrcTagRegex.containsMatchIn(normalized)

            var offsetSec = 0.0
            for (rawLine in normalized.lines()) {
                val m = offsetRegex.find(rawLine.trim())
                if (m != null) {
                    offsetSec = (m.groupValues[1].toDoubleOrNull() ?: 0.0) / 1000.0
                    break
                }
            }

            if (isLrc || hasLrcTag) {
                val timedEntries = mutableListOf<Pair<Double, String>>()
                for (rawLine in normalized.lines()) {
                    val trimmed = rawLine.trim()
                    if (trimmed.isBlank() || metaTagRegex.matches(trimmed)) continue

                    val matches = lrcTagRegex.findAll(trimmed).toList()
                    if (matches.isNotEmpty()) {
                        val cleanText = trimmed.replace(lrcTagRegex, "").trim()
                        if (cleanText.isNotBlank()) {
                            for (m in matches) {
                                val min = m.groupValues[1].toDoubleOrNull() ?: 0.0
                                val sec = m.groupValues[2].toDoubleOrNull() ?: 0.0
                                val timeVal = maxOf(0.0, (min * 60.0 + sec) - offsetSec)
                                timedEntries.add(timeVal to cleanText)
                            }
                        }
                    }
                }

                if (timedEntries.isNotEmpty()) {
                    timedEntries.sortBy { it.first }
                    for ((timeSec, text) in timedEntries) {
                        arr.put(JSONObject().apply {
                            put("time", timeSec)
                            put("text", text)
                        })
                    }
                    return arr
                }
            }

            for (line in normalized.lines()) {
                val clean = line.replace(lrcTagRegex, "").trim()
                if (clean.isNotBlank() && !metaTagRegex.matches(clean)) {
                    arr.put(JSONObject().apply {
                        put("time", 0)
                        put("text", clean)
                        put("untimed", true)
                    })
                }
            }
            return arr
        }

        internal fun scoreSongMatch(
            name: String,
            singer: String,
            album: String,
            dur: Int,
            targetTitle: String,
            targetArtist: String,
            targetDuration: Int
        ): Double {
            val cTitleSimp = toSimple(name)
            val cArtistSimp = toSimple(singer)
            val cAlbumSimp = toSimple(album)
            val tTitleSimp = toSimple(targetTitle)
            val tArtistSimp = toSimple(targetArtist)

            var score = 0.0
            val targetAll = "$tTitleSimp $tArtistSimp"
            val candAll = "$cTitleSimp $cAlbumSimp $cArtistSimp"
            for (kw in FORBIDDEN_KEYWORDS) {
                if (candAll.contains(kw) && !targetAll.contains(kw)) {
                    score -= 60.0
                    break
                }
            }

            if (tTitleSimp.isNotBlank()) {
                val cClean = cleanPunctuation(cleanSearchKeyword(cTitleSimp))
                val tClean = cleanPunctuation(cleanSearchKeyword(tTitleSimp))
                if (cClean.isBlank() || tClean.isBlank()) return 0.0

                when {
                    cClean == tClean -> score += 45.0
                    cClean.length >= 2 && tClean.length >= 2 && (cClean.contains(tClean) || tClean.contains(cClean)) -> score += 38.0
                    else -> return 0.0
                }
            } else {
                score += 25.0
            }

            if (tArtistSimp.isNotBlank()) {
                if (cArtistSimp.isBlank()) {
                    score += 10.0
                } else {
                    val sep = Regex("""[/,、&+\s()（）]+|feat\.?|ft\.""", RegexOption.IGNORE_CASE)
                    val cTokens = cArtistSimp.split(sep).map { it.trim() }.filter { it.isNotEmpty() }
                    val tTokens = tArtistSimp.split(sep).map { it.trim() }.filter { it.isNotEmpty() }
                    if (tTokens.isEmpty()) {
                        score += 20.0
                    } else {
                        val matched = tTokens.count { t ->
                            cTokens.any { ct -> t == ct || (t.length >= 2 && (t.contains(ct) || ct.contains(t))) } ||
                                cArtistSimp.contains(t)
                        }
                        if (matched == 0) return 0.0
                        score += 35.0 * (matched.toDouble() / tTokens.size).coerceAtMost(1.0)
                    }
                }
            } else {
                score += 20.0
            }

            if (cAlbumSimp.length > 1) {
                score += 10.0
            }

            if (targetDuration > 0 && dur > 0) {
                val diff = abs(dur - targetDuration)
                score += when {
                    diff <= 4 -> 10.0
                    diff <= 8 -> 5.0
                    diff > 15 -> -80.0
                    diff > 10 -> -25.0
                    else -> 0.0
                }
            }

            return score
        }

        internal fun isSongMatch(
            name: String,
            singer: String,
            dur: Int,
            targetTitle: String,
            targetArtist: String,
            targetDuration: Int
        ): Boolean = scoreSongMatch(name, singer, "", dur, targetTitle, targetArtist, targetDuration) >= 60.0

        internal fun extractJsonPath(root: Any?, pathExpr: String): Any? {
            if (root == null || pathExpr.isBlank()) return null
            var cur: Any? = root
            val segRegex = Regex("""^([^\[\]]+)(?:\[(\d+)\])?$""")
            for (part in pathExpr.split(".")) {
                val match = segRegex.matchEntire(part) ?: return null
                val key = match.groupValues[1]
                val idxStr = match.groupValues[2]

                cur = (cur as? JSONObject)?.opt(key) ?: return null
                if (cur === JSONObject.NULL) return null

                if (idxStr.isNotEmpty()) {
                    val idx = idxStr.toIntOrNull() ?: return null
                    val arr = cur as? JSONArray ?: return null
                    if (idx !in 0 until arr.length()) return null
                    cur = arr.opt(idx)
                    if (cur === JSONObject.NULL) return null
                }
            }
            return cur
        }

        internal fun renderTemplate(tpl: String, song: CandidateSong, urlEncode: Boolean): String {
            val interval = if (song.duration > 0) {
                val min = (song.duration / 60).toString().padStart(2, '0')
                val sec = (song.duration % 60).toString().padStart(2, '0')
                "$min:$sec"
            } else {
                ""
            }
            fun fmt(v: String): String {
                return if (urlEncode) {
                    URLEncoder.encode(v, "UTF-8")
                } else {
                    JSONObject.quote(v).let { it.substring(1, it.length - 1) }
                }
            }
            return tpl
                .replace("{id}", fmt(song.id))
                .replace("{songmid}", fmt(song.id))
                .replace("{hash}", fmt(song.hash.ifBlank { song.id }))
                .replace("{name}", fmt(song.title))
                .replace("{singer}", fmt(song.artist))
                .replace("{album}", fmt(song.album))
                .replace("{interval}", fmt(interval))
        }

        internal fun hasAudioMagicBytes(bytes: ByteArray, length: Int): Boolean {
            if (length < 4) return false
            if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) return true
            if ((bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xE0) == 0xE0) return true
            if (bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
                bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()
            ) return true
            if (bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
                bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
            ) return true
            if (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
            ) return true
            if (length >= 8 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
            ) return true
            return false
        }

        internal fun toSimple(text: String): String {
            if (text.isBlank()) return ""
            val sb = StringBuilder(text.length)
            for (ch in text) {
                sb.append(TRAD_TO_SIMP[ch] ?: ch)
            }
            return sb.toString().lowercase().trim()
        }

        internal fun cleanSearchKeyword(title: String): String {
            val cleaned = title
                .replace(Regex("""\(.*?\)|\[.*?\]|【.*?】|（.*?）"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            return cleaned.ifBlank { title.trim() }
        }

        internal fun cleanPunctuation(text: String): String {
            return text.replace(Regex("""[\s\-_·.,，。、!！?？~～:：/\\&+'"]+"""), "")
        }

        internal fun unescapeHtml(raw: String): String {
            if (raw.isEmpty()) return raw
            return raw
                .replace("&amp;", "&")
                .replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&quot;", "\"")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&nbsp;", " ")
        }
    }

    private val appContext = context.applicationContext
    private val syncManager = SourceSyncManager(appContext)
    private val initMutex = Mutex()
    private val rankingMutex = Mutex()

    @Volatile
    private var initialized = false

    @Volatile
    private var endpoints: List<SourceEndpoint> = emptyList()

    private val runtimeLatencies = ConcurrentHashMap<String, Int>()
    private val lyricCache = object : LinkedHashMap<String, Pair<Long, String>>(LYRIC_CACHE_MAX_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, String>>?): Boolean {
            return size > LYRIC_CACHE_MAX_SIZE
        }
    }

    private var cachedRankingJson: String? = null
    private var lastRankingTime: Long = 0L

    suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            endpoints = syncManager.loadEndpoints()
            LocalAudioProxy.start()
            initialized = true
        }
    }

    suspend fun syncSources(force: Boolean = false) {
        ensureInitialized()
        val updated = syncManager.syncIfNeeded(force)
        if (updated) {
            endpoints = syncManager.loadEndpoints()
            rankingMutex.withLock {
                cachedRankingJson = null
                lastRankingTime = 0L
            }
        }
    }

    suspend fun resolve(
        title: String,
        artist: String,
        album: String,
        duration: Int,
        platform: String = "",
        songId: String = "",
        forceRefresh: Boolean = false
    ): ResolveResult? = withContext(Dispatchers.IO) {
        // 前端音频失败触发的自愈重试直接放行至云端兜底，避免端侧循环命中同一失效链接
        if (forceRefresh) return@withContext null

        val t0 = System.currentTimeMillis()
        val normPlat = normalizePlatform(platform)

        // 0. 街声独立直通分支
        if (normPlat == "streetvoice") {
            val sid = songId.trim()
            if (sid.isEmpty() || !sid.all { it.isDigit() }) return@withContext null
            ensureInitialized()
            val svRes = withTimeoutOrNull(RESOLVE_BUDGET_MS) {
                resolveStreetVoice(sid)
            } ?: return@withContext null
            val proxiedUrl = if (!svRes.url.isNullOrBlank()) {
                LocalAudioProxy.buildProxyUrl(svRes.url)
            } else {
                svRes.url
            }
            return@withContext svRes.copy(url = proxiedUrl)
        }

        if (title.isBlank() && (normPlat.isBlank() || songId.isBlank())) return@withContext null

        try {
            ensureInitialized()
            val currentEndpoints = endpoints
            if (currentEndpoints.isEmpty()) return@withContext null

            return@withContext withTimeoutOrNull(RESOLVE_BUDGET_MS) {
                // 1. 已有确切国内平台与 ID 时，优先直取对应平台的 id 端点
                val cleanId = songId.trim()
                if (normPlat in setOf("kw", "kg", "wy", "tx", "mg") && cleanId.isNotEmpty()) {
                    val directCandidate = CandidateSong(
                        platform = normPlat,
                        id = cleanId,
                        hash = cleanId,
                        title = title,
                        artist = artist,
                        album = album,
                        duration = duration,
                        score = 100.0
                    )
                    val directHit = probeEndpointsForCandidate(directCandidate, currentEndpoints, t0)
                    if (directHit != null) return@withTimeoutOrNull directHit
                }

                if (title.isBlank()) return@withTimeoutOrNull null

                // 2. 五大平台并发检索并按多维打分排序
                val candidates = searchCandidates(title, artist, duration)
                if (candidates.isEmpty()) {
                    Log.d(TAG, "未在各平台搜到匹配歌曲: $title - $artist")
                    return@withTimeoutOrNull null
                }

                for (cand in candidates.take(4)) {
                    val hit = probeEndpointsForCandidate(cand, currentEndpoints, t0)
                    if (hit != null) return@withTimeoutOrNull hit
                }
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "本地解析异常，转入云端兜底: ${e.message}")
            return@withContext null
        }
    }

    private suspend fun probeEndpointsForCandidate(
        cand: CandidateSong,
        allEndpoints: List<SourceEndpoint>,
        startMs: Long
    ): ResolveResult? {
        val matchedEndpoints = allEndpoints
            .filter { it.platform == cand.platform }
            .sortedWith(
                compareBy(
                    { it.matchMode != "id" },
                    { runtimeLatencies[it.id] ?: it.sampleLatencyMs }
                )
            )

        for (ep in matchedEndpoints) {
            if (!isEndpointCompatible(ep, cand)) continue
            val directUrl = extractStreamUrl(ep, cand) ?: continue
            val verified = verifyAudioStream(directUrl)
            if (verified.ok && verified.finalUrl.isNotBlank()) {
                val cost = System.currentTimeMillis() - startMs
                val proxiedUrl = LocalAudioProxy.buildProxyUrl(verified.finalUrl)
                Log.i(TAG, "✓ 端侧直链解析成功 (${cost}ms) [${cand.platform}]: ${verified.finalUrl}")
                return ResolveResult(
                    success = true,
                    url = proxiedUrl,
                    sourceName = "端侧极速 · ${ep.name}",
                    costMs = cost,
                    bytes = verified.bytes
                )
            }
        }
        return null
    }

    private fun isEndpointCompatible(ep: SourceEndpoint, cand: CandidateSong): Boolean {
        if (ep.matchMode == "search") return cand.title.isNotBlank()
        if (cand.id.isBlank()) return false
        return when (cand.platform) {
            "kw", "wy" -> cand.id.all { it.isDigit() }
            "kg" -> cand.hash.length >= 16 || cand.id.length >= 16
            else -> true
        }
    }

    /**
     * 街声双域名真·并发竞速（Fastest-Wins）：
     * 使用可取消的 executeCancellable，胜出瞬间立即 cancel 慢路底层 TCP 请求
     */
    private suspend fun resolveStreetVoice(songId: String): ResolveResult? = coroutineScope {
        val domains = listOf("www.streetvoice.cn", "streetvoice.com")
        val resultChannel = Channel<ResolveResult?>(domains.size)

        val jobs = domains.map { domain ->
            launch(Dispatchers.IO) {
                val res = fetchStreetVoiceFromDomain(domain, songId)
                resultChannel.send(res)
            }
        }

        var winner: ResolveResult? = null
        repeat(domains.size) {
            val candidate = resultChannel.receive()
            if (candidate != null && winner == null) {
                winner = candidate
                jobs.forEach { it.cancel() }
                return@coroutineScope winner
            }
        }
        winner
    }

    private suspend fun fetchStreetVoiceFromDomain(domain: String, songId: String): ResolveResult? = coroutineScope {
        val t0 = System.currentTimeMillis()
        try {
            val hlsUrl = "https://$domain/api/v5/song/$songId/hls/file/"

            val hlsDeferred = async(Dispatchers.IO) {
                val req = Request.Builder()
                    .url(hlsUrl)
                    .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                    .header("User-Agent", UA_DESKTOP)
                    .header("Referer", "https://$domain/")
                    .header("Origin", "https://$domain")
                    .build()
                HttpClients.apiClient.executeCancellable(req).use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        JSONObject(body).optString("file")
                    } else {
                        null
                    }
                }
            }

            val detailDeferred = async(Dispatchers.IO) {
                fetchLyricsArrayFromDomain(domain, songId)
            }

            val file = hlsDeferred.await()
            if (file.isNullOrBlank() || !file.contains(".m3u8")) {
                detailDeferred.cancel()
                return@coroutineScope null
            }

            val lyricsArray = withTimeoutOrNull(1500L) {
                detailDeferred.await()
            }
            if (!detailDeferred.isCompleted) {
                detailDeferred.cancel()
            }

            if (lyricsArray != null && lyricsArray.length() > 0) {
                synchronized(lyricCache) {
                    lyricCache[songId] = System.currentTimeMillis() to lyricsArray.toString()
                }
            }
            val cost = System.currentTimeMillis() - t0
            val isDomestic = domain.contains(".cn")
            val qualityTag = if (isDomestic) "96k" else "192k"
            val sourceName = if (isDomestic) "街声官方 (国内节点·$qualityTag)" else "街声官方 (国际节点·$qualityTag)"
            Log.i(TAG, "✓ 街声并发竞速胜出 ($sourceName, ${cost}ms)")
            return@coroutineScope ResolveResult(
                success = true,
                url = file,
                sourceName = sourceName,
                costMs = cost,
                lyrics = lyricsArray
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchLyricsArrayFromDomain(domain: String, songId: String): JSONArray? {
        return try {
            val url = "https://$domain/api/v5/song/$songId/"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA_DESKTOP)
                .header("Referer", "https://$domain/")
                .build()
            HttpClients.apiClient.executeCancellable(req).use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val json = JSONObject(body)
                val rawLyrics = json.optString("lyrics")
                val isLrc = json.optBoolean("lyrics_is_lrc", false)
                parseStreetVoiceLyrics(rawLyrics, isLrc)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 单独获取街声歌词（优先命中内存缓存，未命中则双域名真并发竞速且忽略空数组）
     */
    suspend fun fetchStreetVoiceLyrics(songId: String): String? = withContext(Dispatchers.IO) {
        val sid = songId.trim()
        if (sid.isEmpty() || !sid.all { it.isDigit() }) return@withContext null

        val cached = synchronized(lyricCache) { lyricCache[sid] }
        if (cached != null && (System.currentTimeMillis() - cached.first) < LYRIC_CACHE_TTL_MS) {
            return@withContext cached.second
        }

        val domains = listOf("www.streetvoice.cn", "streetvoice.com")
        val resultChannel = Channel<JSONArray?>(domains.size)

        val jobs = domains.map { domain ->
            launch(Dispatchers.IO) {
                val arr = fetchLyricsArrayFromDomain(domain, sid)
                resultChannel.send(arr)
            }
        }

        var fallbackEmpty: String? = null
        repeat(domains.size) {
            val candidate = resultChannel.receive()
            if (candidate != null) {
                val jsonStr = candidate.toString()
                if (candidate.length() > 0) {
                    jobs.forEach { it.cancel() }
                    synchronized(lyricCache) {
                        lyricCache[sid] = System.currentTimeMillis() to jsonStr
                    }
                    return@withContext jsonStr
                } else if (fallbackEmpty == null) {
                    fallbackEmpty = jsonStr
                }
            }
        }
        fallbackEmpty
    }

    /**
     * 为前端提供手机端本机实测的音源健康度与延迟清单（严格真实失败上报）
     */
    suspend fun getSourcesRanking(): String = withContext(Dispatchers.IO) {
        ensureInitialized()
        val now = System.currentTimeMillis()
        rankingMutex.withLock {
            val cached = cachedRankingJson
            if (cached != null && (now - lastRankingTime) < 30_000L) {
                return@withContext cached
            }
        }

        val currentEndpoints = endpoints
        val svEntry = measureStreetVoiceHealth()
        val epEntries = coroutineScope {
            currentEndpoints.map { ep ->
                async {
                    val lat = measureEndpointLatency(ep)
                    val ok = lat in 1.0..4999.9
                    val roundedLat = if (ok) maxOf(1L, kotlin.math.round(lat).toLong()) else 9999L
                    if (ok) {
                        runtimeLatencies[ep.id] = roundedLat.toInt()
                    }
                    JSONObject().apply {
                        put("id", ep.id)
                        put("name", ep.name)
                        put("platform", ep.platform)
                        put("type", "${ep.platform.uppercase()} · 端侧直连")
                        put("status", if (ok) "ok" else "failed")
                        put("latency_ms", roundedLat)
                        put("success_count", if (ok) 1 else 0)
                    }
                }
            }.map { it.await() }
        }

        val sortedEndpoints = epEntries.sortedWith(
            compareBy<JSONObject> { it.optString("status") != "ok" }
                .thenBy { it.optLong("latency_ms", 9999L) }
        )

        val isoTime = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(now))

        val arr = JSONArray().apply {
            put(svEntry)
            sortedEndpoints.forEach { put(it) }
        }

        val root = JSONObject().apply {
            put("tested_at", isoTime)
            put("updated_at", isoTime)
            put("sources", arr)
        }

        val jsonStr = root.toString()
        rankingMutex.withLock {
            cachedRankingJson = jsonStr
            lastRankingTime = now
        }
        jsonStr
    }

    private suspend fun measureStreetVoiceHealth(): JSONObject = coroutineScope {
        val domains = listOf("www.streetvoice.cn" to "96k", "streetvoice.com" to "192k")
        val ch = Channel<Triple<String, String, Long>?>(domains.size)
        val jobs = domains.map { (domain, bitrate) ->
            launch(Dispatchers.IO) {
                val t0 = System.currentTimeMillis()
                try {
                    val req = Request.Builder()
                        .url("https://$domain/api/v5/song/123688/hls/file/")
                        .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                        .header("User-Agent", UA_DESKTOP)
                        .header("Referer", "https://$domain/")
                        .build()
                    HttpClients.apiClient.executeCancellable(req).use { resp ->
                        val body = if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                        if (resp.isSuccessful && body.contains(".m3u8")) {
                            val rtt = maxOf(1L, System.currentTimeMillis() - t0)
                            ch.send(Triple(domain, bitrate, rtt))
                            return@launch
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                ch.send(null)
            }
        }

        var win: Triple<String, String, Long>? = null
        repeat(domains.size) {
            val item = ch.receive()
            if (item != null && win == null) {
                win = item
                jobs.forEach { it.cancel() }
                return@coroutineScope buildSvHealthJson(item.first, item.second, item.third, ok = true)
            }
        }
        buildSvHealthJson("www.streetvoice.cn", "96k", 9999L, ok = false)
    }

    private fun buildSvHealthJson(domain: String, bitrate: String, latencyMs: Long, ok: Boolean): JSONObject {
        val nodeTag = if (domain.contains(".cn")) ".cn" else ".com"
        return JSONObject().apply {
            put("id", "sv_official")
            put("name", if (ok) "街声官方双线竞速 ($bitrate · $nodeTag)" else "街声官方双线竞速")
            put("platform", "streetvoice")
            put("type", "STREETVOICE · 独立音乐直通通道")
            put("status", if (ok) "ok" else "failed")
            put("latency_ms", if (ok) latencyMs else 9999L)
            put("success_count", if (ok) 1 else 0)
        }
    }

    private suspend fun measureEndpointLatency(ep: SourceEndpoint): Double {
        val t0 = System.currentTimeMillis()
        try {
            val schemeEnd = ep.urlTemplate.indexOf("://")
            if (schemeEnd <= 0) return 9999.0
            val authorityEnd = ep.urlTemplate.indexOfAny(charArrayOf('/', '?', '#'), schemeEnd + 3)
            val basePing = if (authorityEnd == -1) ep.urlTemplate else ep.urlTemplate.substring(0, authorityEnd)
            val uri = URI(basePing)
            val host = uri.host ?: return 9999.0
            val portSuffix = if (uri.port > 0) ":${uri.port}" else ""
            val pingUrl = "${uri.scheme}://$host$portSuffix/"

            val req = Request.Builder()
                .url(pingUrl)
                .head()
                .header("User-Agent", UA_DESKTOP)
                .build()
            HttpClients.apiClient.executeCancellable(req).use { resp ->
                if (resp.code in 200..399 || resp.code == 405) {
                    return maxOf(1.0, (System.currentTimeMillis() - t0).toDouble())
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return 9999.0
    }

    private suspend fun searchCandidates(title: String, artist: String, duration: Int): List<CandidateSong> = coroutineScope {
        val cleanTitle = cleanSearchKeyword(title)
        val query = "$cleanTitle $artist".trim()

        val kwDeferred = async { searchKuwo(query, title, artist, duration) }
        val kgDeferred = async { searchKugou(query, title, artist, duration) }
        val wyDeferred = async { searchNetease(query, title, artist, duration) }
        val txDeferred = async { searchQq(query, title, artist, duration) }
        val mgDeferred = async { searchMigu(query, title, artist, duration) }

        val combined = mutableListOf<CandidateSong>()
        combined.addAll(kwDeferred.await())
        combined.addAll(wyDeferred.await())
        combined.addAll(kgDeferred.await())
        combined.addAll(txDeferred.await())
        combined.addAll(mgDeferred.await())

        combined.sortedByDescending { it.score }
    }

    private suspend fun searchKuwo(
        query: String,
        targetTitle: String,
        targetArtist: String,
        targetDuration: Int
    ): List<CandidateSong> {
        val res = mutableListOf<CandidateSong>()
        try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = "https://search.kuwo.cn/r.s?client=kt&all=$encodedQuery&pn=0&rn=5&uid=794762528&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newsearch=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1"
            val req = Request.Builder().url(url).header("User-Agent", "okhttp/3.10.0").build()
            HttpClients.apiClient.executeCancellable(req).use { resp ->
                if (!resp.isSuccessful) return res
                val body = resp.body?.string() ?: return res
                val json = JSONObject(body)
                val list = json.optJSONArray("abslist") ?: return res
                for (i in 0 until list.length()) {
                    val item = list.getJSONObject(i)
                    val name = unescapeHtml(item.optString("SONGNAME"))
                    val singer = unescapeHtml(item.optString("ARTIST"))
                    val album = unescapeHtml(item.optString("ALBUM"))
                    val dur = item.optInt("DURATION", 0)
                    val id = item.optString("MUSICRID").replace("MUSIC_", "").trim()
                    if (id.isNotBlank()) {
                        val score = scoreSongMatch(name, singer, album, dur, targetTitle, targetArtist, targetDuration)
                        if (score >= 60.0) {
                            res.add(CandidateSong("kw", id, "", name, singer, album, dur, score))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return res
    }

    private suspend fun searchKugou(
        query: String,
        targetTitle: String,
        targetArtist: String,
        targetDuration: Int
    ): List<CandidateSong> {
        val res = mutableListOf<CandidateSong>()
        try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = "https://songsearch.kugou.com/song_search_v2?keyword=$encodedQuery&page=1&pagesize=5&filter=2&iscorrection=1"
            val req = Request.Builder().url(url).header("User-Agent", UA_DESKTOP).build()
            HttpClients.apiClient.executeCancellable(req).use { resp ->
                if (!resp.isSuccessful) return res
                val body = resp.body?.string() ?: return res
                val json = JSONObject(body)
                val list = json.optJSONObject("data")?.optJSONArray("lists") ?: return res
                val tagRegex = Regex("<.*?>")
                for (i in 0 until list.length()) {
                    val item = list.getJSONObject(i)
                    val name = unescapeHtml(item.optString("SongName").replace(tagRegex, "").trim())
                    val singer = unescapeHtml(item.optString("SingerName").replace(tagRegex, "").trim())
                    val album = unescapeHtml(item.optString("AlbumName").replace(tagRegex, "").trim())
                    val dur = item.optInt("Duration", 0)
                    val hash = item.optString("FileHash").trim()
                    if (hash.isNotBlank()) {
                        val score = scoreSongMatch(name, singer, album, dur, targetTitle, targetArtist, targetDuration)
                        if (score >= 60.0) {
                            res.add(CandidateSong("kg", hash, hash, name, singer, album, dur, score))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return res
    }

    private suspend fun searchNetease(
        query: String,
        targetTitle: String,
        targetArtist: String,
        targetDuration: Int
    ): List<CandidateSong> {
        val res = mutableListOf<CandidateSong>()
        try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = "https://music.163.com/api/search/get?s=$encodedQuery&type=1&offset=0&limit=5"
            val req = Request.Builder().url(url).header("User-Agent", UA_DESKTOP).build()
            HttpClients.apiClient.executeCancellable(req).use { resp ->
                if (!resp.isSuccessful) return res
                val body = resp.body?.string() ?: return res
                val json = JSONObject(body)
                val list = json.optJSONObject("result")?.optJSONArray("songs") ?: return res
                for (i in 0 until list.length()) {
                    val item = list.getJSONObject(i)
                    val name = item.optString("name")
                    val artistsArr = item.optJSONArray("artists")
                    val singer = if (artistsArr != null) {
                        (0 until artistsArr.length())
                            .mapNotNull { idx -> artistsArr.optJSONObject(idx)?.optString("name")?.takeIf { it.isNotBlank() } }
                            .joinToString("/")
                    } else ""
                    val album = item.optJSONObject("album")?.optString("name") ?: ""
                    val dur = item.optInt("duration", 0) / 1000
                    val id = item.optLong("id", 0).toString()
                    if (id != "0") {
                        val score = scoreSongMatch(name, singer, album, dur, targetTitle, targetArtist, targetDuration)
                        if (score >= 60.0) {
                            res.add(CandidateSong("wy", id, "", name, singer, album, dur, score))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return res
    }

    private suspend fun searchQq(
        query: String,
        targetTitle: String,
        targetArtist: String,
        targetDuration: Int
    ): List<CandidateSong> {
        val res = mutableListOf<CandidateSong>()
        try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?p=1&n=5&w=$encodedQuery&format=json"
            val req = Request.Builder().url(url).header("User-Agent", UA_DESKTOP).build()
            HttpClients.apiClient.executeCancellable(req).use { resp ->
                if (!resp.isSuccessful) return res
                val body = resp.body?.string() ?: return res
                val json = JSONObject(body)
                val list = json.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") ?: return res
                for (i in 0 until list.length()) {
                    val item = list.getJSONObject(i)
                    val name = item.optString("songname")
                    val singerArr = item.optJSONArray("singer")
                    val singer = if (singerArr != null) {
                        (0 until singerArr.length())
                            .mapNotNull { idx -> singerArr.optJSONObject(idx)?.optString("name")?.takeIf { it.isNotBlank() } }
                            .joinToString("/")
                    } else ""
                    val album = item.optString("albumname")
                    val dur = item.optInt("interval", 0)
                    val smid = item.optString("songmid").trim()
                    if (smid.isNotBlank()) {
                        val score = scoreSongMatch(name, singer, album, dur, targetTitle, targetArtist, targetDuration)
                        if (score >= 60.0) {
                            res.add(CandidateSong("tx", smid, smid, name, singer, album, dur, score))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return res
    }

    private suspend fun searchMigu(
        query: String,
        targetTitle: String,
        targetArtist: String,
        targetDuration: Int
    ): List<CandidateSong> {
        val res = mutableListOf<CandidateSong>()
        try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = "https://pd.musicapp.migu.cn/MIGUM2.0/v1.0/content/search_all.do?runmode=prod&text=$encodedQuery&pageNo=1&pageSize=5&searchSwitch=%7B%22song%22%3A1%7D"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA_DESKTOP)
                .header("channel", "0146951")
                .build()
            HttpClients.apiClient.executeCancellable(req).use { resp ->
                if (!resp.isSuccessful) return res
                val body = resp.body?.string() ?: return res
                val json = JSONObject(body)
                val list = json.optJSONObject("songResultData")?.optJSONArray("result") ?: return res
                for (i in 0 until list.length()) {
                    val item = list.getJSONObject(i)
                    val name = item.optString("name").trim()
                    val singerArr = item.optJSONArray("singers")
                    val singer = if (singerArr != null) {
                        (0 until singerArr.length())
                            .mapNotNull { idx -> singerArr.optJSONObject(idx)?.optString("name")?.takeIf { it.isNotBlank() } }
                            .joinToString("/")
                    } else ""
                    val album = item.optJSONArray("albums")?.optJSONObject(0)?.optString("name") ?: ""
                    val dur = item.optInt("interval", 0)
                    val cid = item.optString("copyrightId").ifBlank { item.optString("id") }.trim()
                    if (cid.isNotBlank()) {
                        val score = scoreSongMatch(name, singer, album, dur, targetTitle, targetArtist, targetDuration)
                        if (score >= 60.0) {
                            res.add(CandidateSong("mg", cid, cid, name, singer, album, dur, score))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return res
    }

    private suspend fun extractStreamUrl(endpoint: SourceEndpoint, song: CandidateSong): String? {
        try {
            val finalUrl = renderTemplate(endpoint.urlTemplate, song, urlEncode = true)
            if (!HttpClients.isPublicHttpUrl(finalUrl, resolveDns = false)) return null

            if (endpoint.type == "redirect") {
                return finalUrl
            }

            val reqBuilder = Request.Builder().url(finalUrl)
            endpoint.headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            if (endpoint.method == "POST") {
                val contentTypeHeader = endpoint.headers.entries
                    .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                    ?.value?.lowercase().orEmpty()
                val rawTpl = endpoint.bodyTemplate.orEmpty()
                val isJsonBody = contentTypeHeader.contains("application/json") || rawTpl.trimStart().startsWith("{")
                val bodyStr = renderTemplate(rawTpl, song, urlEncode = !isJsonBody)
                val mediaType = if (isJsonBody) JSON_MEDIA_TYPE else FORM_MEDIA_TYPE
                reqBuilder.post(bodyStr.toRequestBody(mediaType))
            }

            HttpClients.apiClient.executeCancellable(reqBuilder.build()).use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val parsed = JSONTokener(body).nextValue()

                // 搜索型或带元信息字段端点：校验返回歌名与歌手，拦截翻唱与错曲
                if (song.title.isNotBlank() && (endpoint.matchMode == "search" || endpoint.metaFields.isNotEmpty())) {
                    val titlePath = endpoint.metaFields["title"]
                    val artistPath = endpoint.metaFields["artist"]
                    val retTitle = titlePath?.let { extractJsonPath(parsed, it)?.toString() }.orEmpty()
                    val retArtist = artistPath?.let { extractJsonPath(parsed, it)?.toString() }.orEmpty()
                    if (endpoint.matchMode == "search" || retTitle.isNotBlank()) {
                        val effectiveTargetArtist = if (endpoint.matchMode == "search" || retArtist.isNotBlank()) song.artist else ""
                        if (!isSongMatch(retTitle, retArtist, 0, song.title, effectiveTargetArtist, 0)) {
                            return null
                        }
                    }
                }

                val extracted = extractJsonPath(parsed, endpoint.responseExtractor)?.toString()?.trim()
                    ?: parseFallbackUrlFromJson(parsed)
                    ?: return null
                val fullUrl = endpoint.urlPrefix + extracted
                return fullUrl.takeIf { HttpClients.isPublicHttpUrl(it, resolveDns = false) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return null
    }

    private fun parseFallbackUrlFromJson(root: Any?): String? {
        val obj = root as? JSONObject ?: return null
        val direct = obj.optString("url")
        if (direct.startsWith("http")) return direct
        val dataObj = obj.optJSONObject("data")
        val nested = dataObj?.optString("url")
        if (!nested.isNullOrBlank() && nested.startsWith("http")) return nested
        return null
    }

    private suspend fun verifyAudioStream(url: String): VerifiedStream {
        try {
            val req = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-1024")
                .header("User-Agent", UA_DESKTOP)
                .build()
            HttpClients.apiClient.executeCancellable(req).use { resp ->
                val code = resp.code
                val finalUrl = resp.request.url.toString()
                if (!HttpClients.isPublicHttpUrl(finalUrl, resolveDns = true)) {
                    return VerifiedStream(false)
                }
                if (finalUrl.contains("588957081") || finalUrl.contains("music.163.com/404")) {
                    return VerifiedStream(false)
                }

                if (code == 200 || code == 206) {
                    val contentType = resp.header("Content-Type")?.lowercase() ?: ""
                    val isPlaylist = finalUrl.substringBefore('?').lowercase().endsWith(".m3u8") ||
                        contentType.contains("mpegurl")

                    if (contentType.contains("text/html") ||
                        contentType.contains("application/json") ||
                        contentType.contains("application/xml") ||
                        contentType.contains("text/xml") ||
                        (!isPlaylist && contentType.contains("text/plain"))
                    ) {
                        return VerifiedStream(false)
                    }

                    val contentRange = resp.header("Content-Range")
                    val totalLen: Long? = when {
                        contentRange.isNullOrBlank() -> null
                        contentRange.endsWith("/*") -> null
                        else -> Regex("""bytes\s+\d+-\d+/(\d+)""").find(contentRange)?.groupValues?.get(1)?.toLongOrNull()
                    }

                    val len = when {
                        totalLen != null -> totalLen
                        contentRange?.endsWith("/*") == true -> 0L
                        else -> resp.header("Content-Length")?.toLongOrNull() ?: 0L
                    }

                    if (len in FAKE_AUDIO_LENGTHS) return VerifiedStream(false)
                    if (!isPlaylist && len in 1 until MIN_FULL_AUDIO_BYTES) {
                        return VerifiedStream(false)
                    }

                    // 长度未知或流式 chunked 时读取首包嗅探音频魔数 / M3U8 头
                    val prefix = ByteArray(512)
                    val stream = resp.body?.byteStream()
                    var readTotal = 0
                    if (stream != null) {
                        while (readTotal < prefix.size) {
                            val n = stream.read(prefix, readTotal, prefix.size - readTotal)
                            if (n <= 0) break
                            readTotal += n
                        }
                    }
                    if (readTotal <= 0) return VerifiedStream(false)

                    if (len == 0L) {
                        val validMagic = if (isPlaylist) {
                            String(prefix, 0, readTotal, Charsets.UTF_8).trimStart().startsWith("#EXTM3U")
                        } else {
                            hasAudioMagicBytes(prefix, readTotal)
                        }
                        if (!validMagic) return VerifiedStream(false)
                    }

                    return VerifiedStream(true, finalUrl = finalUrl, bytes = len)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return VerifiedStream(false)
    }

    private fun normalizePlatform(platform: String): String {
        return when (platform.trim().lowercase()) {
            "sv", "streetvoice" -> "streetvoice"
            "qq", "tx" -> "tx"
            "netease", "wy" -> "wy"
            "kuwo", "kw" -> "kw"
            "kugou", "kg" -> "kg"
            "migu", "mg" -> "mg"
            else -> platform.trim().lowercase()
        }
    }
}
