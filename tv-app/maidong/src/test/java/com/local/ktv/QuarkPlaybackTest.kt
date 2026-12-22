package com.local.ktv

import com.kalaktv.tv.pan.PanEntry
import com.kalaktv.tv.play.DirectMedia
import com.kalaktv.tv.play.DualTrackSelector
import com.local.ktv.player.DvdPairProbe
import com.local.ktv.player.QuarkMediaSource
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class QuarkPlaybackTest {
    private val file = PanEntry("1", "晴天 周杰伦 扬声.mpg", false)
    private val song = CatalogSongs.disk("quark", file)!!

    @Test fun quarkDefaultsToOriginalFirstAndOnlyProgramStreamsUseIjk() {
        assertTrue(CatalogSongs.useProgramStream(song))
        val mp4 = CatalogSongs.disk("quark", file.copy(name = "晴天.mp4"))!!
        assertFalse(CatalogSongs.useProgramStream(mp4))
        for (s in listOf(song, mp4)) {
            val index = CatalogSongs.accompanimentIndex(s, false)
            assertEquals(0, DualTrackSelector.targetTrackIndex(2, index, true))
            assertEquals(1, DualTrackSelector.targetTrackIndex(2, index, false))
            assertEquals(0, CatalogSongs.accompanimentIndex(s, true))
            assertNull(DualTrackSelector.targetTrackIndex(1, index, true))
        }
        val baidu = CatalogSongs.disk("baidu", file)!!
        assertEquals(0, CatalogSongs.accompanimentIndex(baidu, false))
        assertFalse(CatalogSongs.useProgramStream(baidu))
        assertFalse(CatalogSongs.isQuarkVideo(CatalogSongs.disk("quark", file.copy(name = "歌.mp3"))!!))
    }

    @Test fun dvdPairProbeAcrossUnalignedBuffers() {
        // 首包分布在不同缓存块，第二包的可选头跨越边界，且不从扇区边界开始。
        // （拆轨已移入 KtvPsExtractor，见 KtvPsDvdSubstreamTest；这里只验探测。）
        val offsets = listOf(0, 65536 - 20, 65536 + 2048)
        val bytes = ByteArray(65536 + 4096)
        for (sector in 0..2) {
            val i = offsets[sector]
            byteArrayOf(0, 0, 1, 0xba.toByte()).copyInto(bytes, i)
            byteArrayOf(0, 0, 1, 0xbd.toByte(), 7, 0xec.toByte(), 0x80.toByte(), 0, 0).copyInto(bytes, i + 14)
            bytes[i + 23] = (0x80 + sector).toByte()
        }
        assertFalse(DvdPairProbe.hasPair(bytes, 2048))
        assertTrue(DvdPairProbe.hasPair(bytes, bytes.size))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody()).build()
        }.build()
        val video = QuarkMediaSource(client, DirectMedia("https://example.invalid/test.vob", emptyMap())).open().prime()
        assertTrue(video.dvdPair)
        video.close()
    }

    @Test fun sequentialReadsShareConnectionAndSeekDoesNotReplayByteZero() {
        val calls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("test", req.header("Referer"))
            val range = req.header("Range")!!
            calls += range
            val offset = range.substringAfter('=').substringBefore('-').toInt()
            val start = if (offset == 65536) 0 else offset
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                .header("Content-Range", "bytes $start-131079/131080")
                .body(("abcdefgh".repeat(16385)).substring(start).toResponseBody()).build()
        }.build()
        val source = QuarkMediaSource(client, DirectMedia("https://example.invalid/video", mapOf("Referer" to "test"))).open()
        val buf = ByteArray(5)
        assertEquals(131080L, source.size)
        assertEquals(2, source.readAt(0, buf, 0, 2))
        assertEquals(3, source.readAt(2, buf, 2, 3))
        assertEquals("abcde", String(buf))
        assertEquals(1, calls.size)
        assertEquals(2, source.readAt(6, buf, 0, 2))
        assertEquals("gh", String(buf, 0, 2))
        assertEquals(-1, source.readAt(source.size, buf, 0, 5))
        val other = source.alternate()
        assertEquals(2, other.readAt(3, buf, 0, 2))
        assertEquals("de", String(buf, 0, 2))
        other.close()
        assertEquals(1, calls.size)
        val ahead = source.alternate()
        assertEquals(2, ahead.readAt(131078, buf, 0, 5))
        assertEquals("gh", String(buf, 0, 2))
        ahead.close()
        val sequential = source.alternate()
        assertEquals(2, sequential.readAt(65536, buf, 0, 2))
        sequential.close()
        assertEquals(2, source.readAt(65536, buf, 0, 2))
        assertEquals("ab", String(buf, 0, 2))
        // 副读取器只比主轨靠前一点时沿主轨的连接往前读，不另开连接。
        assertEquals(listOf("bytes=0-"), calls)
        assertEquals(2, source.readAt(131078, buf, 0, 5))
        assertEquals("gh", String(buf, 0, 2))
        assertEquals(2, source.readAt(0, buf, 0, 2))
        val tail = QuarkMediaSource(client, DirectMedia("https://example.invalid/video", mapOf("Referer" to "test"))).open()
        assertEquals(-1, tail.readAt(65536, buf, 0, 2))
        assertEquals("bytes=65536-", calls.last())
        assertEquals(-1, tail.readAt(65542, buf, 0, 5))
        tail.close()
        source.close()
        assertEquals(-1, source.readAt(2, buf, 0, 1))
    }
}
