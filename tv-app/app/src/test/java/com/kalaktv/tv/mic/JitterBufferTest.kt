package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

/**
 * 用模拟时钟驱动 JitterBuffer：
 *  - 发送端：每包 pkt 帧，按 rate*(1+drift) 的时钟发出，到达时刻 = max(上一包到达, 发送 + 随机延迟)（FIFO 网络）；
 *  - 播放端：每 chunk/rate 秒读一次（输出设备时钟）。
 */
class JitterBufferTest {
    private val rate = 48000

    private class Sim(
        val jb: JitterBuffer, val rate: Int, val pkt: Int, val chunk: Int,
        val driftPpm: Double = 0.0, val maxDelayMs: Double = 0.0, seed: Long = 1,
        /** 在 [stallStartSec, stallStartSec+stallSec) 内发出的包，全部推迟到停顿结束时才到达 */
        val stallStartSec: Double = -1.0, val stallSec: Double = 0.0,
        val skipSeq: Set<Long> = emptySet(),
    ) {
        private val rnd = Random(seed)
        private var seq = 0L
        private var lastArrival = 0.0
        private var nextArrival = 0.0
        private var nextSeq = 0L
        private var nextSent = 0.0
        private var haveNext = false
        private val sendPeriod = pkt.toDouble() / (rate * (1.0 + driftPpm * 1e-6))
        private val readPeriod = chunk.toDouble() / rate
        private val out = ShortArray(chunk)
        var now = 0.0
        val samplesOut = ArrayList<Short>()
        var recordOut = false

        private fun prepare() {
            if (haveNext) return
            nextSeq = seq++
            nextSent = nextSeq * sendPeriod
            var arr = nextSent + rnd.nextDouble() * maxDelayMs / 1000.0
            if (stallSec > 0 && nextSent >= stallStartSec && nextSent < stallStartSec + stallSec) arr = stallStartSec + stallSec
            arr = maxOf(arr, lastArrival)
            lastArrival = arr; nextArrival = arr; haveNext = true
        }

        /** 推进到 untilSec；每次读取后回调 onRead(当前时间)。 */
        fun run(untilSec: Double, onRead: (Double) -> Unit = {}) {
            var nextRead = (Math.floor(now / readPeriod) + 1) * readPeriod
            while (true) {
                prepare()
                if (nextArrival <= nextRead) {
                    if (nextArrival > untilSec) break
                    now = nextArrival
                    if (nextSeq !in skipSeq) {
                        val s = ShortArray(pkt) { 1000 }
                        jb.onPacket(nextSeq, rate, s, pkt, (nextArrival * 1e9).toLong())
                    }
                    haveNext = false
                } else {
                    if (nextRead > untilSec) break
                    now = nextRead
                    val got = jb.read(out, chunk)
                    if (recordOut) for (v in out) samplesOut.add(v)
                    onRead(now)
                    nextRead += readPeriod
                }
            }
            now = untilSec
        }
    }

    private fun driftCase(pkt: Int, chunk: Int, ppm: Double, manual: Int = 0) {
        val jb = JitterBuffer(); jb.manualTargetMs = manual
        val sim = Sim(jb, rate, pkt, chunk, driftPpm = ppm)
        val settle = 150.0
        var worst = 0.0
        var underAtSettle = -1
        sim.run(600.0) { t ->
            if (t >= settle) {
                if (underAtSettle < 0) underAtSettle = jb.underruns.get()
                worst = maxOf(worst, abs(jb.smoothedMs - jb.effectiveTargetMs))
            }
        }
        val tag = "pkt=$pkt chunk=$chunk drift=${ppm}ppm manual=$manual"
        assertEquals("$tag 硬修剪", 0, jb.trimmed.get())
        assertEquals("$tag 稳定后欠载", underAtSettle, jb.underruns.get())
        assertTrue("$tag 平滑缓冲偏离目标 ${worst} ms", worst <= 5.0)
        assertEquals("$tag 丢包", 0L, jb.lost.get())
    }

    @Test fun drift_fast_sender_300ppm_all_combos() {
        for (pkt in listOf(128, 512)) for (chunk in listOf(384, 864)) driftCase(pkt, chunk, +300.0)
    }

    @Test fun drift_slow_sender_300ppm_all_combos() {
        for (pkt in listOf(128, 512)) for (chunk in listOf(384, 864)) driftCase(pkt, chunk, -300.0)
    }

    @Test fun drift_manual_target_40ms() {
        driftCase(512, 384, +300.0, manual = 40)
        driftCase(128, 864, -300.0, manual = 40)
    }

    @Test fun manual_target_is_tracked() {
        val jb = JitterBuffer(); jb.manualTargetMs = 50
        val sim = Sim(jb, rate, 512, 384, driftPpm = 200.0)
        sim.run(200.0)
        assertEquals(50.0, jb.effectiveTargetMs, 0.001)
        assertEquals(50.0, jb.smoothedMs, 5.0)
        assertTrue(!jb.isAuto)
    }

    @Test fun auto_target_converges_under_jitter() {
        val jb = JitterBuffer()
        val sim = Sim(jb, rate, 512, 384, maxDelayMs = 15.0, seed = 7)
        var underAt = -1
        sim.run(120.0) { t -> if (t >= 60.0 && underAt < 0) underAt = jb.underruns.get() }
        // 期望 ≈ 抖动(≤15) + chunk 8 + 包 10.7 ≈ 34 ms
        assertTrue("抖动读数 ${jb.jitterMs}", jb.jitterMs in 10.0..16.0)
        assertTrue("目标 ${jb.effectiveTargetMs}", jb.effectiveTargetMs in 25.0..45.0)
        assertEquals("稳定后欠载不再增长", underAt, jb.underruns.get())
        assertEquals(0, jb.trimmed.get())
        assertTrue(jb.isAuto)
    }

    @Test fun auto_target_follows_jitter_down_slowly() {
        val jb = JitterBuffer()
        val sim = Sim(jb, rate, 512, 384, maxDelayMs = 0.0)
        sim.run(60.0)
        // 无抖动：目标应落在 chunk + 包时长 附近，且不低于下限 8 ms
        assertTrue("目标 ${jb.effectiveTargetMs}", jb.effectiveTargetMs in 8.0..25.0)
    }

    private fun stallCase(manual: Int) {
        val jb = JitterBuffer(); jb.manualTargetMs = manual
        val sim = Sim(jb, rate, 512, 384, stallStartSec = 60.0, stallSec = 0.5)
        sim.run(59.9)
        assertEquals(0, jb.trimmed.get())
        sim.run(65.0)
        // 原断言：卡顿后应触发安全网修剪（trimmed ≥ 1）。现在卡顿 = 欠载，突发积压在重新起播那一刻就被直接丢掉（restartDrops），
        // 不再等平滑缓冲越过 目标+100 ms 才修剪；两种机制至少触发其一，且起播丢弃必须发生。
        assertTrue("卡顿后应在重新起播时丢掉积压", jb.restartDrops.get() >= 1)
        assertTrue("卡顿后应丢掉积压（起播丢弃或安全网修剪）", jb.trimmed.get() + jb.restartDrops.get() >= 1)
        val trimAfterBurst = jb.trimmed.get()
        val dropAfterBurst = jb.restartDrops.get()
        val under = jb.underruns.get()
        var worst = 0.0
        sim.run(200.0) { t -> if (t >= 120.0) worst = maxOf(worst, abs(jb.smoothedMs - jb.effectiveTargetMs)) }
        assertEquals("恢复后不再修剪", trimAfterBurst, jb.trimmed.get())
        assertEquals("恢复后不再起播丢弃", dropAfterBurst, jb.restartDrops.get())
        assertEquals("恢复后不再欠载", under, jb.underruns.get())
        assertTrue("恢复后偏离 $worst", worst <= 5.0)
        assertTrue("缓冲应回到目标附近 ${jb.bufferedMs}", jb.bufferedMs < jb.effectiveTargetMs + 20)
    }

    @Test fun stall_burst_trim_manual() = stallCase(30)
    @Test fun stall_burst_trim_auto() = stallCase(0)

    /** 欠载后重新起播那一刻：缓冲量高出起播门槛的部分直接丢掉（计 restartDrops，不计 trimmed）；首次起播不丢。 */
    @Test fun restart_after_underrun_drops_excess_to_target() {
        val jb = JitterBuffer(); jb.manualTargetMs = 30
        val out = ShortArray(384)
        val data = ShortArray(480) { 1000 }
        var seq = 0L
        // 首次起播：一次塞进 100 ms，起播时不丢
        repeat(10) { jb.onPacket(seq++, rate, data, 480, 0L) }
        assertEquals(384, jb.read(out, 384))
        assertEquals(0, jb.restartDrops.get())
        assertTrue(jb.bufferedMs > 80)
        // 读空 → 欠载
        while (jb.read(out, 384) > 0) {}
        assertEquals(1, jb.underruns.get())
        // 卡顿后突发到达 200 ms 积压
        repeat(20) { jb.onPacket(seq++, rate, data, 480, 0L) }
        assertEquals(384, jb.read(out, 384))
        assertEquals(1, jb.restartDrops.get())
        assertEquals(0, jb.trimmed.get())
        // 丢到目标（30 ms）后读走一个 chunk（8 ms）
        assertEquals(30.0 - 8.0, jb.bufferedMs, 0.05)
        assertTrue(jb.restartDroppedFrames.get() > 160 * 48)
        // 再次欠载后：缓冲没到目标时继续预缓冲（不起播、不丢），到了目标再起播并丢掉多出的部分
        while (jb.read(out, 384) > 0) {}
        assertEquals(2, jb.underruns.get())
        val leftover = jb.bufferedMs                          // 欠载时环里剩下的不足一个 chunk 的样本
        assertTrue(leftover < 8.1)
        jb.onPacket(seq++, rate, data, 480, 0L)               // +10 ms，仍低于 30 ms
        assertEquals(0, jb.read(out, 384))
        assertEquals(1, jb.restartDrops.get())
        repeat(3) { jb.onPacket(seq++, rate, data, 480, 0L) } // 共 leftover + 40 ms
        assertEquals(384, jb.read(out, 384))
        assertEquals(2, jb.restartDrops.get())
        assertEquals(22.0, jb.bufferedMs, 0.05)
    }

    @Test fun lost_packet_filled_with_silence_keeps_timeline() {
        val jb = JitterBuffer(); jb.manualTargetMs = 40
        val skip = 30L
        val sim = Sim(jb, rate, 480, 384, skipSeq = setOf(skip))
        sim.recordOut = true
        sim.run(2.0)
        assertEquals(1L, jb.lost.get())
        // 输出里应出现恰好约 480 个连续 0（一个包的时长），其余有声部分不再有 0
        val o = sim.samplesOut
        var i = 0; var zeroRuns = ArrayList<Int>()
        var started = false
        while (i < o.size) {
            if (o[i].toInt() != 0) started = true
            if (started && o[i].toInt() == 0) {
                var j = i; while (j < o.size && o[j].toInt() == 0) j++
                zeroRuns.add(j - i); i = j
            } else i++
        }
        assertEquals("起播后只应有一段静音: $zeroRuns", 1, zeroRuns.size)
        assertTrue("静音长度 ${zeroRuns[0]}", abs(zeroRuns[0] - 480) <= 6)
    }

    @Test fun late_packet_dropped_and_not_double_counted() {
        val jb = JitterBuffer()
        val s = ShortArray(256) { 5 }
        jb.onPacket(0, rate, s, 256, 0)
        jb.onPacket(2, rate, s, 256, 1_000_000)  // 丢 1
        assertEquals(1L, jb.lost.get())
        val ok = jb.onPacket(1, rate, s, 256, 2_000_000) // 迟到
        assertTrue(!ok)
        assertEquals(1L, jb.late.get())
        assertEquals(0L, jb.lost.get())
        // 缓冲里是 0,(静音1包),2 共 3 包
        assertEquals(3 * 256 * 1000.0 / rate, jb.bufferedMs, 0.01)
    }

    @Test fun seq_rewind_resets_session() {
        val jb = JitterBuffer(); jb.manualTargetMs = 20
        val s = ShortArray(256) { 5 }
        for (q in 0L until 100L) jb.onPacket(q, rate, s, 256, q * 5_000_000)
        assertTrue(jb.bufferedMs > 400)
        jb.onPacket(0, rate, s, 256, 600_000_000L) // 序号从 0 重来（回退 100 > 50）
        assertEquals(256 * 1000.0 / rate, jb.bufferedMs, 0.01) // 旧内容被清空
        assertEquals(0L, jb.lost.get())
        assertEquals(0L, jb.late.get())
        jb.onPacket(1, rate, s, 256, 605_000_000L)
        assertEquals(0L, jb.lost.get())
        assertEquals(2 * 256 * 1000.0 / rate, jb.bufferedMs, 0.01)
    }

    @Test fun reset_clears_buffer_but_keeps_counters() {
        val jb = JitterBuffer()
        val s = ShortArray(256) { 5 }
        jb.onPacket(0, rate, s, 256, 0); jb.onPacket(5, rate, s, 256, 1)
        val lost = jb.lost.get()
        jb.reset()
        assertEquals(0.0, jb.bufferedMs, 0.0)
        assertEquals(lost, jb.lost.get())
        jb.onPacket(0, rate, s, 256, 2) // reset 后序号从头开始不算丢包
        assertEquals(lost, jb.lost.get())
    }

    @Test fun underrun_outputs_silence_and_reprebuffers() {
        val jb = JitterBuffer(); jb.manualTargetMs = 20
        val out = ShortArray(384) { 9 }
        assertEquals(0, jb.read(out, 384))
        assertTrue(out.all { it.toInt() == 0 })
        val s = ShortArray(2048) { 1000 }
        jb.onPacket(0, rate, s, 2048, 0)
        // 新设计：生效目标下限 = chunk 8 + 包 42.7 + 余量 5 = 55.7 ms，一个 2048 帧包（42.7 ms）不够起播，补第二个包
        jb.onPacket(1, rate, s, 2048, 42_666_667)
        assertEquals(384, jb.read(out, 384))
        // 抽干 → 欠载
        var u = jb.underruns.get()
        repeat(20) { jb.read(out, 384) }
        assertTrue(jb.underruns.get() > u)
    }

    @Test fun ratio_is_clamped_to_half_percent() {
        val jb = JitterBuffer(); jb.manualTargetMs = 10
        val sim = Sim(jb, rate, 512, 384, driftPpm = 20000.0) // 2% 漂移，远超控制范围
        var maxAbs = 0.0
        sim.run(30.0) { maxAbs = maxOf(maxAbs, abs(jb.ratioPpm)) }
        assertTrue("比率 $maxAbs ppm", maxAbs <= 5000.0 + 1e-6)
    }
}
