package com.amusic.app.resolver

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalAudioProxyTest {

    @Test
    fun rewriteM3u8ResolvesSegmentsAndKeyUrisAgainstFinalUrl() {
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
            "https://hls.streetvoice.cn/v2/track/123/playlist.m3u8?exp=999"
        )

        val expected = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-KEY:METHOD=AES-128,URI="https://hls.streetvoice.cn/v2/track/123/keys/enc.key"
            #EXTINF:10.0,
            https://hls.streetvoice.cn/v2/track/123/seg_000.ts
            #EXTINF:10.0,
            https://hls.streetvoice.cn/cdn/seg_001.ts?token=abc
            https://other.cdn.example/seg_002.ts
        """.trimIndent()

        assertEquals(expected, rewritten)
    }
}
