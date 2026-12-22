package com.local.ktv

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.KtvH262Reader
import androidx.media3.extractor.ts.KtvPsExtractor
import androidx.media3.extractor.ts.PsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/** 独立验证：对 KtvPsExtractor / KtvH262Reader 构造反例。只打印结果，失败条件汇总在最后的断言里。 */
class VerifyKtvPsAttackTest {
    private val dir = (System.getenv("KTV_TEST_MEDIA") ?: "test-media") + "/"
    data class S(val t: Long, val key: Boolean, val size: Int)

    private class Rec(val sink: ArrayList<S>) : TrackOutput {
        override fun format(format: Format) {}
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val b = ByteArray(length); val n = input.read(b, 0, length); return if (n < 0) -1 else n
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { data.skipBytes(length) }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            sink.add(S(timeUs, flags and C.BUFFER_FLAG_KEY_FRAME != 0, size))
        }
    }

    private class BytesReader(val b: ByteArray, var pos: Int) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= b.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, b.size - pos); System.arraycopy(b, pos, buffer, offset, n); pos += n; return n
        }
    }

    class Parsed(val video: ArrayList<S>, val audio: ArrayList<ArrayList<S>>, var error: String?)

    /** seekAt: 读到第几个视频样本后调用 seek(timeUs)；rawSeekPos: 不知道长度时直接从字节位置开始读（模拟中途起读）。 */
    private fun parse(b: ByteArray, ktv: Boolean, seekAfter: Int = -1, seekUs: Long = 0, rawStart: Int = -1): Parsed {
        val video = ArrayList<S>(); val audio = ArrayList<ArrayList<S>>()
        val out = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput =
                Rec(if (type == C.TRACK_TYPE_VIDEO) video else ArrayList<S>().also { audio.add(it) })
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }
        val ex: Extractor = if (ktv) KtvPsExtractor() else PsExtractor()
        ex.init(out)
        val known = rawStart < 0
        val start = if (known) 0 else rawStart
        val reader = BytesReader(b, start)
        var input = DefaultExtractorInput(reader, start.toLong(), if (known) b.size.toLong() else C.LENGTH_UNSET.toLong())
        val ph = PositionHolder()
        var r = Parsed(video, audio, null)
        var seeked = false
        var guard = 0
        while (true) {
            if (++guard > 50_000_000) { r.error = "死循环?"; break }
            if (!seeked && seekAfter >= 0 && video.size >= seekAfter) {
                seeked = true
                video.add(S(Long.MIN_VALUE, false, -1)) // 分隔标记
                ex.seek(input.position, seekUs)
            }
            val res = try { ex.read(input, ph) } catch (e: Throwable) { r.error = "$e @${input.position}"; break }
            if (res == Extractor.RESULT_END_OF_INPUT) break
            if (res == Extractor.RESULT_SEEK) {
                reader.pos = ph.position.toInt()
                input = DefaultExtractorInput(reader, ph.position, b.size.toLong())
            }
        }
        return r
    }

    // ---- PS 视频 PES 改写（同长度，把 PTS 换成填充 0xFF）----
    private fun videoPes(b: ByteArray): List<Int> {
        val res = ArrayList<Int>(); var p = 0
        while (p + 9 <= b.size) {
            if (b[p] == 0.toByte() && b[p + 1] == 0.toByte() && b[p + 2] == 1.toByte()) {
                val sid = b[p + 3].toInt() and 255
                if (sid == 0xBA) { p += 14 + (b[p + 13].toInt() and 7); continue }
                if (sid >= 0xBB) {
                    val len = ((b[p + 4].toInt() and 255) shl 8) or (b[p + 5].toInt() and 255)
                    if (sid == 0xE0 && (b[p + 6].toInt() and 0xC0) == 0x80) res.add(p)
                    p += 6 + len; continue
                }
            }
            p++
        }
        return res
    }
    private fun hasPts(b: ByteArray, p: Int) = (b[p + 7].toInt() and 0x80) != 0
    private fun strip(b: ByteArray, p: Int) {
        val f2 = b[p + 7].toInt() and 255
        if (f2 and 0xC0 == 0) return
        val k = if (f2 and 0xC0 == 0x80) 5 else 10
        b[p + 7] = (f2 and 0x3F).toByte()
        for (i in 0 until k) b[p + 9 + i] = 0xFF.toByte()
    }
    private fun containsCode(b: ByteArray, from: Int, to: Int, code: Int): Boolean {
        var i = from
        while (i + 3 < to) { if (b[i] == 0.toByte() && b[i + 1] == 0.toByte() && b[i + 2] == 1.toByte() && (b[i + 3].toInt() and 255) == code) return true; i++ }
        return false
    }
    private fun pesEnd(b: ByteArray, p: Int) = p + 6 + (((b[p + 4].toInt() and 255) shl 8) or (b[p + 5].toInt() and 255))
    private fun pay(b: ByteArray, p: Int) = p + 9 + (b[p + 8].toInt() and 255)

    /** DVD 式：只保留含 GOP/序列头的 PES 的 PTS。 */
    private fun stripDvd(src: ByteArray): ByteArray {
        val b = src.copyOf()
        for (p in videoPes(b)) {
            val e = minOf(pesEnd(b, p), b.size)
            if (!containsCode(b, pay(b, p), e, 0xB8) && !containsCode(b, pay(b, p), e, 0xB3)) strip(b, p)
        }
        return b
    }
    /** 随机：每个带 PTS 的视频 PES 以概率 prob 抹掉（含 GOP 首帧）。 */
    private fun stripRandom(src: ByteArray, seed: Int, prob: Double): ByteArray {
        val b = src.copyOf(); val rnd = Random(seed)
        for (p in videoPes(b)) if (hasPts(b, p) && rnd.nextDouble() < prob) strip(b, p)
        return b
    }
    /** 全部 GOP 首帧也抹掉，只留最开头 keep 个带 PTS 的 PES。 */
    private fun stripAllAfter(src: ByteArray, keep: Int): ByteArray {
        val b = src.copyOf(); var k = 0
        for (p in videoPes(b)) if (hasPts(b, p)) { if (k >= keep) strip(b, p); k++ }
        return b
    }
    /** 开头 n 个带 PTS 的 PES 全抹掉，之后 DVD 式。 */
    private fun stripHead(src: ByteArray, n: Int): ByteArray {
        val b = stripDvd(src); var k = 0
        for (p in videoPes(src)) if (hasPts(src, p)) { if (k < n) strip(b, p); k++ }
        return b
    }

    private fun truth(name: String): List<Long> {
        val rows = File(dir + "$name.csv").readLines().filter { it.isNotBlank() }.map { it.split(",") }
        val base = rows[0][1].toLong()
        return rows.map { if (it[0] == "N/A") C.TIME_UNSET else (it[0].toLong() - base) * 1_000_000L / 90_000L }
    }
    private fun truthKeys(name: String) = File(dir + "$name.csv").readLines().filter { it.isNotBlank() }.map { it.split(",")[2].startsWith("K") }

    private val failures = ArrayList<String>()

    /** 允许整体常数偏移（TimestampAdjuster 以首个带 PTS 的包为 0 点）；开头被丢的样本按尾部对齐。 */
    private fun cmp(tag: String, name: String, got: Parsed, record: Boolean = true): Long {
        val tv = truth(name); val keys = truthKeys(name)
        val v = got.video
        val shift = maxOf(0, tv.size - v.size)
        val pairs = (0 until v.size).mapNotNull { i -> val j = i + shift; if (j < tv.size && tv[j] != C.TIME_UNSET) Triple(i, j, tv[j] - v[i].t) else null }
        val off = pairs.groupingBy { it.third / 1000 }.eachCount().maxByOrNull { it.value }?.key?.let { k -> pairs.filter { it.third / 1000 == k }.map { it.third }.sorted().let { it[it.size / 2] } } ?: 0L
        var maxd = 0L; var worst: Triple<Int, Int, Long>? = null
        for (p in pairs) { val d = Math.abs(p.third - off); if (d > maxd) { maxd = d; worst = p } }
        val keyBad = (0 until v.size).count { val j = it + shift; j < keys.size && keys[j] != v[it].key }
        val sorted = v.map { it.t }.sorted()
        val dup = sorted.zipWithNext().count { it.first == it.second }
        val back = v.map { it.t }.let { t -> (0 until t.size).count { i -> t.subList(i + 1, minOf(t.size, i + 6)).any { it < t[i] - 300_000 } } }
        val line = "[$tag] $name 样本 真值=${tv.size} 得到=${v.size} 偏移=${off}us 去偏移后最大误差=${maxd}us(@真值帧${worst?.second} 真=${worst?.let { tv[it.second] }} 得=${worst?.let { v[it.first].t }}) 关键帧不一致=$keyBad 重复时间=$dup 显示序倒退>300ms=$back 异常=${got.error}"
        println(line)
        if (record && (maxd > 100 || v.size > tv.size || keyBad != 0 || got.error != null)) failures += line
        return maxd
    }

    private val names = listOf(
        "pal_cgop_g12_bf2", "pal_ogop_g15_bf3", "pal_g18_bf0", "ntsc_g15_bf1", "ntsc_ogop_g18_bf2",
        "ntsc_il_g15_bf2", "pal_il_g12_bf2", "film_g12_bf2", "film_soft", "ntsc_long_g300_bf2",
    )

    private fun load(n: String): ByteArray? = File("$dir$n.vob").takeIf { it.exists() }?.readBytes()

    @Test fun matrixDvdLike() {
        assumeTrue(File(dir).exists())
        for (n in names) {
            val b = load(n) ?: continue
            cmp("官方-全PTS", n, parse(b, false), record = false)
            cmp("KTV-全PTS", n, parse(b, true))
            cmp("KTV-DVD式", n, parse(stripDvd(b), true))
            cmp("KTV-只留前3个PTS", n, parse(stripAllAfter(b, 3), true))
            cmp("KTV-开头2个GOP无PTS", n, parse(stripHead(b, 2), true))
            // 全PTS文件逐样本与官方一致
            val o = parse(b, false).video; val k = parse(b, true).video
            val diffIdx = o.indices.filter { it >= k.size || o[it] != k[it] }
            val diff = diffIdx.size
            println("  全PTS 与官方不同的样本=$diff (官方=${o.size} KTV=${k.size}) " + diffIdx.take(5).map { "#$it 官方=${o[it]} KTV=${k.getOrNull(it)}" })
            if (diff != 0 || o.size != k.size) failures += "$n 全PTS 与官方不一致 $diff"
        }
        println("FAILURES:\n" + failures.joinToString("\n"))
    }

    @Test fun debugOne() {
        assumeTrue(File(dir).exists())
        for ((n, seed) in listOf("pal_ogop_g15_bf3" to 6, "pal_cgop_g12_bf2" to 15, "ntsc_il_g15_bf2" to 6)) {
            val b = load(n)!!
            val tv = truth(n)
            val st = stripRandom(b, seed, 0.9)
            val g = parse(st, true).video
            val o = parse(b, true).video
            // 哪些 PES 保留了 PTS
            val kept = videoPes(st).count { hasPts(st, it) }
            println("DEBUG $n seed=$seed 保留PTS的PES=$kept 得到=${g.size} 完整=${o.size}")
            // 按 size 对齐
            val bySize = HashMap<Int, Int>(); o.forEachIndexed { i, s -> bySize[s.size] = i }
            for (x in g.take(40)) { val i = bySize[x.size] ?: -1; println("  size=${x.size} key=${x.key} 得=${x.t} 完整解析#$i=${if (i >= 0) o[i].t else null} 差=${if (i>=0) x.t - o[i].t else null}") }
        }
    }

    /** 从每个视频 PES 处起读（模拟 seek 落点），检查起读后前 60 个样本与完整解析相差一个常数。 */
    @Test fun startAtEveryPes() {
        assumeTrue(File(dir).exists())
        for (n in names) {
            val src = load(n) ?: continue
            for ((label, b0) in listOf("全PTS" to src, "DVD式" to stripDvd(src), "随机0.5" to stripRandom(src, 3, 0.5))) {
                val full = parse(b0, true).video
                val bySize = HashMap<Int, Long>(); val dupSize = HashSet<Int>()
                for (x in full) { if (bySize.put(x.size, x.t) != null) dupSize += x.size }
                var badPos = 0; var tried = 0; var example = ""
                val pes = videoPes(b0)
                for (pi in pes.indices step 3) {
                    val p = pes[pi]
                    val b = b0.copyOfRange(0, minOf(b0.size, p + 1_500_000))
                    val got = parse(b, true, rawStart = p).video.take(60).filter { it.size !in dupSize && it.size in bySize }
                    if (got.size < 10) continue
                    tried++
                    val d = got.map { bySize[it.size]!! - it.t }
                    val off = d.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
                    val bad = d.withIndex().filter { Math.abs(it.value - off) > 100 }
                    if (bad.isNotEmpty()) {
                        badPos++
                        if (example.isEmpty()) example = "pos=$p 偏差帧(样本序号:偏差us)=" + bad.take(6).map { "${it.index}:${it.value - off}" }
                    }
                }
                val line = "[逐PES起读 $label] $n 试了$tried 个落点，前60样本出现非常数偏差的落点=$badPos $example"
                println(line)
                if (badPos > 0) failures += line
            }
        }
        println("FAILURES(${failures.size}):\n" + failures.joinToString("\n"))
    }

    /** PTS 33 位回绕、拼接（时间回退/跳变）：DVD 式抹 PTS 后与全 PTS 的 KTV 结果逐样本比较；全 PTS 与官方比较（官方为 0 的除外）。 */
    @Test fun wrapAndConcat() {
        assumeTrue(File(dir).exists())
        for (n in listOf("wrap_pal", "wrap_ntsc", "concat_back", "concat_jump")) {
            val b = load(n) ?: continue
            val off = parse(b, false).video; val full = parse(b, true).video
            val o2 = off.indices.count { off[it].t != 0L && (it >= full.size || off[it] != full[it]) }
            for ((label, st) in listOf("DVD式" to stripDvd(b), "随机0.5" to stripRandom(b, 5, 0.5), "随机0.9" to stripRandom(b, 5, 0.9))) {
                val got = parse(st, true)
                val g = got.video
                val shift = full.size - g.size
                val d = g.indices.map { full[it + maxOf(0, shift)].t - g[it].t }
                val c = d.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: 0
                val bad = d.withIndex().filter { Math.abs(it.value - c) > 100 }
                val line = "[回绕/拼接 $label] $n 全PTS样本=${full.size} 官方不同(非0)=$o2 得到=${g.size} 偏差帧=${bad.size} 例=${bad.take(8).map { "#${it.index + maxOf(0, shift)}:${it.value - c}" }} 时间范围=${g.minOfOrNull { it.t }}..${g.maxOfOrNull { it.t }} 异常=${got.error}"
                println(line)
                if (bad.isNotEmpty() || o2 != 0 || got.error != null) failures += line
            }
        }
        println("FAILURES(${failures.size}):\n" + failures.joinToString("\n"))
    }

    @Test fun randomStrip() {
        assumeTrue(File(dir).exists())
        for (n in names) {
            val b = load(n) ?: continue
            for (seed in 1..20) for (prob in doubleArrayOf(0.5, 0.9)) {
                cmp("KTV-随机抹 seed=$seed p=$prob", n, parse(stripRandom(b, seed, prob), true))
            }
        }
        println("FAILURES(${failures.size}):\n" + failures.take(80).joinToString("\n"))
    }

    /** 中途 seek（有长度：走二分查找）与从任意字节起读（无长度）。检查 seek 后的样本是完整解析结果的连续子序列。 */
    @Test fun seeks() {
        assumeTrue(File(dir).exists())
        for (n in names) {
            val src = load(n) ?: continue
            for ((label, b) in listOf("全PTS" to src, "DVD式" to stripDvd(src))) {
                val full = parse(b, true).video
                val fullSet = full.associateBy { it.size to it.t }
                for (target in longArrayOf(0, 1_234_567, 5_000_000, 9_876_543, 11_500_000)) {
                    val p = parse(b, true, seekAfter = 40, seekUs = target)
                    val after = p.video.dropWhile { it.t != Long.MIN_VALUE }.drop(1)
                    val notInFull = after.count { (it.size to it.t) !in fullSet }
                    val first = after.take(3).map { it.t }
                    val back = after.zipWithNext().count { it.second.t < it.first.t - 200_000 }
                    val line = "[seek $label] $n target=$target 之后样本=${after.size} 不在完整结果中的=$notInFull 前3个时间=$first 倒退>200ms=$back 异常=${p.error}"
                    println(line)
                    if (notInFull != 0 || p.error != null) failures += line
                }
                for (frac in doubleArrayOf(0.13, 0.37, 0.61, 0.89)) {
                    val pos = (b.size * frac).toInt()
                    val p = parse(b, true, rawStart = pos)
                    val po = parse(b, false, rawStart = pos)
                    // 起读位置后，时间无绝对基准（TimestampAdjuster 以首个 DTS 为 0），比较相邻差
                    val fullDiffs = full.zipWithNext().map { (it.first.size to (it.second.t - it.first.t)) }.toSet()
                    val got = p.video
                    val bad = got.zipWithNext().count { (it.first.size to (it.second.t - it.first.t)) !in fullDiffs }
                    val line = "[起读 $label] $n pos=$pos 样本=${got.size} 与完整结果相邻差不符=$bad 前3个时间=${got.take(3).map { it.t }} 异常=${p.error} 官方同位置样本=${po.video.size}"
                    println(line)
                    if (bad != 0 || p.error != null) failures += line
                }
            }
        }
        println("FAILURES(${failures.size}):\n" + failures.joinToString("\n"))
    }

    /** 直接给 KtvH262Reader 喂数据：同一 PES 切成 1 字节/随机小块 consume，与整包 consume 结果逐样本一致。 */
    @Test fun choppedConsume() {
        assumeTrue(File(dir).exists())
        for (n in names) {
            val src = load(n) ?: continue
            for ((label, b) in listOf("全PTS" to src, "DVD式" to stripDvd(src))) {
                val pes = videoPes(b).map { p ->
                    val pts = if (hasPts(b, p)) {
                        val q = p + 9
                        val v = ((b[q].toLong() and 0x0E) shl 29) or ((b[q + 1].toLong() and 255) shl 22) or
                            ((b[q + 2].toLong() and 0xFE) shl 14) or ((b[q + 3].toLong() and 255) shl 7) or ((b[q + 4].toLong() and 0xFE) shr 1)
                        v * 1_000_000L / 90_000L
                    } else C.TIME_UNSET
                    pts to b.copyOfRange(pay(b, p), minOf(pesEnd(b, p), b.size))
                }
                fun run(chunk: (Random) -> Int): List<S> {
                    val r = KtvH262Reader("video/mp2p")
                    val sink = ArrayList<S>()
                    val out = object : ExtractorOutput {
                        override fun track(id: Int, type: Int): TrackOutput = Rec(sink)
                        override fun endTracks() {}
                        override fun seekMap(seekMap: SeekMap) {}
                    }
                    r.createTracks(out, TsPayloadReader.TrackIdGenerator(0xE0, 0x100))
                    val rnd = Random(7)
                    for ((pts, data) in pes) {
                        r.packetStarted(pts, 0)
                        var o = 0
                        while (o < data.size) {
                            val c = minOf(chunk(rnd), data.size - o)
                            r.consume(ParsableByteArray(data.copyOfRange(o, o + c)))
                            o += c
                        }
                        r.packetFinished()
                    }
                    r.endOfInputReached()
                    return sink
                }
                val whole = run { Int.MAX_VALUE }
                for ((cl, f) in listOf<Pair<String, (Random) -> Int>>("1B" to { 1 }, "2B" to { 2 }, "3B" to { 3 }, "5B" to { 5 }, "rand1-7" to { it.nextInt(1, 8) })) {
                    val got = run(f)
                    val diff = whole.indices.count { it >= got.size || whole[it] != got[it] }
                    val line = "[切碎 $label $cl] $n 整包样本=${whole.size} 切碎样本=${got.size} 不同=$diff"
                    println(line)
                    if (diff != 0 || got.size != whole.size) failures += line
                }
            }
        }
        println("FAILURES(${failures.size}):\n" + failures.joinToString("\n"))
    }
}
