package com.local.ktv

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.KtvPsExtractor
import com.kalaktv.tv.play.DualTrackSelector
import com.local.ktv.player.sortDvdAudioGroups
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * KtvPsExtractor 在私有流 1（0xBD）上按 DVD 子流号（0x80/0x81）分出两条 AC3 音轨。
 * PS 字节流用代码合成：pack header + 视频 PES(0xE0) + 0xBD PES（4 字节子流头 + 一个 256 字节的 AC3 帧，48kHz/64kbps）。
 */
class KtvPsDvdSubstreamTest {
    // ---------- 合成 PS ----------

    private class Ps {
        val out = ByteArrayOutputStream()
        val size get() = out.size()

        private fun pack() = out.write(byteArrayOf(0, 0, 1, 0xBA.toByte(), 0x44, 0, 4, 0, 4, 1, 0x01, 0x89.toByte(), 0xC3.toByte(), 0xF8.toByte()))

        private fun pes(streamId: Int, pts: Long?, payload: ByteArray) {
            pack()
            val hdr = if (pts == null) ByteArray(0) else ptsBytes(pts)
            val len = 3 + hdr.size + payload.size
            out.write(byteArrayOf(0, 0, 1, streamId.toByte(), (len shr 8).toByte(), len.toByte(),
                0x80.toByte(), if (pts == null) 0 else 0x80.toByte(), hdr.size.toByte()))
            out.write(hdr)
            out.write(payload)
        }

        fun video(i: Int) = pes(0xE0, BASE + i * TICKS, ByteArray(2000) { 0xFF.toByte() })

        /** 一个 DVD AC3 子流包：子流头 [sub, 帧数, 首单元指针(2)] + 一帧。 */
        fun audio(sub: Int, i: Int, withPts: Boolean = true) =
            pes(0xBD, if (withPts) BASE + i * TICKS else null, byteArrayOf(sub.toByte(), 1, 0, 1) + ac3Frame(sub))

        fun raw(streamId: Int, payload: ByteArray, pts: Long? = null) = pes(streamId, pts, payload)

        fun bytes(): ByteArray = out.toByteArray()
    }

    companion object {
        const val BASE = 90_000L // 1 秒
        const val TICKS = 2880L // 一个 AC3 帧 32ms
        const val FRAME = 256
        const val ID_80 = (0xBD shl 8) or 0x80
        const val ID_81 = (0xBD shl 8) or 0x81

        fun ptsBytes(pts: Long) = byteArrayOf(
            (0x21 or ((pts shr 29) and 0x0E).toInt()).toByte(),
            (pts shr 22).toByte(),
            (((pts shr 14) and 0xFE) or 1).toByte(),
            (pts shr 7).toByte(),
            (((pts shl 1) and 0xFE) or 1).toByte(),
        )

        fun filler(sub: Int) = (0x30 + (sub and 0x0F)).toByte()

        /** AC3 同步帧：0B77、CRC、fscod=0(48k)/frmsizecod=8(64kbps→256 字节)、bsid=8、acmod=2；其余填子流专属字节。 */
        fun ac3Frame(sub: Int): ByteArray {
            val f = ByteArray(FRAME) { filler(sub) }
            f[0] = 0x0B; f[1] = 0x77; f[2] = 0; f[3] = 0
            f[4] = 0x08
            f[5] = 0x40
            f[6] = 0x40 // acmod=2, dsurmod=0, lfeon=0
            return f
        }
    }

    // ---------- 解析 ----------

    private class Track(val id: Int, val type: Int) : TrackOutput {
        var format: Format? = null
        val times = ArrayList<Long>()
        val samples = ArrayList<ByteArray>()
        private val pending = ByteArrayOutputStream()
        override fun format(format: Format) { this.format = format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val b = ByteArray(length); val n = input.read(b, 0, length)
            if (n > 0) pending.write(b, 0, n)
            return if (n < 0) C.RESULT_END_OF_INPUT else n
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val b = ByteArray(length); data.readBytes(b, 0, length); pending.write(b)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val all = pending.toByteArray()
            val end = all.size - offset
            samples.add(all.copyOfRange(end - size, end))
            pending.reset(); pending.write(all, end, offset)
            times.add(timeUs)
        }
    }

    private class Result(val tracks: LinkedHashMap<Int, Track>, val endTracksCalls: Int, val tracksAtEnd: List<Int>) {
        val audio get() = tracks.values.filter { it.type == C.TRACK_TYPE_AUDIO }
        fun get(id: Int) = tracks[id]!!
    }

    private class Reader(val b: ByteArray, var pos: Int) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= b.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, b.size - pos); System.arraycopy(b, pos, buffer, offset, n); pos += n; return n
        }
    }

    private class Run(expectPair: Boolean) {
        val tracks = LinkedHashMap<Int, Track>()
        var endTracks = 0
        var tracksAtEnd: List<Int> = emptyList()
        val ex = KtvPsExtractor(expectPair).also {
            it.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { Track(id, type) }
                override fun endTracks() { endTracks++; tracksAtEnd = tracks.keys.toList() }
                override fun seekMap(seekMap: SeekMap) {}
            })
        }

        /** 从 [from] 读到 [until]（不含）或文件尾；长度未知，不触发时长读取。 */
        fun feed(b: ByteArray, from: Int, until: Int = Int.MAX_VALUE) {
            val reader = Reader(b, from)
            val input = DefaultExtractorInput(reader, from.toLong(), C.LENGTH_UNSET.toLong())
            val ph = PositionHolder()
            while (input.position < until) {
                val r = ex.read(input, ph)
                if (r == Extractor.RESULT_END_OF_INPUT) break
                check(r == Extractor.RESULT_CONTINUE) { "unexpected $r" }
            }
        }

        fun result() = Result(tracks, endTracks, tracksAtEnd)
    }

    private fun parse(b: ByteArray, expectPair: Boolean = true) = Run(expectPair).apply { feed(b, 0) }.result()

    private fun assertFrames(t: Track, sub: Int, indices: List<Int>) {
        assertEquals("0x${sub.toString(16)} 样本数", indices.size, t.samples.size)
        val expected = ac3Frame(sub)
        for ((k, i) in indices.withIndex()) {
            assertArrayEquals("0x${sub.toString(16)} 样本#$k 载荷（不得含子流头）", expected, t.samples[k])
            assertEquals("0x${sub.toString(16)} 样本#$k 时间", i * 32_000L, t.times[k])
        }
    }

    // ---------- a) 两条子流 → 两条独立音轨 ----------

    @Test fun twoSubstreamsBecomeTwoTracks() {
        val ps = Ps()
        for (i in 0 until 300) { ps.video(i); ps.audio(0x80, i); ps.audio(0x81, i) }
        val r = parse(ps.bytes())
        assertEquals(1, r.endTracksCalls)
        assertEquals(listOf(0xE0, ID_80, ID_81), r.tracksAtEnd)
        assertEquals(2, r.audio.size)
        assertFrames(r.get(ID_80), 0x80, (0 until 300).toList())
        assertFrames(r.get(ID_81), 0x81, (0 until 300).toList())
        assertEquals("audio/ac3", r.get(ID_80).format!!.sampleMimeType)
        assertEquals(0x80, KtvPsExtractor.dvdSubstreamOf(r.get(ID_80).format!!.id))
        assertEquals(0x81, KtvPsExtractor.dvdSubstreamOf(r.get(ID_81).format!!.id))
        // 每个样本都从 AC3 同步字开始，没有一个是子流头开头
        for (t in r.audio) assertTrue(t.samples.all { it[0] == 0x0B.toByte() && it[1] == 0x77.toByte() })
    }

    // ---------- b) 第二条子流首包远在 8KB 之后 ----------

    @Test fun lateSecondSubstreamStillGetsATrack() {
        val ps = Ps()
        val first81 = ArrayList<Int>()
        for (i in 0 until 1200) {
            ps.video(i); ps.audio(0x80, i)
            if (ps.size > 200 * 1024) { ps.audio(0x81, i); first81 += i }
        }
        assertTrue(first81.first() > 10)
        val r = parse(ps.bytes())
        assertEquals(1, r.endTracksCalls)
        assertTrue("endTracks 前已建 0x81：${r.tracksAtEnd}", ID_81 in r.tracksAtEnd)
        assertFrames(r.get(ID_80), 0x80, (0 until 1200).toList())
        assertFrames(r.get(ID_81), 0x81, first81)

        // 对照：不期望双轨时仍按旧规则（音视频都找到后 8KB）定轨，0x81 来不及
        val single = parse(ps.bytes(), expectPair = false)
        assertEquals(listOf(0xE0, ID_80), single.tracksAtEnd)
    }

    // ---------- c) 0x81 先出现，按子流号选轨不变 ----------

    @Test fun selectionByOrderOfSubstreamNotAppearance() {
        val ps = Ps()
        for (i in 0 until 50) { ps.video(i); ps.audio(0x81, i); ps.audio(0x80, i) }
        val r = parse(ps.bytes())
        assertEquals(listOf(0xE0, ID_81, ID_80), r.tracksAtEnd) // 出现顺序：0x81 在前
        val groups = r.audio.map {
            Tracks.Group(TrackGroup(it.format!!), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false))
        }
        assertEquals(0x81, KtvPsExtractor.dvdSubstreamOf(groups[0].getTrackFormat(0).id))
        val sorted = sortDvdAudioGroups(groups)
        // 与旧版一致：targetTrackIndex(2, accompIndex=1, 原唱) = 0 → 0x80 原唱；伴唱 = 1 → 0x81
        val original = sorted[DualTrackSelector.targetTrackIndex(2, 1, true)!!]
        val accomp = sorted[DualTrackSelector.targetTrackIndex(2, 1, false)!!]
        assertEquals(0x80, KtvPsExtractor.dvdSubstreamOf(original.getTrackFormat(0).id))
        assertEquals(0x81, KtvPsExtractor.dvdSubstreamOf(accomp.getTrackFormat(0).id))
        // 0x80 在前的文件同样结果
        val ps2 = Ps()
        for (i in 0 until 50) { ps2.video(i); ps2.audio(0x80, i); ps2.audio(0x81, i) }
        val g2 = sortDvdAudioGroups(parse(ps2.bytes()).audio.map {
            Tracks.Group(TrackGroup(it.format!!), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false))
        })
        assertEquals(0x80, KtvPsExtractor.dvdSubstreamOf(g2[0].getTrackFormat(0).id))
        // 认不出的 id
        assertEquals(-1, KtvPsExtractor.dvdSubstreamOf(null))
        assertEquals(-1, KtvPsExtractor.dvdSubstreamOf("224"))
        assertEquals(-1, KtvPsExtractor.dvdSubstreamOf("189"))
        assertEquals(0x81, KtvPsExtractor.dvdSubstreamOf("1:${ID_81}"))
    }

    // ---------- d) 只有一条子流：到上限后单音轨定轨 ----------

    @Test fun singleSubstreamEndsTracksAtLimit() {
        val ps = Ps()
        var n = 0
        while (ps.size < 3 * 1024 * 1024) { ps.video(n); ps.audio(0x80, n); n++ }
        val r = Run(true)
        val b = ps.bytes()
        r.feed(b, 0)
        val res = r.result()
        assertEquals(1, res.endTracksCalls)
        assertEquals(listOf(0xE0, ID_80), res.tracksAtEnd)
        assertFrames(res.get(ID_80), 0x80, (0 until n).toList())
        // 短文件（不到上限就结束）：文件尾也会定轨，不会卡在准备阶段
        val short = Ps(); for (i in 0 until 20) { short.video(i); short.audio(0x80, i) }
        val s = parse(short.bytes())
        assertEquals(1, s.endTracksCalls)
        assertEquals(listOf(0xE0, ID_80), s.tracksAtEnd)
    }

    // ---------- e) 无 PTS / 载荷不足 4 字节 / 夹字幕子流 ----------

    @Test fun malformedAndForeignPacketsDoNotCrash() {
        val ps = Ps()
        // 0x81 的首包就没有 PTS；0x81 只含 2 字节的包；0x80 中间有无 PTS 的包；0x20 字幕、0x88 DTS、0xA0 LPCM 夹在中间
        ps.raw(0xBD, byteArrayOf(0x81.toByte(), 1), BASE) // 载荷不足 4 字节：不建轨
        ps.raw(0xBD, byteArrayOf(0x80.toByte(), 0, 0, 1)) // 只有子流头：不建轨、不崩
        ps.raw(0xBD, ByteArray(0)) // 空载荷
        for (i in 0 until 200) {
            ps.video(i)
            ps.audio(0x80, i, withPts = i % 3 != 1)
            ps.raw(0xBD, byteArrayOf(0x20, 1, 2, 3, 4, 5), BASE + i * TICKS)
            if (i % 50 == 7) {
                ps.raw(0xBD, byteArrayOf(0x88.toByte(), 1, 0, 1, 0x7F, 0xFE.toByte()))
                ps.raw(0xBD, byteArrayOf(0xA0.toByte(), 1, 0, 1, 0, 0))
                ps.raw(0xBD, byteArrayOf(0x81.toByte(), 0, 0)) // 3 字节
            }
            ps.audio(0x81, i, withPts = i != 0 && i % 4 != 2)
        }
        val r = parse(ps.bytes())
        assertEquals(listOf(0xE0, ID_80, ID_81), r.tracksAtEnd)
        assertEquals(2, r.audio.size)
        assertFrames(r.get(ID_80), 0x80, (0 until 200).toList())
        // 0x81 首包无 PTS：首帧记 0（与修正前单轨一致）；之后无 PTS 的包按帧长续推
        val t81 = r.get(ID_81)
        assertEquals(200, t81.samples.size)
        assertEquals(0L, t81.times[0])
        for (k in 1 until 200) assertEquals("0x81 #$k", k * 32_000L, t81.times[k])
        for (s in t81.samples) assertArrayEquals(ac3Frame(0x81), s)
    }

    // ---------- f) seek 后两条音轨都继续输出 ----------

    @Test fun bothTracksContinueAfterSeek() {
        val ps = Ps()
        val packAt = HashMap<Int, Int>()
        for (i in 0 until 600) { packAt[i] = ps.size; ps.video(i); ps.audio(0x80, i); ps.audio(0x81, i) }
        val b = ps.bytes()
        val run = Run(true)
        run.feed(b, 0, until = packAt[200]!!)
        val before80 = run.tracks[ID_80]!!.samples.size
        val before81 = run.tracks[ID_81]!!.samples.size
        assertTrue(before80 > 100 && before81 > 100)
        // 跳到第 450 组
        run.ex.seek(packAt[450]!!.toLong(), 450 * 32_000L)
        run.feed(b, packAt[450]!!)
        val r = run.result()
        assertEquals(1, r.endTracksCalls)
        for ((id, sub) in listOf(ID_80 to 0x80, ID_81 to 0x81)) {
            val t = r.get(id)
            val after = t.times.drop(if (id == ID_80) before80 else before81)
            assertEquals("0x${sub.toString(16)} seek 后样本数", 150, after.size)
            assertEquals((450 until 600).map { it * 32_000L }, after)
        }
    }

    // ---------- 裸 AC3（无子流头）兜底 ----------

    @Test fun rawAc3InPrivateStreamKeepsSingleTrack() {
        val ps = Ps()
        for (i in 0 until 100) { ps.video(i); ps.raw(0xBD, ac3Frame(0x80), BASE + i * TICKS) }
        val r = parse(ps.bytes(), expectPair = false)
        assertEquals(listOf(0xE0, 0xBD), r.tracksAtEnd)
        assertEquals(100, r.get(0xBD).samples.size)
        assertEquals(-1, KtvPsExtractor.dvdSubstreamOf(r.get(0xBD).format!!.id))
    }

    // ---------- 真实 ffmpeg VOB（两条 AC3，带子流头），缺文件则跳过 ----------

    @Test fun ffmpegDualAc3Vob() {
        val f = File((System.getenv("KTV_TEST_MEDIA") ?: "test-media") + "/ktv_ac3.vob")
        assumeTrue("缺少测试媒体，跳过", f.exists())
        val r = parse(f.readBytes())
        assertEquals(1, r.endTracksCalls)
        assertEquals(2, r.audio.size)
        val a = r.get(ID_80); val c = r.get(ID_81)
        println("ktv_ac3.vob: 0x80 样本=${a.samples.size} 0x81 样本=${c.samples.size} 帧长=${a.samples.first().size}")
        assertTrue(a.samples.size > 1800)
        assertEquals(a.samples.size, c.samples.size)
        for (t in listOf(a, c)) {
            assertTrue(t.samples.all { it.size == t.samples[0].size && it[0] == 0x0B.toByte() && it[1] == 0x77.toByte() })
            val err = t.times.indices.maxOf { Math.abs(t.times[it] - (t.times[0] + it * 32_000L)) }
            assertTrue("偏离理想时间轴 ${err}us", err <= 64_000)
        }
        assertNull(r.tracks[0xBD])
    }
}
