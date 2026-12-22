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
import androidx.media3.extractor.ts.KtvPsExtractor
import androidx.media3.extractor.ts.PsExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * KtvPsExtractor 时间戳回归测试：DVD 片源每个 GOP 只有首帧所在 PES 带 PTS，官方 PsExtractor 会把其余帧时间戳
 * 记成 0（真机每秒只上屏 2 帧）。修正版必须按显示顺序 temporal_reference 补出与真实 PTS 一致的时间戳。
 *
 * 测试媒体放在环境变量 KTV_TEST_MEDIA 指定的目录（不在仓库里），文件不存在时用 Assume 跳过。生成方式（60 秒、720x480、29.97fps、GOP 15、IBBPBB）：
 *   ffmpeg -f lavfi -i testsrc2=size=720x480:rate=30000/1001 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 60 \
 *     -c:v mpeg2video -b:v 8M -g 15 -bf 2 -c:a ac3 -b:a 192k -f vob  ktv_ac3.vob     (每帧带 PTS 的真值)
 *   ffmpeg ... -c:a mp2 -b:a 192k -f mpeg ktv_mp2.mpg
 * 仿 DVD：strip_pts.py in out —— 抹掉不含 GOP 头的视频 PES(0xE0) 的 PTS（只保留 GOP 首帧所在 PES）：
 *   python3 strip_pts.py ktv_ac3.vob dvdlike_ac3.vob ; python3 strip_pts.py ktv_mp2.mpg dvdlike_mp2.mpg
 * 音频变体：strip_audio_pts.py in out —— 在 dvdlike 基础上再抹掉每隔一个音频 PES 的 PTS（保留第 1 个）：
 *   python3 strip_audio_pts.py dvdlike_mp2.mpg dvdlike_noaudpts_mp2.mpg
 * 单 AC3 音轨：ffmpeg -f lavfi -i testsrc2=size=720x480:rate=30000/1001 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 60 \
 *     -c:v mpeg2video -b:v 8M -g 15 -bf 2 -c:a ac3 -b:a 192k -f vob ktvone_ac3.vob
 *   python3 strip_pts.py ktvone_ac3.vob dvdlike_one_ac3.vob ; python3 strip_audio_pts.py dvdlike_one_ac3.vob dvdlike_one_noaudpts_ac3.vob
 * 视频对比用的 AC3 双轨文件去掉音频：python3 drop_ac3.py ktv_ac3.vob ktv_ac3_vonly.vob（dvdlike 同理）
 * 视频真值：ffprobe -v error -select_streams v:0 -show_entries packet=pts,dts,flags -of csv=p=0 X > X.vpackets.csv
 */
class KtvPsTimestampTest {
    private val dir = (System.getenv("KTV_TEST_MEDIA") ?: "test-media") + "/"
    private class Sample(val timeUs: Long, val key: Boolean)

    private class Rec(val sink: ArrayList<Sample>?) : TrackOutput {
        var fmt: Format? = null
        override fun format(format: Format) { fmt = format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val b = ByteArray(length); val n = input.read(b, 0, length); return if (n < 0) -1 else n
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { data.skipBytes(length) }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            sink!!.add(Sample(timeUs, flags and C.BUFFER_FLAG_KEY_FRAME != 0))
        }
    }

    private class FileReader(val raf: RandomAccessFile) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = raf.read(buffer, offset, length)
    }

    private class Parsed(val video: List<Sample>, val tracks: List<List<Sample>>, val error: String?)

    private fun parse(name: String, ktv: Boolean): Parsed {
        val raf = RandomAccessFile(dir + name, "r")
        val total = raf.length()
        val reader = FileReader(raf)
        val video = ArrayList<Sample>(); val tracks = ArrayList<List<Sample>>()
        val out = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput =
                Rec(if (type == C.TRACK_TYPE_VIDEO) video else ArrayList<Sample>().also { tracks.add(it) })
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        }
        val ex: Extractor = if (ktv) KtvPsExtractor() else PsExtractor()
        ex.init(out)
        var input = DefaultExtractorInput(reader, 0, total)
        val ph = PositionHolder()
        var error: String? = null
        while (true) {
            val r = try { ex.read(input, ph) } catch (e: Exception) { error = "$e @${input.position}"; break }
            if (r == Extractor.RESULT_END_OF_INPUT) break
            if (r == Extractor.RESULT_SEEK) {   // 读时长要跳到文件尾，之后回到 0
                raf.seek(ph.position)
                input = DefaultExtractorInput(reader, ph.position, total)
            }
        }
        raf.close()
        return Parsed(video, tracks, error)
    }

    private fun need(vararg names: String) {
        for (n in names) assumeTrue("缺少测试媒体 $n，跳过", File(dir + n).exists())
    }

    private fun maxDiff(a: List<Sample>, b: List<Sample>): Long {
        val n = minOf(a.size, b.size)
        return (0 until n).maxOfOrNull { Math.abs(a[it].timeUs - b[it].timeUs) } ?: 0L
    }

    /** ffprobe 导出的真值：每行 pts,dts,flags（解码顺序，90kHz；个别包 pts 为 N/A）。换算与 Media3 TimestampAdjuster 一致：以第一个 DTS 为 0 点。 */
    private fun truthVideo(csv: String): List<Sample> {
        val rows = File(dir + csv).readLines().filter { it.isNotBlank() }.map { it.split(",") }
        val base = rows[0][1].toLong()
        return rows.map { Sample(if (it[0] == "N/A") C.TIME_UNSET else (it[0].toLong() - base) * 1_000_000L / 90_000L, it[2].startsWith("K")) }
    }

    /** 与真值比较（真值为 N/A 的样本不比）。 */
    private fun maxVideoDiff(truth: List<Sample>, got: List<Sample>): Long =
        truth.indices.filter { truth[it].timeUs != C.TIME_UNSET }.maxOf { Math.abs(truth[it].timeUs - got[it].timeUs) }

    /** 全部样本按时间排序后必须是 29.97fps 的整齐网格：无重复、相邻差 33366/33367。 */
    private fun assertGrid(got: List<Sample>) {
        val t = got.map { it.timeUs }.sorted()
        val bad = t.zipWithNext { a, b -> b - a }.count { it != 33366L && it != 33367L }
        assertEquals("显示时间网格异常处数", 0, bad)
    }

    /** truthCsv: ffprobe 真值；vOnly: 视频对比用的（无 AC3 的）文件；full: 带音频的完整文件。 */
    private fun checkPair(truthCsv: String, truth: String, dvdlike: String) {
        need(truthCsv, truth, dvdlike)
        val tv = truthVideo(truthCsv)
        val official = parse(truth, false)
        val ktvOnTruth = parse(truth, true)
        val ktvOnDvd = parse(dvdlike, true)
        val offOnDvd = parse(dvdlike, false)
        println("== $truth / $dvdlike ==  ffprobe 真值视频帧=${tv.size}")
        println("官方-真值文件 视频=${official.video.size} timeUs==0 的=${official.video.count { it.timeUs == 0L }} 异常=${official.error}")
        println("官方-仿DVD 视频=${offOnDvd.video.size} timeUs==0 的=${offOnDvd.video.count { it.timeUs == 0L }} 异常=${offOnDvd.error}")
        println("修正版-仿DVD 视频=${ktvOnDvd.video.size} 异常=${ktvOnDvd.error}")
        assertEquals(tv.size, ktvOnDvd.video.size)
        for (i in tv.indices) assertEquals("视频#$i 关键帧", tv[i].key, ktvOnDvd.video[i].key)
        val md = maxVideoDiff(tv, ktvOnDvd.video)
        assertGrid(ktvOnDvd.video)
        println("修正版-仿DVD vs ffprobe真值：最大时间戳误差=${md}us")
        assertTrue("最大误差 ${md}us > 100us", md <= 100)
        // 不能把正常文件弄坏：官方在该文件上给出非 0 时间戳的样本（有 PTS 的），修正版必须逐个完全一致；样本数、关键帧一致。
        assertEquals(official.video.size, ktvOnTruth.video.size)
        var same = 0
        for (i in official.video.indices) {
            assertEquals("真值文件 视频#$i 关键帧", official.video[i].key, ktvOnTruth.video[i].key)
            if (official.video[i].timeUs != 0L || i == 0) {
                assertEquals("真值文件 视频#$i 时间", official.video[i].timeUs, ktvOnTruth.video[i].timeUs); same++
            }
        }
        val mt = maxVideoDiff(tv, ktvOnTruth.video)
        assertGrid(ktvOnTruth.video)
        println("修正版-真值文件：与官方逐个相同的(官方有PTS)样本=$same，全部样本对 ffprobe 真值最大误差=${mt}us")
        assertTrue(mt <= 100)
    }

    @Test fun vobAc3Video() = checkPair("ktv_ac3.vob.vpackets.csv", "ktv_ac3_vonly.vob", "dvdlike_ac3_vonly.vob")
    @Test fun mpgMp2Video() = checkPair("ktv_mp2.mpg.vpackets.csv", "ktv_mp2.mpg", "dvdlike_mp2.mpg")

    /**
     * 带音频的变体（每个音频流每隔一个 PES 无 PTS）。音频帧是等长的，理想时间轴 = 第一帧时间 + k × 帧长（AC3 32000us，MP2 24000us）。
     * 官方 Ac3Reader/MpegAudioReader 把 PES 的 PTS 打在“跨 PES 边界的那一帧”上，即使有 PTS 的包也会有 ±1 帧的偏差（官方对
     * 真值文件同样如此，不属于本改动），所以要求：修正版在变体上与理想时间轴的偏差 ≤ 2 帧（实测 mp2 1 帧、AC3 2 帧，与官方相同），且不比官方在真值文件上的偏差更差；
     * 官方在变体上会出现 timeUs 回到 0（偏差达 60 秒）作为对照。mp2 文件含两条音轨（0xC0、0xC1），逐轨检查；
     * AC3 用单音轨文件（ffmpeg 的双 AC3 轨 VOB 共用 0xBD 流，Media3 的 PsExtractor 分不开，官方在其上时间戳混乱并在 32.8MB 处
     * 抛 AIOOBE，与本改动无关）。
     */
    private fun checkAudioVariant(truthCsv: String, truth: String, variant: String, frameUs: Long) {
        need(truthCsv, truth, variant)
        val official = parse(truth, false)
        // 样本数以修正版在真值文件上的结果为准：DVD 子流头（4 字节）现在由修正版剥掉，官方把它混进 AC3 数据，
        // 在 ktvone_ac3.vob 上少出 1 帧（官方 1874，修正版与 ffprobe 都是 1875）。
        val ktvTruth = parse(truth, true)
        val v = parse(variant, true)
        val off = parse(variant, false)
        println("== 音频变体 $variant ==  音轨数 官方=${official.tracks.size} 修正版=${v.tracks.size} 异常 官方=${official.error} 修正版=${v.error}")
        assertEquals(official.tracks.size, v.tracks.size)
        assertTrue(official.tracks.isNotEmpty())
        fun gridErr(x: List<Sample>) = x.indices.maxOf { Math.abs(x[it].timeUs - (x[0].timeUs + it * frameUs)) }
        for (t in official.tracks.indices) {
            val a = official.tracks[t]; val b = v.tracks[t]; val k = ktvTruth.tracks[t]
            val ev = gridErr(b); val eo = gridErr(a)
            println("音轨$t: 样本 真值文件(官方)=${a.size} 真值文件(修正版)=${k.size} 变体(修正版)=${b.size} | 偏离理想时间轴最大: 官方-真值文件=${eo}us 修正版-变体=${ev}us 官方-变体=${gridErr(off.tracks[t])}us(其中timeUs==0 的样本=${off.tracks[t].count { it.timeUs == 0L }})")
            assertEquals(k.size, b.size)
            assertTrue("修正版不得比官方少帧", k.size >= a.size)
            assertTrue("音轨$t 偏离理想时间轴 ${ev}us", ev <= 2 * frameUs)
            assertTrue(ev <= eo)
        }
        val tv = truthVideo(truthCsv)
        val vm = maxVideoDiff(tv, v.video)
        println("视频 ${v.video.size}/${tv.size} 最大误差=${vm}us")
        assertEquals(tv.size, v.video.size)
        assertTrue(vm <= 100)
    }

    @Test fun audioWithoutPtsAc3() = checkAudioVariant("ktvone_ac3.vob.vpackets.csv", "ktvone_ac3.vob", "dvdlike_one_noaudpts_ac3.vob", 32000)
    @Test fun audioWithoutPtsMp2() = checkAudioVariant("ktv_mp2.mpg.vpackets.csv", "ktv_mp2.mpg", "dvdlike_noaudpts_mp2.mpg", 24000)
}
