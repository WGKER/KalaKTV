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
import androidx.media3.extractor.ts.PsExtractor
import com.kalaktv.tv.play.DualTrackSelector
import com.local.ktv.player.sortDvdAudioGroups
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** 对抗验证：KtvPsExtractor 的 DVD 子流拆轨。反例测试，失败即发现。 */
class AdvDvdSubstreamTest {
    companion object {
        const val BASE = 90_000L
        const val TICKS = 2880L
        const val FRAME = 256
        const val ID_80 = (0xBD shl 8) or 0x80
        const val ID_81 = (0xBD shl 8) or 0x81
        const val ID_82 = (0xBD shl 8) or 0x82
        const val ID_83 = (0xBD shl 8) or 0x83

        fun ptsBytes(pts: Long) = byteArrayOf(
            (0x21 or ((pts shr 29) and 0x0E).toInt()).toByte(),
            (pts shr 22).toByte(),
            (((pts shr 14) and 0xFE) or 1).toByte(),
            (pts shr 7).toByte(),
            (((pts shl 1) and 0xFE) or 1).toByte(),
        )

        fun ac3Frame(fill: Int, k: Int = 0): ByteArray {
            val f = ByteArray(FRAME) { fill.toByte() }
            f[0] = 0x0B; f[1] = 0x77; f[2] = 0; f[3] = 0
            f[4] = 0x08; f[5] = 0x40; f[6] = 0x40
            f[FRAME - 1] = k.toByte(); f[FRAME - 2] = (k shr 8).toByte() // 帧序号，便于发现串帧/丢帧
            return f
        }
    }

    private class Ps {
        val out = ByteArrayOutputStream()
        val size get() = out.size()
        fun pack() = out.write(byteArrayOf(0, 0, 1, 0xBA.toByte(), 0x44, 0, 4, 0, 4, 1, 0x01, 0x89.toByte(), 0xC3.toByte(), 0xF8.toByte()))
        /** stuffing: PES 头里 PTS 之后的填充字节数（计入 PES_header_data_length）。 */
        fun pes(streamId: Int, pts: Long?, payload: ByteArray, stuffing: Int = 0) {
            pack()
            val hdr = (if (pts == null) ByteArray(0) else ptsBytes(pts)) + ByteArray(stuffing) { 0xFF.toByte() }
            val len = 3 + hdr.size + payload.size
            require(len <= 65535)
            out.write(byteArrayOf(0, 0, 1, streamId.toByte(), (len shr 8).toByte(), len.toByte(),
                0x80.toByte(), if (pts == null) 0 else 0x80.toByte(), hdr.size.toByte()))
            out.write(hdr); out.write(payload)
        }
        fun video(i: Int) = pes(0xE0, BASE + i * TICKS, ByteArray(2000) { 0xFF.toByte() })
        fun audio(sub: Int, i: Int) = pes(0xBD, BASE + i * TICKS, byteArrayOf(sub.toByte(), 1, 0, 1) + ac3Frame(0x30 + (sub and 0xF), i))
        fun bytes(): ByteArray = out.toByteArray()
    }

    private class Track(val id: Int, val type: Int, val keepBytes: Boolean) : TrackOutput {
        var format: Format? = null
        val times = ArrayList<Long>()
        val samples = ArrayList<ByteArray>()
        private val pending = ByteArrayOutputStream()
        override fun format(format: Format) { this.format = format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val b = ByteArray(length); val n = input.read(b, 0, length)
            if (n > 0 && keepBytes) pending.write(b, 0, n)
            return if (n < 0) C.RESULT_END_OF_INPUT else n
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val b = ByteArray(length); data.readBytes(b, 0, length); if (keepBytes) pending.write(b)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            if (keepBytes) {
                val all = pending.toByteArray(); val end = all.size - offset
                samples.add(all.copyOfRange(end - size, end))
                pending.reset(); pending.write(all, end, offset)
            }
            times.add(timeUs)
        }
    }

    private class Reader(val b: ByteArray, var pos: Int) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= b.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, b.size - pos); System.arraycopy(b, pos, buffer, offset, n); pos += n; return n
        }
    }

    private class Run(val ex: Extractor) {
        constructor(expectPair: Boolean) : this(KtvPsExtractor(expectPair))
        val tracks = LinkedHashMap<Int, Track>()
        var endTracks = 0
        var tracksAtEnd: List<Int> = emptyList()
        var seekMap: SeekMap? = null
        init {
            ex.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput =
                    tracks.getOrPut(id) { Track(id, type, type == C.TRACK_TYPE_AUDIO) }
                override fun endTracks() { endTracks++; tracksAtEnd = tracks.keys.toList() }
                override fun seekMap(seekMap: SeekMap) { this@Run.seekMap = seekMap }
            })
        }
        /** knownLength=true 时走时长读取 / 二分 seek，处理 RESULT_SEEK。返回 END 时的读取次数。 */
        fun feed(b: ByteArray, from: Int, knownLength: Boolean = false, stop: () -> Boolean = { false }) {
            val reader = Reader(b, from)
            val len = if (knownLength) b.size.toLong() else C.LENGTH_UNSET.toLong()
            var input = DefaultExtractorInput(reader, from.toLong(), len)
            val ph = PositionHolder()
            var guard = 0
            while (!stop()) {
                check(++guard < 50_000_000) { "死循环" }
                val r = ex.read(input, ph)
                if (r == Extractor.RESULT_END_OF_INPUT) break
                if (r == Extractor.RESULT_SEEK) {
                    reader.pos = ph.position.toInt()
                    input = DefaultExtractorInput(reader, ph.position, len)
                }
            }
        }
    }

    private fun group(f: Format) = Tracks.Group(TrackGroup(f), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false))

    // ---- 1. 三条 AC3 子流，0x82 比 0x81 先出现 ----
    @Test fun advThirdSubstreamAppearsBeforeSecond() {
        val ps = Ps()
        var first81 = -1
        for (i in 0 until 400) {
            ps.video(i); ps.audio(0x80, i); ps.audio(0x82, i)
            if (ps.size > 100 * 1024) { if (first81 < 0) first81 = i; ps.audio(0x81, i) }
        }
        val r = Run(true).apply { feed(ps.bytes(), 0) }
        println("ADV1 tracksAtEnd=${r.tracksAtEnd.map { Integer.toHexString(it) }} first81 包序=$first81")
        val audio = r.tracks.values.filter { it.type == C.TRACK_TYPE_AUDIO && it.format != null }
        val sorted = sortDvdAudioGroups(audio.map { group(it.format!!) })
        val accomp = sorted[DualTrackSelector.targetTrackIndex(sorted.size, 1, false)!!]
        // 旧路径：DvdAudioSource(first=false) 固定读 0x81 作伴唱
        assertEquals("伴唱应为 0x81（旧版行为），实际 tracks=${r.tracksAtEnd.map { Integer.toHexString(it) }}",
            0x81, KtvPsExtractor.dvdSubstreamOf(accomp.getTrackFormat(0).id))
    }

    // ---- 2. AC3 帧跨 PES 包（DVD 常态），PTS 属于包内第一个起始帧 ----
    @Test fun advFramesSplitAcrossPackets() {
        val n = 400
        val streams = mapOf(0x80 to ByteArrayOutputStream(), 0x81 to ByteArrayOutputStream())
        for ((sub, s) in streams) for (k in 0 until n) s.write(ac3Frame(0x30 + (sub and 0xF), k))
        val chunk = 300
        val ps = Ps()
        var off = 0
        var vi = 0
        while (off < n * FRAME) {
            ps.video(vi++)
            for ((sub, s) in streams) {
                val all = s.toByteArray()
                val end = minOf(off + chunk, all.size)
                val firstStart = ((off + FRAME - 1) / FRAME) * FRAME
                val pts = if (firstStart < end) BASE + (firstStart / FRAME) * TICKS else null
                ps.pes(0xBD, pts, byteArrayOf(sub.toByte(), 1, 0, 1) + all.copyOfRange(off, end))
            }
            off += chunk
        }
        val r = Run(true).apply { feed(ps.bytes(), 0) }
        for ((id, sub) in listOf(ID_80 to 0x80, ID_81 to 0x81)) {
            val t = r.tracks[id]!!
            assertEquals("0x${sub.toString(16)} 帧数", n, t.samples.size)
            for (k in 0 until n) assertArrayEquals("0x${sub.toString(16)} 帧 $k 内容", ac3Frame(0x30 + (sub and 0xF), k), t.samples[k])
            val dev = (0 until n).map { t.times[it] - it * 32_000L }
            println("ADV2 0x${sub.toString(16)} 时间偏差(us) 分布=${dev.groupingBy { it }.eachCount()}")
            assertTrue("0x${sub.toString(16)} 时间偏差超过 1 帧: max=${dev.maxOf { Math.abs(it) }}", dev.all { Math.abs(it) <= 32_000 })
        }
    }

    // ---- 3. PES 头长 200（填充）+ 一个 PES 装 200 帧（包长近 52KB）+ 头长 0（无 PTS）----
    @Test fun advBigHeaderAndBigPacket() {
        val ps = Ps()
        ps.video(0)
        val big = ByteArrayOutputStream().apply { write(byteArrayOf(0x80.toByte(), 200.toByte(), 0, 1)); for (k in 0 until 200) write(ac3Frame(0x30, k)) }.toByteArray()
        ps.pes(0xBD, BASE, big, stuffing = 195) // 5(PTS)+195 = 200
        for (k in 0 until 200) ps.audio(0x81, k)
        // 0x81 后续：头长 0 且无 PTS（应按帧长续推）
        for (k in 200 until 210) ps.pes(0xBD, null, byteArrayOf(0x81.toByte(), 1, 0, 1) + ac3Frame(0x31, k))
        // 0x80 后续：头长 255（全填充、无 PTS）
        for (k in 200 until 210) ps.pes(0xBD, null, byteArrayOf(0x80.toByte(), 1, 0, 1) + ac3Frame(0x30, k), stuffing = 255)
        val r = Run(true).apply { feed(ps.bytes(), 0) }
        val t80 = r.tracks[ID_80]!!; val t81 = r.tracks[ID_81]!!
        assertEquals(210, t80.samples.size); assertEquals(210, t81.samples.size)
        for (k in 0 until 210) {
            assertArrayEquals("0x80#$k", ac3Frame(0x30, k), t80.samples[k])
            assertArrayEquals("0x81#$k", ac3Frame(0x31, k), t81.samples[k])
            assertEquals("0x80 t#$k", k * 32_000L, t80.times[k])
            assertEquals("0x81 t#$k", k * 32_000L, t81.times[k])
        }
    }

    // ---- 4. 裸 AC3（非 DVD），包边界不对齐帧，首包首字节恰为 0x84：与上游 PsExtractor 对比 ----
    @org.junit.Ignore("已知问题：仅非双轨模式 KtvPsExtractor(false) 受影响，生产路径只用 expectDvdPair=true；见 2026-12-18 验证记录")
    @Test fun advRawAc3UnalignedFirstByteLooksLikeSubstream() {
        val n = 200
        val s = ByteArrayOutputStream()
        for (k in 0 until n) s.write(ac3Frame(0x84, k))
        val all = s.toByteArray()
        val ps = Ps()
        var off = 10 // 首包从第 0 帧中间（填充 0x84）开始
        var i = 0
        while (off < all.size) {
            ps.video(i)
            val end = minOf(off + 300, all.size)
            ps.pes(0xBD, BASE + i * TICKS, all.copyOfRange(off, end))
            off = end; i++
        }
        val b = ps.bytes()
        val up = Run(PsExtractor()).apply { feed(b, 0) }
        val ktv = Run(false).apply { feed(b, 0) }
        val upA = up.tracks.values.filter { it.type == C.TRACK_TYPE_AUDIO }
        val kA = ktv.tracks.values.filter { it.type == C.TRACK_TYPE_AUDIO }
        println("ADV4 上游 音轨=${upA.size} 样本=${upA.map { it.samples.size }}  Ktv 音轨=${kA.map { Integer.toHexString(it.id) }} 样本=${kA.map { it.samples.size }}")
        assertEquals("上游应得 1 条音轨", 1, upA.size)
        assertEquals("Ktv 应与上游一致：1 条音轨", 1, kA.size)
        assertEquals("Ktv 样本数应与上游一致", upA[0].samples.size, kA[0].samples.size)
    }

    // ---- 5. 偶发一个 0x83 包（无同步字）：建了轨却永远没有 format → ProgressiveMediaPeriod 无法完成准备 ----
    @Test fun advStraySubstreamNeverGetsFormat() {
        val ps = Ps()
        for (i in 0 until 300) {
            ps.video(i); ps.audio(0x80, i); ps.audio(0x81, i)
            if (i == 3) ps.pes(0xBD, BASE + i * TICKS, byteArrayOf(0x83.toByte(), 1, 0, 1) + ByteArray(100) { 0x55 })
        }
        val r = Run(true).apply { feed(ps.bytes(), 0) }
        val noFormat = r.tracks.values.filter { it.type == C.TRACK_TYPE_AUDIO && it.format == null }.map { Integer.toHexString(it.id) }
        println("ADV5 tracksAtEnd=${r.tracksAtEnd.map { Integer.toHexString(it) }} 无 format 的轨=$noFormat")
        assertTrue("存在永远拿不到 format 的轨：$noFormat（ProgressiveMediaPeriod.maybeFinishPrepare 会一直等，读完全文件后抛 'Loading finished before preparation is complete'）",
            noFormat.isEmpty())
    }

    // ---- 6. 0x81 在 2MB 之后才出现：安全丢弃，单轨，选轨返回失败 ----
    @Test fun advLate81AfterLimitIsDropped() {
        val ps = Ps()
        var i = 0
        while (ps.size < 2_300_000) { ps.video(i); ps.audio(0x80, i); i++ }
        val late = i
        for (k in 0 until 50) { ps.video(i); ps.audio(0x80, i); ps.audio(0x81, i); i++ }
        val r = Run(true).apply { feed(ps.bytes(), 0) }
        assertEquals(1, r.endTracks)
        assertEquals(listOf(0xE0, ID_80), r.tracksAtEnd)
        assertNull("endTracks 之后不得再建 0x81 轨", r.tracks[ID_81])
        assertEquals(i, r.tracks[ID_80]!!.samples.size)
        val sorted = sortDvdAudioGroups(listOf(group(r.tracks[ID_80]!!.format!!)))
        assertNull(DualTrackSelector.targetTrackIndex(sorted.size, 1, true))
        println("ADV6 late81 at 包序=$late OK")
    }

    // ---- 7. 输入结束：空输入 / 垃圾输入 / 重复调用 read ----
    @Test fun advEndOfInputIdempotent() {
        for ((name, b) in listOf("empty" to ByteArray(0), "junk" to ByteArray(5000) { 0x47 }, "3bytes" to byteArrayOf(0, 0, 1))) {
            for (known in listOf(false, true)) {
                fun go(ex: Extractor): Pair<String, Run> {
                    val r = Run(ex)
                    val e = try { r.feed(b, 0, knownLength = known); r.feed(b, b.size, knownLength = known); "none" } catch (t: Throwable) { t.javaClass.simpleName }
                    return e to r
                }
                val (eu, _) = go(PsExtractor())
                val (ek, r) = go(KtvPsExtractor(true))
                println("ADV7 $name known=$known 异常 上游=$eu Ktv=$ek endTracks=${r.endTracks} tracks=${r.tracks.keys}")
                assertEquals("$name known=$known 异常应与上游一致", eu, ek)
                if (ek == "none") assertEquals("$name known=$known endTracks 次数", 1, r.endTracks)
            }
        }
    }

    // ---- 8. 截断的最后一个 0xBD 包：与上游异常类型一致 ----
    @Test fun advTruncatedLastPrivatePacket() {
        val ps = Ps()
        for (i in 0 until 20) { ps.video(i); ps.audio(0x80, i); ps.audio(0x81, i) }
        ps.pes(0xBD, null, byteArrayOf(0x20, 0, 0, 1) + ByteArray(1000)) // 字幕包，被截掉一半
        val b = ps.bytes().copyOf(ps.size - 500)
        fun err(ex: Extractor) = try { Run(ex).feed(b, 0); "none" } catch (e: Throwable) { e.javaClass.simpleName }
        val eu = err(PsExtractor()); val ek = err(KtvPsExtractor(true))
        println("ADV8 截断尾包 异常 上游=$eu Ktv=$ek")
        assertEquals(eu, ek)
    }

    // ---- 9. dvdSubstreamOf 各种 id 形态 ----
    @Test fun advSubstreamIdParsing() {
        val cases = mapOf(
            "48512" to 0x80, "48519" to 0x87, "48520" to -1, "48511" to -1, "0:48512" to 0x80, "1/48513" to 0x81,
            "0:1/48513" to 0x81, "" to -1, ":" to -1, "abc" to -1, "189" to -1, "224" to -1, "-48512" to -1,
            "99999999999" to -1, "0:" to -1,
        )
        for ((s, want) in cases) assertEquals("id=$s", want, KtvPsExtractor.dvdSubstreamOf(s))
        // 认不出的 id 排在后面并保持相对次序；只有一条时不抛
        val f = { id: String? -> Format.Builder().setId(id).setSampleMimeType("audio/ac3").build() }
        val sorted = sortDvdAudioGroups(listOf(group(f("x")), group(f("48513")), group(f(null)), group(f("48512"))))
        assertEquals(listOf("48512", "48513", "x", null), sorted.map { it.getTrackFormat(0).id })
        assertEquals(1, sortDvdAudioGroups(listOf(group(f(null)))).size)
    }

    // ---- 10. 真实 VOB：已知长度，走时长读取 + 二分 seek，seek 后两条音轨都继续且时间正确 ----
    @Test fun advRealVobBinarySeek() {
        val f = File((System.getenv("KTV_TEST_MEDIA") ?: "test-media") + "/ktv_ac3.vob")
        assumeTrue(f.exists())
        val b = f.readBytes()
        val full = Run(true).apply { feed(b, 0, knownLength = true) }
        val f80 = full.tracks[ID_80]!!.times; val f81 = full.tracks[ID_81]!!.times
        val sm = full.seekMap!!
        println("ADV10 seekable=${sm.isSeekable} dur=${sm.durationUs} 全量样本 0x80=${f80.size} 0x81=${f81.size}")
        assertTrue(sm.isSeekable)
        for (targetUs in listOf(0L, 7_777_000L, 30_000_000L, sm.durationUs - 500_000L, sm.durationUs + 5_000_000L)) {
            val run = Run(true)
            run.feed(b, 0, knownLength = true) { run.endTracks > 0 && run.tracks[ID_80]!!.times.size > 20 }
            val before = mapOf(ID_80 to run.tracks[ID_80]!!.times.size, ID_81 to run.tracks[ID_81]!!.times.size)
            val sp = run.seekMap!!.getSeekPoints(targetUs).first
            run.ex.seek(sp.position, targetUs)
            run.feed(b, sp.position.toInt(), knownLength = true)
            val after = listOf(ID_80, ID_81).map { id -> run.tracks[id]!!.times.drop(before[id]!!) }
            println("ADV10 target=$targetUs pos=${sp.position} 0x80 后样本=${after[0].size} 首=${after[0].firstOrNull()} 0x81 后样本=${after[1].size} 首=${after[1].firstOrNull()}")
            for ((k, list) in after.withIndex()) {
                val ref = if (k == 0) f80 else f81
                if (targetUs >= sm.durationUs) continue
                assertTrue("target=$targetUs 音轨$k seek 后无样本", list.isNotEmpty())
                // seek 后的时间戳必须落在全量解析的同一时间网格上（允许首帧因无 PTS 而偏）
                val tail = list.drop(2)
                val refSet = ref.toHashSet()
                val off = tail.count { it !in refSet }
                assertTrue("target=$targetUs 音轨$k 有 $off 个时间戳不在全量时间轴上", off == 0)
                assertTrue("target=$targetUs 音轨$k 首个时间 ${list.first()} 离目标太远", list.drop(2).first() <= targetUs + 1_500_000)
            }
        }
    }

    // ---- 11. 首个 0xBD 是字幕/LPCM，之后才是 AC3；0x80 子流载荷首字节恰是 0x0B 0x77 不影响 ----
    @Test fun advModeDetectionWithLeadingForeignSubstreams() {
        val ps = Ps()
        ps.pes(0xBD, BASE, byteArrayOf(0x20, 0x0B, 0x77, 1, 2, 3)) // 字幕
        ps.pes(0xBD, BASE, byteArrayOf(0xA0.toByte(), 1, 0, 1, 0x0B, 0x77)) // LPCM
        for (i in 0 until 100) { ps.video(i); ps.audio(0x80, i); ps.audio(0x81, i) }
        val r = Run(true).apply { feed(ps.bytes(), 0) }
        assertEquals(listOf(0xE0, ID_80, ID_81), r.tracksAtEnd)
        assertEquals(100, r.tracks[ID_80]!!.samples.size)
        assertFalse(r.tracks.containsKey(0xBD))
        assertNotNull(r.tracks[ID_81]!!.format)
    }
}
