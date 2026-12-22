package com.local.ktv

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.KtvH262Reader
import androidx.media3.extractor.ts.TsPayloadReader
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/** 独立验证：合成 MPEG-2 视频基本流，按任意 PES 边界切包后直接喂 KtvH262Reader。 */
class VerifyKtvH262SyntheticTest {
    private val frameUs = 40_000L // 25fps
    private var picStartConvention = false
    class Pic(val tr: Int, val type: Int, val displayUs: Long, val gopHeader: Boolean, val ptsWanted: Boolean, val fieldPair: Boolean = false)

    private fun seqHeader(o: ByteArrayOutputStream) {
        o.write(byteArrayOf(0, 0, 1, 0xB3.toByte(), 0x2D, 0x02, 0x40, 0x23, 0xFF.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x18))
        o.write(byteArrayOf(0, 0, 1, 0xB5.toByte(), 0x14, 0x8A.toByte(), 0x00, 0x01, 0x00, 0x00))
    }

    /** 返回 ES 字节、每个 AU 的起始偏移及其 PTS（不需要的为 UNSET）、每个样本的期望时间。 */
    private fun build(pics: List<Pic>, seqEveryGop: Boolean): Triple<ByteArray, List<Pair<Int, Long>>, List<Long>> {
        val o = ByteArrayOutputStream(); val aus = ArrayList<Pair<Int, Long>>(); val expect = ArrayList<Long>()
        var first = true
        for (p in pics) {
            val start = o.size()
            if (first || (p.gopHeader && seqEveryGop)) seqHeader(o)
            if (p.gopHeader) o.write(byteArrayOf(0, 0, 1, 0xB8.toByte(), 0x00, 0x08, 0x00, 0x00))
            first = false
            aus += (if (picStartConvention) o.size() else start) to (if (p.ptsWanted) p.displayUs else C.TIME_UNSET)
            val fields = if (p.fieldPair) 2 else 1
            for (f in 0 until fields) {
                if (f == 1) aus += o.size() to C.TIME_UNSET
                o.write(byteArrayOf(0, 0, 1, 0, (p.tr shr 2).toByte(), (((p.tr and 3) shl 6) or (p.type shl 3)).toByte(), 0xFF.toByte(), 0xF8.toByte()))
                o.write(ByteArray(300 + (p.tr * 7) % 200) { 0x55 })
                expect += p.displayUs
            }
        }
        return Triple(o.toByteArray(), aus, expect)
    }

    private fun run(es: ByteArray, aus: List<Pair<Int, Long>>, rnd: Random, maxPes: Int): List<Long> {
        val r = KtvH262Reader("video/mp2p")
        val sink = ArrayList<Long>()
        val out = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
                override fun format(format: Format) {}
                override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = throw UnsupportedOperationException()
                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { data.skipBytes(length) }
                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) { sink += timeUs }
            }
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }
        r.createTracks(out, TsPayloadReader.TrackIdGenerator(0xE0, 0x100))
        // 按 13818-1：PES 的 PTS 属于在该 PES 内开始的第一个 AU（AU 首字节所在包）
        var pos = 0; var ai = 0
        while (pos < es.size) {
            val len = minOf(es.size - pos, rnd.nextInt(1, maxPes + 1))
            while (ai < aus.size && aus[ai].first < pos) ai++
            val pts = if (ai < aus.size && aus[ai].first < pos + len) aus[ai].second else C.TIME_UNSET
            r.packetStarted(pts, 0)
            r.consume(ParsableByteArray(es.copyOfRange(pos, pos + len)))
            r.packetFinished()
            pos += len
        }
        r.endOfInputReached()
        return sink
    }

    private fun gops(n: Int, gopLen: Int, bf: Int, closed: Boolean, ptsRule: (Int, Int) -> Boolean, trOffset: (Int) -> Int = { 0 }, noGop: Boolean = false, fields: Boolean = false): List<Pic> {
        val res = ArrayList<Pic>(); var idx = 0
        for (g in 0 until n) {
            // 显示顺序 0..gopLen-1；开放 GOP 时 I 在 tr=bf
            val disp = ArrayList<Pair<Int, Int>>() // tr,type
            val anchors = if (closed) (0 until gopLen step (bf + 1)) else (bf until gopLen step (bf + 1))
            val order = ArrayList<Pair<Int, Int>>()
            var prevAnchor = if (closed) -1 else -1
            for ((ai, a) in anchors.withIndex()) {
                order += a to (if (ai == 0) 1 else 2)
                for (bb in (prevAnchor + 1) until a) order += bb to 3
                prevAnchor = a
            }
            for (bb in (prevAnchor + 1) until gopLen) order += bb to 3 // 尾部 B（开放 GOP 指向下一 GOP）
            disp.addAll(order)
            for ((k, p) in disp.withIndex()) {
                val tr = (p.first + trOffset(g)) and 1023
                res += Pic(tr, p.second, 1_000_000L + (g * gopLen + p.first) * frameUs, k == 0 && !noGop, ptsRule(g, k), fields)
                idx++
            }
        }
        return res
    }

    private fun check(tag: String, pics: List<Pic>, seqEveryGop: Boolean = true) {
        val (es, aus, expect) = build(pics, seqEveryGop)
        for ((ml, seed) in listOf(1 to 1, 2 to 2, 7 to 3, 50 to 4, 400 to 5, 2048 to 6, 100000 to 7)) {
            val got = run(es, aus, Random(seed), ml)
            val n = minOf(got.size, expect.size)
            val shift = expect.size - got.size
            var maxd = 0L; var at = -1
            for (i in 0 until got.size) { val j = i + maxOf(0, shift); val d = Math.abs(got[i] - expect[j]); if (d > maxd) { maxd = d; at = j } }
            val dups = got.sorted().zipWithNext().count { it.first == it.second }
            println("[$tag PES≤$ml] 期望样本=${expect.size} 得到=${got.size} 最大误差=${maxd}us@$at${if (at >= 0) " 期望=${expect[at]} 得=${got[at - maxOf(0, shift)]}" else ""} 重复时间=$dups")
        }
    }

    @Test fun synthetic() {
        check("开放GOP12 bf2 只GOP首帧PTS", gops(20, 12, 2, false, { _, k -> k == 0 }))
        check("封闭GOP15 bf3 只GOP首帧PTS", gops(20, 15, 3, true, { _, k -> k == 0 }))
        check("开放GOP12 只第一帧有PTS", gops(20, 12, 2, false, { g, k -> g == 0 && k == 0 }))
        check("GOP首帧都没PTS、GOP内第5个解码帧有PTS", gops(20, 12, 2, false, { _, k -> k == 4 }))
        check("序列头只出现一次", gops(20, 12, 2, false, { _, k -> k == 0 }), seqEveryGop = false)
        check("场图像(每帧两场同tr)", gops(10, 12, 2, false, { _, k -> k == 0 }, fields = true))
        // 无 GOP 头、tr 连续递增并在 1024 回绕；I 帧都带 PTS
        check("无GOP头 tr连续 I帧带PTS", gops(100, 12, 2, false, { _, k -> k == 0 }, trOffset = { g -> g * 12 }, noGop = true))
        picStartConvention = true
        check("PTS按图像起始码归属 开放GOP12", gops(20, 12, 2, false, { _, k -> k == 0 }))
        picStartConvention = false
        check("无GOP头 tr连续 只首帧带PTS", gops(100, 12, 2, false, { g, k -> g == 0 && k == 0 }, trOffset = { g -> g * 12 }, noGop = true))
    }
}
