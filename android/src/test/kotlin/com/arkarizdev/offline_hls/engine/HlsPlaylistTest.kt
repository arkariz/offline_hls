package com.arkarizdev.offline_hls.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HlsPlaylistTest {
    private val base = "https://cdn.example.test/a/b/list.m3u8?sig=1"

    private fun media(text: String) = HlsPlaylist.parse(text, base) as HlsParsed.Media

    private fun code(text: String): String {
        try {
            HlsPlaylist.parse(text, base)
        } catch (e: DownloadException) {
            return e.code
        }
        fail("expected failure")
        return ""
    }

    private fun vod(body: String, head: String = "") =
        "#EXTM3U\n#EXT-X-TARGETDURATION:4\n$head$body#EXT-X-ENDLIST\n"

    @Test
    fun encryptedInitIsRejected() {
        val text = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXT-X-MAP:URI=\"i.mp4\"\n#EXTINF:2,\na.m4s\n#EXT-X-ENDLIST\n"
        try {
            HlsPlaylist.parse(text, "https://example.com/p.m3u8")
            org.junit.Assert.fail()
        } catch (e: DownloadException) {
            org.junit.Assert.assertEquals("unsupported_protocol", e.code)
        }
    }

    @Test
    fun resolvesRelativeAndAbsoluteUris() {
        val m = media(
            vod(
                "#EXTINF:2.5,\nseg1.ts\n#EXTINF:2,\n../up/seg2.ts\n#EXTINF:2,\n/root/seg3.ts\n" +
                    "#EXTINF:1.5,\nhttps://other.example.test/x/seg4.ts?q=1\n",
            ),
        )
        assertEquals(
            listOf(
                "https://cdn.example.test/a/b/seg1.ts",
                "https://cdn.example.test/a/up/seg2.ts",
                "https://cdn.example.test/root/seg3.ts",
                "https://other.example.test/x/seg4.ts?q=1",
            ),
            m.segments.map { it.uri },
        )
        assertEquals(8.0, m.totalDuration, 0.001)
        assertNull(m.map)
    }

    @Test
    fun mapAndByteRangesWithImplicitOffset() {
        val m = media(
            vod(
                "#EXTINF:2,\n#EXT-X-BYTERANGE:100@50\nf.bin\n#EXTINF:2,\n#EXT-X-BYTERANGE:70\nf.bin\n" +
                    "#EXTINF:2,\n#EXT-X-BYTERANGE:30\ng.bin\n",
                "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"20@0\"\n",
            ),
        )
        val map = m.map!!
        assertEquals("https://cdn.example.test/a/b/init.mp4", map.uri)
        assertEquals(0L, map.offset)
        assertEquals(20L, map.length)
        assertEquals(listOf(50L, 150L, 0L), m.segments.map { it.offset })
        assertEquals(listOf(100L, 70L, 30L), m.segments.map { it.length })
    }

    @Test
    fun sameMapRepeatedIsFineDifferentMapIsUnsupported() {
        val m = media(vod("#EXT-X-MAP:URI=\"i.mp4\"\n#EXTINF:2,\na.m4s\n#EXT-X-MAP:URI=\"i.mp4\"\n#EXTINF:2,\nb.m4s\n"))
        assertEquals(2, m.segments.size)
        assertEquals(
            "unsupported_protocol",
            code(vod("#EXT-X-MAP:URI=\"i.mp4\"\n#EXTINF:2,\na.m4s\n#EXT-X-MAP:URI=\"j.mp4\"\n#EXTINF:2,\nb.m4s\n")),
        )
        assertEquals("unsupported_protocol", code(vod("#EXTINF:2,\na.m4s\n#EXT-X-MAP:URI=\"i.mp4\"\n#EXTINF:2,\nb.m4s\n")))
    }

    @Test
    fun keysApplyToFollowingSegmentsAndNoneClearsThem() {
        val m = media(
            vod(
                "#EXTINF:2,\na.ts\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.bin\",IV=0xA1\n#EXTINF:2,\nb.ts\n" +
                    "#EXT-X-KEY:METHOD=NONE\n#EXTINF:2,\nc.ts\n",
                "#EXT-X-MEDIA-SEQUENCE:10\n",
            ),
        )
        assertNull(m.segments[0].key)
        val k = m.segments[1].key!!
        assertEquals("https://cdn.example.test/a/b/k.bin", k.uri)
        val iv = ByteArray(16).also { it[15] = 0xA1.toByte() }
        assertArrayEquals(iv, m.segments[1].iv())
        assertNull(m.segments[2].key)
        assertEquals(listOf(10L, 11L, 12L), m.segments.map { it.sequence })
    }

    @Test
    fun implicitIvIsMediaSequence() {
        val m = media(vod("#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:2,\na.ts\n", "#EXT-X-MEDIA-SEQUENCE:258\n"))
        val iv = m.segments[0].iv()
        assertEquals(1, iv[14].toInt())
        assertEquals(2, iv[15].toInt())
        assertEquals(0, iv[0].toInt())
    }

    @Test
    fun unsupportedKeyMethods() {
        assertEquals("unsupported_protocol", code(vod("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n#EXTINF:2,\na.ts\n")))
        assertEquals("unsupported_protocol", code(vod("#EXT-X-KEY:METHOD=AES-256,URI=\"k\"\n#EXTINF:2,\na.ts\n")))
    }

    @Test
    fun masterPicksHighestBandwidth() {
        val p = HlsPlaylist.parse(
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,CODECS=\"a,b\"\nlow.m3u8\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=2400000\n/hi/high.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=1200000\nmid.m3u8\n",
            base,
        )
        assertEquals("https://cdn.example.test/hi/high.m3u8", (p as HlsParsed.Master).bestUri)
    }

    @Test
    fun liveWithoutEndlistIsUnsupported() {
        assertEquals("unsupported_protocol", code("#EXTM3U\n#EXTINF:2,\na.ts\n"))
    }

    @Test
    fun zeroSegmentsIsUnexpectedContent() {
        assertEquals("unexpected_content", code("#EXTM3U\n#EXT-X-ENDLIST\n"))
    }

    @Test
    fun bomIsTolerated() {
        assertEquals(1, media("﻿" + vod("#EXTINF:2,\na.ts\n")).segments.size)
    }

    @Test
    fun junkIsRejectedOrIgnored() {
        assertEquals("unexpected_content", code("<html><body>nope</body></html>"))
        assertEquals("unexpected_content", code(""))
        assertEquals("unexpected_content", code(" #EXTM3U\n"))
        // Unknown tags and lines without EXTINF are ignored.
        val m = media(vod("#EXT-X-FUTURE:1\nstray.ts\n#EXTINF:2,title\na.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:2,\nb.ts\n"))
        assertEquals(listOf("a.ts", "b.ts").map { "https://cdn.example.test/a/b/$it" }, m.segments.map { it.uri })
        assertNotNull(m)
        assertTrue(m.totalDuration > 3.9)
    }

    @Test
    fun badByteRangeAndIv() {
        assertEquals("unexpected_content", code(vod("#EXTINF:2,\n#EXT-X-BYTERANGE:x\na.ts\n")))
        assertEquals("unexpected_content", code(vod("#EXT-X-KEY:METHOD=AES-128,URI=\"k\",IV=0xZZ\n#EXTINF:2,\na.ts\n")))
    }
}
