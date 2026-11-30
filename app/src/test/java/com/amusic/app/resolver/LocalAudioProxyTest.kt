package com.amusic.app.resolver

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class LocalAudioProxyTest {

    @Test
    fun rewriteM3u8WrapsSegmentsAndKeyUrisThroughProxyRewriter() {
        val manifest = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-KEY:METHOD=AES-128,URI="keys/enc.key"
            #EXTINF:10.0,
            seg_000.ts
            #EXTINF:10.0,
            /cdn/seg_001.ts?token=abc
            https://other.cdn.example/seg_002.ts
        """.trimIndent()

        val rewritten = LocalAudioProxy.rewriteM3u8(
            manifest,
            "https://hls.streetvoice.cn/v2/track/123/playlist.m3u8?exp=999",
            urlRewriter = { resolved -> "http://127.0.0.1:9999/stream?token=tok&url=${java.net.URLEncoder.encode(resolved, "UTF-8")}" }
        )

        assertTrue(rewritten.contains("""URI="http://127.0.0.1:9999/stream?token=tok&url=https%3A%2F%2Fhls.streetvoice.cn%2Fv2%2Ftrack%2F123%2Fkeys%2Fenc.key""""))
        assertTrue(rewritten.contains("http://127.0.0.1:9999/stream?token=tok&url=https%3A%2F%2Fhls.streetvoice.cn%2Fv2%2Ftrack%2F123%2Fseg_000.ts"))
        assertTrue(rewritten.contains("http://127.0.0.1:9999/stream?token=tok&url=https%3A%2F%2Fhls.streetvoice.cn%2Fcdn%2Fseg_001.ts%3Ftoken%3Dabc"))
        assertTrue(rewritten.contains("http://127.0.0.1:9999/stream?token=tok&url=https%3A%2F%2Fother.cdn.example%2Fseg_002.ts"))
    }

    @Test
    fun parseProxyRequestRequiresExactStreamPathAndUrl() {
        assertNull(LocalAudioProxy.parseProxyRequest("/other?token=abc&url=https://a.com/x.mp3"))
        assertNull(LocalAudioProxy.parseProxyRequest("/stream?other_url=https://a.com/x.mp3"))
        val parsed = LocalAudioProxy.parseProxyRequest("/stream?token=deadbeef&url=https%3A%2F%2Fcdn.example.com%2Fa.mp3")
        assertNotNull(parsed)
        assertEquals("deadbeef", parsed?.first)
        assertEquals("https://cdn.example.com/a.mp3", parsed?.second)
    }

    @Test
    fun ssrfChecksRejectLoopbackPrivateAndNonHttpSchemes() {
        assertFalse(LocalAudioProxy.isAllowedExternalAudioUrl("http://127.0.0.1:8080/secret", resolveDns = false))
        assertFalse(LocalAudioProxy.isAllowedExternalAudioUrl("http://localhost/admin", resolveDns = false))
        assertFalse(LocalAudioProxy.isAllowedExternalAudioUrl("http://192.168.1.1/status", resolveDns = false))
        assertFalse(LocalAudioProxy.isAllowedExternalAudioUrl("http://10.0.0.1/meta", resolveDns = false))
        assertFalse(LocalAudioProxy.isAllowedExternalAudioUrl("http://169.254.169.254/latest/meta-data/", resolveDns = false))
        assertFalse(LocalAudioProxy.isAllowedExternalAudioUrl("file:///etc/passwd", resolveDns = false))
        assertTrue(LocalAudioProxy.isAllowedExternalAudioUrl("https://cdn.example.com/track.mp3", resolveDns = false))
        assertTrue(LocalAudioProxy.isAllowedExternalAudioUrl("http://103.79.184.97:8080/a.mp3", resolveDns = false))
    }

    @Test
    fun liveLocalProxyRejectsMissingTokenAndDisallowedOrigin() {
        LocalAudioProxy.setAllowedOrigin("http://amusic.hefang.fun")
        LocalAudioProxy.start()
        val p = LocalAudioProxy.port
        assertTrue(p > 0)

        // 1. Missing token returns 403
        Socket("127.0.0.1", p).use { s ->
            s.soTimeout = 3000
            val out = s.getOutputStream()
            out.write("GET /stream?url=https%3A%2F%2Fexample.com%2Fa.mp3 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
            out.flush()
            val status = BufferedReader(InputStreamReader(s.getInputStream())).readLine()
            assertTrue("Expected 403, got $status", status.contains("403"))
        }

        // 2. Valid token but disallowed Origin returns 403
        val wrapped = LocalAudioProxy.buildProxyUrl("https://example.com/a.mp3")
        val pathAndQuery = wrapped.substringAfter("127.0.0.1:$p")
        Socket("127.0.0.1", p).use { s ->
            s.soTimeout = 3000
            val out = s.getOutputStream()
            out.write("GET $pathAndQuery HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: https://evil.example\r\n\r\n".toByteArray())
            out.flush()
            val status = BufferedReader(InputStreamReader(s.getInputStream())).readLine()
            assertTrue("Expected 403 for bad origin, got $status", status.contains("403"))
        }

        // 3. Valid token + allowed Origin OPTIONS preflight succeeds with exact Origin (not *)
        Socket("127.0.0.1", p).use { s ->
            s.soTimeout = 3000
            val out = s.getOutputStream()
            out.write("OPTIONS $pathAndQuery HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: http://amusic.hefang.fun\r\n\r\n".toByteArray())
            out.flush()
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val lines = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            assertTrue(lines.first().contains("204"))
            assertTrue(lines.any { it.equals("Access-Control-Allow-Origin: http://amusic.hefang.fun", ignoreCase = true) })
        }

        LocalAudioProxy.stop()
    }
}

class ApiCryptoTest {

    private fun encryptTestEnvelope(plaintext: String, secret: String, iter: Int = 10000): String {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val nonce = ByteArray(16) { (it + 17).toByte() }
        val keySpec = PBEKeySpec(secret.toCharArray(), salt, iter, 64 * 8)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(keySpec).encoded
        val encKey = derived.copyOfRange(0, 32)
        val macKey = derived.copyOfRange(32, 64)

        val plainBytes = plaintext.toByteArray(Charsets.UTF_8)
        val ct = ByteArray(plainBytes.size)
        val sha256 = MessageDigest.getInstance("SHA-256")
        var offset = 0
        var counter = 0
        while (offset < plainBytes.size) {
            sha256.reset()
            sha256.update(encKey)
            sha256.update(nonce)
            sha256.update(ByteBuffer.allocate(4).putInt(counter).array())
            val block = sha256.digest()
            val take = minOf(32, plainBytes.size - offset)
            for (i in 0 until take) {
                ct[offset + i] = (plainBytes[offset + i].toInt() xor block[i].toInt()).toByte()
            }
            offset += take
            counter++
        }

        val hmac = Mac.getInstance("HmacSHA256")
        hmac.init(SecretKeySpec(macKey, "HmacSHA256"))
        hmac.update("yy-lx-hub:v1:".toByteArray(Charsets.UTF_8))
        hmac.update(salt)
        hmac.update(nonce)
        hmac.update(ct)
        val mac = hmac.doFinal()

        val enc = Base64.getEncoder()
        return JSONObject().apply {
            put("v", 1)
            put("alg", "PBKDF2-SHA256-CTR-HMAC")
            put("iter", iter)
            put("salt", enc.encodeToString(salt))
            put("nonce", enc.encodeToString(nonce))
            put("ct", enc.encodeToString(ct))
            put("mac", enc.encodeToString(mac))
        }.toString()
    }

    @Test
    fun decryptRoundTripSucceeds() {
        val payload = """{"endpoints":[{"id":"test1"}]}"""
        val env = encryptTestEnvelope(payload, ApiCrypto.BUILTIN_SYNC_KEY)
        assertEquals(payload, ApiCrypto.decrypt(env))
    }

    @Test(expected = SecurityException::class)
    fun decryptRejectsTamperedCiphertext() {
        val env = JSONObject(encryptTestEnvelope("""{"ok":true}""", ApiCrypto.BUILTIN_SYNC_KEY))
        val ct = Base64.getDecoder().decode(env.getString("ct"))
        ct[0] = (ct[0].toInt() xor 0xFF).toByte()
        env.put("ct", Base64.getEncoder().encodeToString(ct))
        ApiCrypto.decrypt(env.toString())
    }

    @Test(expected = IllegalArgumentException::class)
    fun decryptRejectsShortSalt() {
        val env = JSONObject(encryptTestEnvelope("""{"ok":true}""", ApiCrypto.BUILTIN_SYNC_KEY))
        env.put("salt", Base64.getEncoder().encodeToString(ByteArray(8)))
        ApiCrypto.decrypt(env.toString())
    }
}
