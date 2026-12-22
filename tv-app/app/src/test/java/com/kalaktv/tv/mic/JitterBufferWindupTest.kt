package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 回归：真机上观察到平滑缓冲已贴住目标（29.3 / 29.4 ms），重采样比率却停在 +4975 ppm，
 * 抖动缓冲欠载约每 7 秒一次。原因是积分项在多次"缓冲偏高"后饱和，之后无法在不欠载的前提下退出。
 */
class JitterBufferWindupTest {
    private val rate = 48000

    /** 反复出现的短卡顿（每次都低于安全网阈值）结束后，控制器必须自己回到稳定，不能持续欠载。 */
    private fun repeatedStalls(pkt: Int, chunk: Int, manual: Int) {
        val jb = JitterBuffer(); jb.manualTargetMs = manual
        val pktSec = pkt.toDouble() / rate
        val readSec = chunk.toDouble() / rate
        val out = ShortArray(chunk)
        val data = ShortArray(pkt) { 1000 }
        var seq = 0L
        var lastArr = 0.0
        var nextRead = readSec
        var underAtQuiet = -1
        val end = 260.0
        while (true) {
            val sent = seq * pktSec
            // 10~70 s 内每 4 秒卡 90 ms：这段时间发出的包全部在卡顿结束时一起到达
            var arr = sent
            if (sent in 10.0..70.0) {
                val ph = sent % 4.0
                if (ph < 0.09) arr = sent - ph + 0.09
            }
            arr = maxOf(arr, lastArr)
            if (arr > end && nextRead > end) break
            if (arr <= nextRead) {
                jb.onPacket(seq, rate, data, pkt, (arr * 1e9).toLong())
                seq++; lastArr = arr
            } else {
                jb.read(out, chunk)
                if (nextRead >= 130.0 && underAtQuiet < 0) underAtQuiet = jb.underruns.get()
                nextRead += readSec
            }
        }
        val tag = "pkt=$pkt chunk=$chunk manual=$manual"
        assertEquals("$tag 卡顿结束 60 s 后仍在欠载", underAtQuiet, jb.underruns.get())
        assertTrue("$tag 无漂移时比率应回到 0 附近，实际 ${jb.ratioPpm} ppm", abs(jb.ratioPpm) < 500.0)
        assertTrue("$tag 平滑缓冲 ${jb.smoothedMs} 应贴住目标 ${jb.effectiveTargetMs}",
            abs(jb.smoothedMs - jb.effectiveTargetMs) <= 5.0)
    }

    @Test fun repeated_short_stalls_do_not_wind_up_128() = repeatedStalls(128, 384, 30)
    @Test fun repeated_short_stalls_do_not_wind_up_512() = repeatedStalls(512, 384, 30)
    @Test fun repeated_short_stalls_do_not_wind_up_auto() = repeatedStalls(128, 384, 0)
}
