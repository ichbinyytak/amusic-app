package com.amusic.app.resolver

import com.amusic.app.bridge.AmusicWebBridge
import com.amusic.app.ui.ServerConfigDialog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolverAndSecurityTest {

    @Test
    fun strictPrivateHostRejectsPrefixSpoofDomains() {
        assertTrue(AmusicWebBridge.isStrictLocalOrPrivateHost("https://192.168.1.10:8088"))
        assertTrue(AmusicWebBridge.isStrictLocalOrPrivateHost("https://10.0.0.5/"))
        assertTrue(AmusicWebBridge.isStrictLocalOrPrivateHost("https://172.16.0.1:8443"))
        assertTrue(AmusicWebBridge.isStrictLocalOrPrivateHost("https://localhost:8088"))
        assertTrue(AmusicWebBridge.isStrictLocalOrPrivateHost("https://127.0.0.1:8088"))

        // 防止公网域名利用 10. / 192.168. / 172.16. 前缀绕过 SSL 校验
        assertFalse(AmusicWebBridge.isStrictLocalOrPrivateHost("https://10.attacker.com"))
        assertFalse(AmusicWebBridge.isStrictLocalOrPrivateHost("https://192.168.evil.org"))
        assertFalse(AmusicWebBridge.isStrictLocalOrPrivateHost("https://172.16.0.1.nip.io"))
        assertFalse(AmusicWebBridge.isStrictLocalOrPrivateHost("https://172.32.0.1"))
    }

    @Test
    fun serverConfigDialogValidatesAndNormalizesUrls() {
        assertEquals("http://192.168.1.5:8088", ServerConfigDialog.normalizeAndValidateServerUrl("192.168.1.5:8088/"))
        assertEquals("http://amusic.hefang.fun", ServerConfigDialog.normalizeAndValidateServerUrl("HTTP://amusic.hefang.fun/"))
        assertEquals("https://music.example.com", ServerConfigDialog.normalizeAndValidateServerUrl("https://music.example.com"))

        assertNull(ServerConfigDialog.normalizeAndValidateServerUrl(""))
        assertNull(ServerConfigDialog.normalizeAndValidateServerUrl("   "))
        assertNull(ServerConfigDialog.normalizeAndValidateServerUrl("javascript:alert(1)"))
        assertNull(ServerConfigDialog.normalizeAndValidateServerUrl("file:///etc/passwd"))
        assertNull(ServerConfigDialog.normalizeAndValidateServerUrl("http://"))
        assertNull(ServerConfigDialog.normalizeAndValidateServerUrl("http://bad host.com"))
    }

    @Test
    fun extractJsonPathSupportsFlatNestedAndArrayIndexedPaths() {
        val json = JSONObject(
            """
            {
              "song_play_url": "https://cdn.example/1.mp3",
              "data": {
                "vipmusic": {"url": "https://cdn.example/2.mp3"},
                "authors": [{"author_name": "Artist A"}]
              }
            }
            """.trimIndent()
        )
        assertEquals("https://cdn.example/1.mp3", LocalResolver.extractJsonPath(json, "song_play_url"))
        assertEquals("https://cdn.example/2.mp3", LocalResolver.extractJsonPath(json, "data.vipmusic.url"))
        assertEquals("Artist A", LocalResolver.extractJsonPath(json, "data.authors[0].author_name"))
        assertNull(LocalResolver.extractJsonPath(json, "data.authors[5].author_name"))
    }

    @Test
    fun renderTemplateRespectsUrlEncodingVsJsonEscaping() {
        val cand = CandidateSong("tx", "mid1", "hash1", "Hello \"World\"", "A/B", "Alb", 200)
        val urlOut = LocalResolver.renderTemplate("https://api.example/s?q={name}&t={interval}", cand, urlEncode = true)
        assertTrue(urlOut.contains("t=03%3A20"))
        assertTrue(urlOut.contains("Hello+%22World%22"))

        val jsonOut = LocalResolver.renderTemplate("""{"title":"{name}","interval":"{interval}"}""", cand, urlEncode = false)
        val parsed = JSONObject(jsonOut)
        assertEquals("""Hello "World"""", parsed.getString("title"))
        assertEquals("03:20", parsed.getString("interval"))
    }

    @Test
    fun parseStreetVoiceLyricsHandlesEntitiesColonFormatOffsetAndMetaTags() {
        val raw = """
            [ti:Test &amp; Song]
            [ar:Singer]
            [offset:500]
            [00:10:50]First &apos;line&apos;
            [00:20.00][01:05.25]Chorus line
        """.trimIndent()

        val parsed = LocalResolver.parseStreetVoiceLyrics(raw, isLrc = true)
        assertEquals(3, parsed.length())
        assertEquals(10.0, parsed.getJSONObject(0).getDouble("time"), 0.01)
        assertEquals("First 'line'", parsed.getJSONObject(0).getString("text"))
        assertEquals(19.5, parsed.getJSONObject(1).getDouble("time"), 0.01)
        assertEquals("Chorus line", parsed.getJSONObject(1).getString("text"))
        assertEquals(64.75, parsed.getJSONObject(2).getDouble("time"), 0.01)
    }

    @Test
    fun songMatchRejectsCoversAndHandlesTraditionalCharactersAndBrackets() {
        assertTrue(LocalResolver.isSongMatch("海闊天空 (Remastered)", "Beyond", 326, "海阔天空", "Beyond", 325))
        assertFalse(LocalResolver.isSongMatch("海阔天空 (Live翻唱版)", "某主播", 326, "海阔天空", "Beyond", 326))
        assertFalse(LocalResolver.isSongMatch("海阔天空 (DJ Remix)", "Beyond", 326, "海阔天空", "Beyond", 326))
    }

    @Test
    fun audioMagicBytesDetectsValidHeadersAndRejectsHtml() {
        val flac = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte(), 0, 0)
        val mp4 = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val html = "<html><body>403</body></html>".toByteArray()

        assertTrue(LocalResolver.hasAudioMagicBytes(flac, flac.size))
        assertTrue(LocalResolver.hasAudioMagicBytes(mp4, mp4.size))
        assertFalse(LocalResolver.hasAudioMagicBytes(html, html.size))
    }

    @Test
    fun sourceSyncParseEndpointsFiltersFailedPrivateAndParsesNullBodyCorrectly() {
        val raw = """
            {
              "endpoints": [
                {
                  "id": "good_1",
                  "name": "Good",
                  "platform": "tx",
                  "matchMode": "id",
                  "method": "GET",
                  "urlTemplate": "https://api.example.com/song?id={id}",
                  "bodyTemplate": null,
                  "responseExtractor": "song_play_url",
                  "metaFields": {"title": "song_name"},
                  "verifiedStatus": "ok"
                },
                {
                  "id": "dead_1",
                  "platform": "kw",
                  "urlTemplate": "https://dead.example.com/{id}",
                  "verifiedStatus": "failed"
                },
                {
                  "id": "ssrf_1",
                  "platform": "kw",
                  "urlTemplate": "http://127.0.0.1:8080/internal/{id}",
                  "verifiedStatus": "ok"
                }
              ]
            }
        """.trimIndent()

        val endpoints = SourceSyncManager.parseEndpoints(raw)
        assertEquals(1, endpoints.size)
        assertEquals("good_1", endpoints[0].id)
        assertNull(endpoints[0].bodyTemplate)
        assertEquals("song_play_url", endpoints[0].responseExtractor)
        assertEquals("song_name", endpoints[0].metaFields["title"])
    }
}
