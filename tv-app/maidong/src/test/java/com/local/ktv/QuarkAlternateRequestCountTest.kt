package com.local.ktv

import com.kalaktv.tv.play.DirectMedia
import com.local.ktv.player.QuarkMediaSource
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.danmaku.ijk.media.player.misc.IMediaDataSource
import java.util.Collections

/** 回归：副读取器（alternate，ijk 双轨在用）回退重读时不得每块重连；读出字节须与偏移一一对应。 */
class QuarkAlternateRequestCountTest {
    private val total = 64L * 1024 * 1024
    private val offsets = Collections.synchronizedList(mutableListOf<Long>())

    private fun client() = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        val start = req.header("Range")!!.substringAfter('=').substringBefore('-').toLong()
        offsets += start
        val len = total - start
        val body = object : ResponseBody() {
            override fun contentType() = "video/mpeg".toMediaType()
            override fun contentLength() = len
            override fun source(): BufferedSource = object : Source {
                var pos = start
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (pos >= total) return -1
                    val n = minOf(byteCount, 65536L, total - pos).toInt()
                    val b = ByteArray(n) { ((pos + it) * 31 + 7).toByte() }
                    sink.write(b)
                    pos += n
                    return n.toLong()
                }
                override fun timeout() = Timeout.NONE
                override fun close() {}
            }.buffer()
        }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
            .header("Content-Range", "bytes $start-${total - 1}/$total").body(body).build()
    }.build()

    private fun newMain() = QuarkMediaSource(client(), DirectMedia("https://example.invalid/v.vob", emptyMap())).open()

    private fun readSeq(src: IMediaDataSource, from: Long, bytes: Long): Long {
        val buf = ByteArray(8192)
        var pos = from
        val end = from + bytes
        while (pos < end) {
            val n = src.readAt(pos, buf, 0, minOf(8192L, end - pos).toInt())
            if (n <= 0) break
            pos += n
        }
        return pos - from
    }

    private fun expected(from: Long, n: Int) = ByteArray(n) { ((from + it) * 31 + 7).toByte() }

    private fun readFull(src: IMediaDataSource, at: Long, n: Int): ByteArray {
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val c = src.readAt(at + got, out, got, n - got)
            assertTrue("read at ${at + got} returned $c", c > 0)
            got += c
        }
        return out
    }

    /** 副轨看到的位置：开头 1MiB 照旧，后面接主轨最近连续缓存的 12MiB。读完 40MiB 时就是第 28MiB 起。 */
    private val windowAt = 28L * 1024 * 1024
    private fun inView(real: Long) = real - windowAt + 1024 * 1024

    private fun requestsSince(before: Int) = synchronized(offsets) { offsets.drop(before) }

    @Test fun mainSequentialNoExtraRequests() {
        val mib4 = 4L * 1024 * 1024
        offsets.clear()
        val a = newMain()
        val base0 = offsets.size
        assertEquals(mib4, readSeq(a, 0, mib4))
        val n = requestsSince(base0).size
        println("QUARK[A main] requests=$n")
        assertEquals(0, n)
        a.close()
    }

    @Test fun rawAlternateSequentialAndBytes() {
        val mib4 = 4L * 1024 * 1024
        offsets.clear()
        val main = newMain()
        readSeq(main, 0, 40L * 1024 * 1024)
        val c0 = offsets.size
        val raw = main.alternate()
        assertEquals(mib4, readSeq(raw, 20L * 1024 * 1024, mib4))
        val n = requestsSince(c0).size
        println("QUARK[C raw alternate] requests=$n")
        assertTrue("requests=$n", n <= 1)
        raw.close()
        main.close()
    }

    @Test fun alternateBlockBoundaryAndBackstepRereadBytes() {
        offsets.clear()
        val main = newMain()
        readSeq(main, 0, 40L * 1024 * 1024)
        val raw = main.alternate()
        val b0 = offsets.size
        val base = 30L * 1024 * 1024
        // 回退重读模式（原 DvdAudioSource 的访问）：每块从 base-268 读 65536+536，跨块边界
        for (k in 0 until 20) {
            val at = base + k * 65536L - 268
            assertArrayEquals(expected(at, 65536 + 536), readFull(raw, inView(at), 65536 + 536))
        }
        // 回退重读与跨块小读
        assertArrayEquals(expected(base - 268, 1000), readFull(raw, inView(base - 268), 1000))
        assertArrayEquals(expected(base + 65530, 20), readFull(raw, inView(base + 65530), 20))
        val n = requestsSince(b0).size
        println("QUARK[D backstep] requests=$n")
        assertEquals(0, n)
        raw.close()
        main.close()
    }

    @Test fun alternateInsideMainCacheWindowReturnsCorrectBytes() {
        offsets.clear()
        val main = newMain()
        readSeq(main, 0, 40L * 1024 * 1024)
        val raw = main.alternate()
        val w0 = offsets.size
        val at = 38L * 1024 * 1024 + 777 // 主缓存窗口内
        assertArrayEquals(expected(at, 300000), readFull(raw, inView(at), 300000))
        val n = requestsSince(w0).size
        println("QUARK[E in-window] requests=$n")
        assertEquals(0, n)
        raw.close()
        main.close()
    }

    /**
     * 正常播放：主轨领先 [lead]，副轨在后面一块一块跟着，每块像 FFmpeg 那样分几次小读。
     * 旧缓存按最近访问淘汰，副轨读过的旧块留着，还没读到的块先被淘汰，每几 MB 就要重连。
     */
    @Test fun alternateFollowingMainNeverOpensItsOwnConnection() {
        for (lead in listOf(5L, 7L, 10L)) {
            offsets.clear()
            val main = newMain()
            readSeq(main, 0, lead * 1024 * 1024)
            val alt = main.alternate()
            val before = offsets.size
            for (k in 0 until 40L * 16) {
                readSeq(alt, k * 65536, 65536)
                readSeq(main, lead * 1024 * 1024 + k * 65536, 65536)
            }
            val n = requestsSince(before)
            println("QUARK[F follow lead=${lead}MB] requests=${n.size}")
            assertEquals(emptyList<Long>(), n)
            alt.close(); main.close()
        }
    }

    @Test fun alternateSeesOnlyHeadAndWindow() {
        offsets.clear()
        val main = newMain()
        readSeq(main, 0, 40L * 1024 * 1024)
        val alt = main.alternate()
        val before = offsets.size
        // 大小只报到主轨读到的地方，定位时的二分查找出不了缓存。
        assertEquals(13L * 1024 * 1024, alt.size)
        for (at in listOf(0L, 5L, 1024 * 1024 - 700L)) assertArrayEquals(expected(at, 600), readFull(alt, at, 600))
        val seam = 1024 * 1024L
        assertArrayEquals(expected(seam - 100, 100) + expected(windowAt, 100), readFull(alt, seam - 100, 200))
        for (k in 0 until 24) {
            val at = windowAt + k * 512 * 1024L
            assertArrayEquals(expected(at, 5000), readFull(alt, inView(at), 5000))
        }
        // 往后接着读：沿主轨的连接，不另开。
        val ahead = 41L * 1024 * 1024 + 123
        assertArrayEquals(expected(ahead, 5000), readFull(alt, inView(ahead), 5000))
        readSeq(main, 40L * 1024 * 1024, 4L * 1024 * 1024)
        assertEquals(emptyList<Long>(), requestsSince(before))
        // 离得远才自己连一次。
        val far = 60L * 1024 * 1024
        assertArrayEquals(expected(far, 5000), readFull(alt, inView(far), 5000))
        assertEquals(listOf(far), requestsSince(before))
        alt.close(); main.close()
        assertEquals(-1, alt.readAt(0, ByteArray(1), 0, 1))
    }

    @Test fun alternateFollowsMainAfterJump() {
        offsets.clear()
        val main = newMain()
        readSeq(main, 0, 6L * 1024 * 1024)
        val at = 45L * 1024 * 1024
        readSeq(main, at, 512 * 1024)
        assertFalse(main.windowReady)
        readSeq(main, at + 512 * 1024, 2560L * 1024)
        assertTrue(main.windowReady)
        val before = offsets.size
        val alt = main.alternate()
        assertEquals(4L * 1024 * 1024, alt.size)
        assertArrayEquals(expected(at + 777, 300000), readFull(alt, 1024 * 1024 + 777, 300000))
        assertEquals(0, requestsSince(before).size)
        alt.close(); main.close()
    }

    @Test fun alternateCoversOldBlocksAheadAfterShortDragBack() {
        offsets.clear()
        val main = newMain()
        readSeq(main, 0, 20L * 1024 * 1024)
        readSeq(main, 6L * 1024 * 1024, 2560L * 1024) // 6MiB 已被淘汰，8MiB 之后还在
        val alt = main.alternate()
        assertTrue(main.windowReady)
        val before = offsets.size
        val at = 17L * 1024 * 1024
        assertArrayEquals(expected(at, 5000), readFull(alt, at - 6L * 1024 * 1024 + 1024 * 1024, 5000))
        assertEquals(0, requestsSince(before).size)
        alt.close(); main.close()
    }

    @Test fun waitingAlternateLeavesAtOnceWhenReleased() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val slow = OkHttpClient.Builder().addInterceptor { chain ->
            val real = client().newCall(chain.request()).execute()
            val from = chain.request().header("Range")!!.substringAfter('=').substringBefore('-').toLong()
            val body = real.body
            real.newBuilder().body(object : ResponseBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun source() = object : Source {
                    var at = from
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (at >= 3L * 1024 * 1024) gate.await()
                        return body.source().read(sink, byteCount).also { at += it }
                    }
                    override fun timeout() = Timeout.NONE
                    override fun close() {}
                }.buffer()
            }).build()
        }.build()
        val main = QuarkMediaSource(slow, DirectMedia("https://example.invalid/v.mpg", emptyMap())).open()
        readSeq(main, 0, 3L * 1024 * 1024)
        val alt = main.alternate()
        val at = 3L * 1024 * 1024 + 10
        val reader = Thread { main.readAt(at, ByteArray(10), 0, 10) }.also { it.start() }
        Thread.sleep(200)
        val left = java.util.concurrent.CountDownLatch(1)
        val follower = Thread { alt.readAt(at, ByteArray(10), 0, 10); left.countDown() }.also { it.start() }
        Thread.sleep(200)
        alt.close()
        assertTrue(left.await(1, java.util.concurrent.TimeUnit.SECONDS))
        gate.countDown()
        reader.join(5_000); follower.join(5_000)
        main.close()
    }

    @Test fun windowFollowsPlaybackNotTheConnection() {
        offsets.clear()
        val main = newMain()
        readSeq(main, 0, 2L * 1024 * 1024)
        readSeq(main, total - 200_000, 200_000) // 起播时 FFmpeg 看一眼末尾，连接停在那里
        assertFalse(main.windowReady)
        readSeq(main, 0, 1536L * 1024)
        assertTrue(main.windowReady)
        assertEquals(2L * 1024 * 1024, main.alternate().size)
        readSeq(main, 2L * 1024 * 1024, 30L * 1024 * 1024)
        readSeq(main, 0, 512L * 1024) // 重唱：开头一直留着，连接还在原来的地方
        assertFalse(main.windowReady)
        readSeq(main, 512L * 1024, 2L * 1024 * 1024)
        assertTrue(main.windowReady)
        val alt = main.alternate()
        assertArrayEquals(expected(1024 * 1024 + 9L, 300_000), readFull(alt, 1024 * 1024 + 9L, 300_000))
        main.close()
    }
}
