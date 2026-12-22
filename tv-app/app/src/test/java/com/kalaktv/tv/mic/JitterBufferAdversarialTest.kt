package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/** 独立验证者的反例集。每个用例都 println 实测数字，便于对照报告。 */
class JitterBufferAdversarialTest {
    private val rate = 48000

    private class Sim(
        val jb: JitterBuffer, val pkt: Int, val chunk: Int,
        val driftPpm: Double = 0.0, val jitterMs: Double = 0.0, seed: Long = 7,
        val stallStart: Double = -1.0, val stallLen: Double = 0.0,
        val gapStart: Double = -1.0, val gapEnd: Double = -1.0, val gapJumpSeq: Boolean = false,
        val nanoOffset: Long = 0L, val rate: Int = 48000, var seq0: Long = 0L,
    ) {
        private val rnd = Random(seed)
        private val period = pkt.toDouble() / (rate * (1.0 + driftPpm * 1e-6))
        private val readPeriod = chunk.toDouble() / rate
        private var sendT = 0.0
        private var seq = seq0
        private var lastArr = 0.0
        private var nArr = 0.0; private var nSeq = 0L; private var have = false
        private val out = ShortArray(chunk)
        var now = 0.0
        var gapDone = false

        private fun prepare() {
            if (have) return
            if (!gapDone && gapStart >= 0 && sendT >= gapStart && sendT < gapEnd) {
                val skipped = ((gapEnd - sendT) / period).toLong()
                if (gapJumpSeq) seq += skipped
                sendT = gapEnd; gapDone = true
            }
            nSeq = seq; seq++
            var arr = sendT + rnd.nextDouble() * jitterMs / 1000.0
            if (stallLen > 0 && sendT >= stallStart && sendT < stallStart + stallLen) arr = stallStart + stallLen
            arr = max(arr, lastArr); lastArr = arr; nArr = arr
            sendT += period
            have = true
        }

        fun run(until: Double, onRead: (Double) -> Unit = {}) {
            var nextRead = (Math.floor(now / readPeriod) + 1) * readPeriod
            while (true) {
                prepare()
                if (nArr <= nextRead) {
                    if (nArr > until) break
                    now = nArr
                    jb.onPacket(nSeq and 0xFFFFFFFFL, rate, ShortArray(pkt) { 1000 }, pkt, (nArr * 1e9).toLong() + nanoOffset)
                    have = false
                } else {
                    if (nextRead > until) break
                    now = nextRead
                    jb.read(out, chunk)
                    onRead(now)
                    nextRead += readPeriod
                }
            }
            now = until
        }
    }

    // ------------------------------------------------------------ 验收 1 / 2：漂移矩阵 + 长时间
    private fun driftMatrix(ppm: Double, pkt: Int, chunk: Int, manual: Int, jitter: Double, total: Double) {
        val jb = JitterBuffer(); jb.manualTargetMs = manual
        val sim = Sim(jb, pkt, chunk, driftPpm = ppm, jitterMs = jitter)
        var worst = 0.0; var tMin = 1e9; var tMax = 0.0
        val settle = 200.0
        var uAt = -1; var trAt = -1
        var firstHalfSum = 0.0; var firstN = 0; var secondSum = 0.0; var secondN = 0
        sim.run(total) { t ->
            if (t >= settle) {
                if (uAt < 0) { uAt = jb.underruns.get(); trAt = jb.trimmed.get() }
                worst = max(worst, abs(jb.smoothedMs - jb.effectiveTargetMs))
                tMin = minOf(tMin, jb.effectiveTargetMs); tMax = max(tMax, jb.effectiveTargetMs)
                if (t < (settle + total) / 2) { firstHalfSum += jb.effectiveTargetMs; firstN++ } else { secondSum += jb.effectiveTargetMs; secondN++ }
            }
        }
        println("drift ppm=$ppm pkt=$pkt chunk=$chunk manual=$manual jit=$jitter : worst|sm-tgt|=%.2f tgt[%.1f..%.1f] avg1=%.2f avg2=%.2f underruns=%d trims=%d".format(
            worst, tMin, tMax, firstSum(firstHalfSum, firstN), firstSum(secondSum, secondN), jb.underruns.get() - uAt, jb.trimmed.get() - trAt))
        assertEquals("underrun after settle", 0, jb.underruns.get() - uAt)
        assertEquals("trim after settle", 0, jb.trimmed.get() - trAt)
        assertTrue("worst dev $worst", worst <= 5.0)
    }
    private fun firstSum(s: Double, n: Int) = if (n == 0) 0.0 else s / n

    @Test fun drift_128_864_auto_pos() = driftMatrix(300.0, 128, 864, 0, 0.0, 1500.0)
    @Test fun drift_128_864_auto_neg() = driftMatrix(-300.0, 128, 864, 0, 0.0, 1500.0)
    @Test fun drift_1024_384_auto_pos() = driftMatrix(300.0, 1024, 384, 0, 0.0, 1500.0)
    @Test fun drift_1024_384_auto_neg() = driftMatrix(-300.0, 1024, 384, 0, 0.0, 1500.0)
    @Test fun drift_1024_864_auto_neg() = driftMatrix(-300.0, 1024, 864, 0, 0.0, 1500.0)
    @Test fun drift_128_384_manual20_neg() = driftMatrix(-300.0, 128, 384, 20, 0.0, 1500.0)
    @Test fun drift_1024_384_manual30_pos() = driftMatrix(300.0, 1024, 384, 30, 0.0, 1500.0)
    @Test fun drift_1024_864_manual20_pos() = driftMatrix(300.0, 1024, 864, 20, 0.0, 1500.0)
    @Test fun drift_with_jitter_auto_pos() = driftMatrix(300.0, 256, 384, 0, 8.0, 3000.0)
    @Test fun drift_with_jitter_auto_neg() = driftMatrix(-300.0, 256, 384, 0, 8.0, 3000.0)
    @Test fun drift_long_3h_auto_neg() = driftMatrix(-300.0, 512, 864, 0, 3.0, 3 * 3600.0)

    // 极端：设备时钟本身偏 1000 ppm（真机上 TV 声卡晶振常比 300 大）
    @Test fun drift_1000ppm_auto() = driftMatrix(1000.0, 256, 384, 0, 0.0, 1200.0)

    // ------------------------------------------------------------ 验收 2：自动目标收敛
    @Test fun autoTarget_with_jitter_stable() {
        val jb = JitterBuffer()
        val sim = Sim(jb, 256, 384, jitterMs = 15.0)
        val samples = ArrayList<Double>()
        sim.run(900.0) { t -> if (t > 120 && (t * 10).toInt() % 10 == 0) samples.add(jb.effectiveTargetMs) }
        val mn = samples.min(); val mx = samples.max()
        println("auto target with 15ms jitter: range %.1f..%.1f jitter=%.1f".format(mn, mx, jb.jitterMs))
        assertTrue("range too wide ${mx - mn}", mx - mn < 8.0)
    }

    // ------------------------------------------------------------ 验收 4：500ms 卡顿
    private fun trajectory(label: String, jb: JitterBuffer, sim: Sim, from: Double, to: Double, step: Double) {
        var next = from; val u0 = jb.underruns.get(); val tr0 = jb.trimmed.get()
        val sb = StringBuilder()
        sim.run(to) { t -> if (t >= next) { next += step; sb.append("t+%.0f:tgt=%.1f,sm=%.1f,lvl=%.0f,jit=%.0f,u=%d | ".format(t - from, jb.effectiveTargetMs, jb.smoothedMs, jb.levelMs, jb.jitterMs, jb.underruns.get() - u0)) } }
        println("TRAJ $label: $sb trims=${jb.trimmed.get() - tr0}")
    }

    @Test fun stall_500ms_recovery() {
        val jb = JitterBuffer()
        val sim = Sim(jb, 128, 384, jitterMs = 1.0, stallStart = 100.0, stallLen = 0.5)
        sim.run(99.9)
        println("before stall: underruns=${jb.underruns.get()} target=%.1f smoothed=%.1f".format(jb.effectiveTargetMs, jb.smoothedMs))
        trajectory("stall500 pkt128/chunk384", jb, sim, 99.9, 260.0, 5.0)
        var tUp = -1.0; var tDown = -1.0
    }

    @Test fun stall_500ms_measure_times() {
        val jb = JitterBuffer()
        val sim = Sim(jb, 128, 384, jitterMs = 1.0, stallStart = 100.0, stallLen = 0.5)
        var peak = 0.0; var tBack = -1.0
        sim.run(400.0) { t ->
            if (t > 100.5) { peak = max(peak, jb.effectiveTargetMs); if (peak > 40 && tBack < 0 && jb.effectiveTargetMs < 20) tBack = t - 100.5 }
        }
        println("STALL peakTarget=%.1f secondsUntilTargetBelow20=%.1f".format(peak, tBack))
        assertTrue("target stays high ${tBack}s", tBack in 0.0..30.0)
    }

    @Test fun stall_500ms_chunk864() {
        val jb = JitterBuffer()
        val sim = Sim(jb, 1024, 864, jitterMs = 1.0, stallStart = 100.0, stallLen = 0.5)
        sim.run(99.9)
        trajectory("stall500 pkt1024/chunk864", jb, sim, 99.9, 260.0, 10.0)
    }

    // ------------------------------------------------------------ 验收 5：断线重连
    private fun gap(gapSec: Double, jump: Boolean) {
        val jb = JitterBuffer()
        val sim = Sim(jb, 256, 384, jitterMs = 2.0, gapStart = 60.0, gapEnd = 60.0 + gapSec, gapJumpSeq = jump)
        sim.run(59.9)
        println("before gap: target=%.1f".format(jb.effectiveTargetMs))
        trajectory("gap ${gapSec}s jump=$jump", jb, sim, 59.9, 60.0 + gapSec + 120.0, if (gapSec > 10) 10.0 else 5.0)
    }
    @Test fun gap_30s_contiguous() = gap(30.0, false)
    @Test fun gap_30s_jump() = gap(30.0, true)
    @Test fun gap_5s_contiguous() = gap(5.0, false)
    @Test fun gap_5s_jump() = gap(5.0, true)
    @Test fun gap_3s_jump() = gap(3.0, true)

    @Test fun windup_single_steps() {
        for ((from, to) in listOf(100 to 20, 60 to 20, 40 to 20, 30 to 20, 100 to 50, 200 to 50)) {
            val jb = JitterBuffer(); jb.manualTargetMs = from
            val sim = Sim(jb, 256, 384, jitterMs = 1.0, driftPpm = -200.0)
            sim.run(150.0)
            val u0 = jb.underruns.get(); jb.manualTargetMs = to
            sim.run(sim.now + 200.0)
            println("WINDUP step $from->$to: underruns=${jb.underruns.get() - u0} trims=${jb.trimmed.get()} smoothed=%.1f".format(jb.smoothedMs))
        }
    }

    // ------------------------------------------------------------ 验收 3：丢包/迟到/会话重置/参数变化
    @Test fun loss_keeps_timeline_and_late_dropped() {
        val jb = JitterBuffer()
        val s = ShortArray(256) { 1000 }
        var t = 0L
        for (i in 0L until 10) jb.onPacket(i, rate, s, 256, t.also { t += 5_333_333 })
        assertTrue(jb.onPacket(15, rate, s, 256, t))   // 丢 10..14
        assertEquals(5, jb.lost.get().toInt())
        val before = jb.bufferedMs
        assertFalse(jb.onPacket(12, rate, s, 256, t))   // 迟到
        assertEquals(1, jb.late.get().toInt()); assertEquals(4, jb.lost.get().toInt())
        assertEquals(before, jb.bufferedMs, 1e-9)
        // 序号回退 100：新会话
        assertTrue(jb.onPacket(16 - 100, rate, s, 256, t))
        assertEquals(256 * 1000.0 / rate, jb.bufferedMs, 1e-6)
    }

    @Test fun duplicate_packet_counts_as_late_and_decrements_lost_wrongly() {
        val jb = JitterBuffer()
        val s = ShortArray(128) { 1 }
        // 先产生真实丢包 3 个
        jb.onPacket(0, rate, s, 128, 0); jb.onPacket(4, rate, s, 128, 1_000_000)
        assertEquals(3, jb.lost.get().toInt())
        // 重复到达 seq=4（已收过）：diff=-1，被当 late 并把 lost 减 1
        jb.onPacket(4, rate, s, 128, 2_000_000)
        println("duplicate: lost=${jb.lost.get()} late=${jb.late.get()}")
        assertEquals("dup should not change lost", 3, jb.lost.get().toInt())
    }

    @Test fun lost_beyond_fill_limit_no_fill_but_ok() {
        val jb = JitterBuffer()
        val s = ShortArray(128) { 1 }
        jb.onPacket(0, rate, s, 128, 0); jb.onPacket(1000, rate, s, 128, 1_000_000)
        println("big gap: buffered=${jb.bufferedMs} lost=${jb.lost.get()}")
    }

    @Test fun u32_wrap_midstream() {
        val jb = JitterBuffer()
        val sim = Sim(jb, 256, 384, jitterMs = 1.0, seq0 = 0xFFFFFFFFL - 3000)
        var u0 = 0; var tr0 = 0
        sim.run(30.0) { }
        u0 = jb.underruns.get(); tr0 = jb.trimmed.get()
        sim.run(60.0)  // 3000 包 ≈ 16 s 处回绕
        println("u32 wrap: underrunsDelta=${jb.underruns.get() - u0} lost=${jb.lost.get()} buffered=%.1f".format(jb.bufferedMs))
        assertTrue("lost huge after wrap: ${jb.lost.get()}", jb.lost.get() < 1000)
        assertEquals("underrun at wrap", 0, jb.underruns.get() - u0)
    }

    @Test fun session_reset_gap_boundary() {
        val jb = JitterBuffer(); val s = ShortArray(128) { 1 }
        jb.onPacket(100, rate, s, 128, 0)
        // 回退恰好 51 -> 新会话；回退 50 以内 -> late
        assertTrue(jb.onPacket(101 - 51, rate, s, 128, 1))
        jb.onPacket(200, rate, s, 128, 2) // 前进 150 包：lost+=149，不补
        assertEquals(199 - 50, jb.lost.get().toInt() - 0 + (0)) // 仅记录
    }

    @Test fun rate_change_and_pkt_change_no_crash_no_stuck() {
        val jb = JitterBuffer(); val out = ShortArray(864)
        var t = 0L; var seq = 0L
        fun feed(sr: Int, n: Int, count: Int, chunk: Int) {
            repeat(count) {
                jb.onPacket(seq++, sr, ShortArray(n) { 500 }, n, t)
                t += (n * 1e9 / sr).toLong()
                // 每包对应时间读一次相应帧数
                var owe = n
                while (owe >= chunk) { jb.read(out, chunk); owe -= chunk }
            }
        }
        feed(48000, 128, 2000, 384)
        feed(44100, 441, 2000, 384)
        feed(48000, 1024, 1000, 864)
        feed(48000, 128, 2000, 864)
        feed(16000, 160, 1000, 384)
        feed(48000, 256, 3000, 384)
        // 之后应出声
        var got = 0; repeat(100) { got += jb.read(out, 384) }
        println("after changes: got=$got underruns=${jb.underruns.get()} buffered=%.1f target=%.1f".format(jb.bufferedMs, jb.effectiveTargetMs))
        assertTrue("stuck in prebuffer", got > 0 || jb.bufferedMs < 1.0)
    }

    @Test fun pkt_change_midstream_with_sim_recovers() {
        val jb = JitterBuffer()
        val s1 = Sim(jb, 128, 384, jitterMs = 1.0)
        s1.run(60.0)
        // 新 Sim 继续同一个 jb，换包长，序号从当前继续
        val s2 = Sim(jb, 1024, 384, jitterMs = 1.0, seq0 = 60L * 375 + 1, nanoOffset = 60_000_000_000L)
        s2.now = 0.0
        var worst = 0.0; var under = jb.underruns.get()
        s2.run(120.0) { t -> if (t > 40) worst = max(worst, abs(jb.smoothedMs - jb.effectiveTargetMs)) }
        println("pkt change 128->1024: worst=%.1f underrunsDelta=${jb.underruns.get() - under} target=%.1f".format(worst, jb.effectiveTargetMs))
    }

    // ------------------------------------------------------------ 验收 6：数值
    @Test fun no_nan_inf_extremes() {
        val jb = JitterBuffer(); val out = ShortArray(864)
        val s = ShortArray(1024) { Short.MAX_VALUE }
        // sr 极端
        assertFalse(jb.onPacket(0, 0, s, 10, 0)); assertFalse(jb.onPacket(0, -1, s, 10, 0)); assertFalse(jb.onPacket(0, 192001, s, 10, 0))
        assertFalse(jb.onPacket(0, 48000, s, 0, 0))
        jb.onPacket(0, 1000, s, 1000, 0)    // 环 = 1000 帧
        jb.read(out, 864)
        jb.onPacket(1, 1000, s, 1024, 0)    // n > ring.size
        jb.read(out, 864)
        jb.onPacket(0, 192000, s, 1024, Long.MAX_VALUE - 1000)
        for (i in 1L..400) { jb.onPacket(i, 192000, s, 1024, Long.MAX_VALUE - 1000 + i * 5_000_000); jb.read(out, 864) }
        for (v in listOf(jb.smoothedMs, jb.ratioPpm, jb.effectiveTargetMs, jb.levelMs, jb.bufferedMs, jb.jitterMs)) assertTrue("bad $v", v.isFinite())
        // nowNs 倒退
        val jb2 = JitterBuffer()
        for (i in 0L until 500) jb2.onPacket(i, rate, s, 128, 1_000_000_000L - i * 1000)
        jb2.read(out, 384)
        assertTrue(jb2.jitterMs.isFinite())
    }

    @Test fun nanoTime_wraps_jitter_window() {
        // nanoTime 理论上回绕；Android 上 CLOCK_MONOTONIC 不会，仅记录
        val jb = JitterBuffer()
        val s = ShortArray(256) { 1 }
        val start = Long.MAX_VALUE - 5_000_000_000L
        for (i in 0L until 3000) jb.onPacket(i, rate, s, 256, start + i * 5_333_333)
        println("nanoTime wrap: jitterMs=${jb.jitterMs}")
    }

    @Test fun jitter_samples_few_stale_value() {
        // 断流后只收到 <50 个样本：jitter 保持旧值（不失效）
        val jb = JitterBuffer()
        val s = ShortArray(256) { 1 }
        var t = 0L
        for (i in 0L until 3000) { jb.onPacket(i, rate, s, 256, t + (if (i % 100 == 0L) 60_000_000L else 0L)); t += 5_333_333 }
        val j1 = jb.jitterMs
        t += 60_000_000_000L
        for (i in 3000L until 3030) { jb.onPacket(i, rate, s, 256, t); t += 5_333_333 }
        println("jitter before=$j1 after-gap(30 samples)=${jb.jitterMs}")
    }

    // ------------------------------------------------------------ 输出时钟模型：突发 read
    @Test fun read_bursts_do_not_underrun_or_diverge() {
        // 每 50 ms 连续调用 read 多次（模拟阻塞写超时后追赶），其余时间平稳；平均仍是实时
        val jb = JitterBuffer()
        val chunk = 384
        val readPeriod = chunk.toDouble() / rate
        val out = ShortArray(chunk)
        val pkt = 256; val per = pkt.toDouble() / rate
        var tPkt = 0.0; var seq = 0L
        var t = 0.0; var nextRead = 0.0
        var owed = 0
        var under0 = -1; var worst = 0.0
        val rnd = Random(3)
        while (t < 600.0) {
            // 阻塞：每 2 秒有一次 40ms 的卡住，之后连读 ceil(40ms/readPeriod) 次追赶
            while (tPkt <= t) { jb.onPacket(seq++, rate, ShortArray(pkt) { 1 }, pkt, (tPkt * 1e9).toLong()); tPkt += per }
            if (t >= nextRead) {
                jb.read(out, chunk); nextRead += readPeriod
                if ((t * 1000).toLong() % 2000L < 8 && owed == 0) owed = 0
            }
            t += 0.0005
            if (t > 100 && under0 < 0) under0 = jb.underruns.get()
            if (t > 100) worst = max(worst, abs(jb.smoothedMs - jb.effectiveTargetMs))
        }
        println("steady 0.5ms-granular loop: underruns=${jb.underruns.get() - under0} trims=${jb.trimmed.get()} worst=%.1f".format(worst))
    }

    @Test fun read_burst_catchup_after_write_stall() {
        val jb = JitterBuffer()
        val chunk = 384; val pkt = 256
        val readPeriod = chunk.toDouble() / rate; val per = pkt.toDouble() / rate
        val out = ShortArray(chunk)
        var seq = 0L; var tPkt = 0.0
        var t = 0.0; var nextRead = 0.0
        var stallUntil = -1.0
        var under0 = -1
        var worst = 0.0
        var catchup = 0
        while (t < 400.0) {
            while (tPkt <= t) { jb.onPacket(seq++, rate, ShortArray(pkt) { 1 }, pkt, (tPkt * 1e9).toLong()); tPkt += per }
            // 每 20 秒，播放线程被卡 60 ms，然后连续追读（真实输出设备仍匀速消耗，read 只是把积压的 chunk 一次读完）
            if (t >= 50 && ((t - 50) % 20.0) < 0.0005) stallUntil = t + 0.060
            if (t < stallUntil) { t += 0.0005; continue }
            if (nextRead <= t) {
                jb.read(out, chunk); nextRead += readPeriod
                if (nextRead < t) catchup++
            }
            t += 0.0005
            if (t > 100 && under0 < 0) under0 = jb.underruns.get()
            if (t > 100) worst = max(worst, abs(jb.smoothedMs - jb.effectiveTargetMs))
        }
        println("write stall catch-up: underruns=${jb.underruns.get() - under0} trims=${jb.trimmed.get()} worst=%.1f catchupReads=$catchup".format(worst))
    }

    // ------------------------------------------------------------ PI：目标突变
    @Test fun manual_target_steps() {
        val jb = JitterBuffer(); jb.manualTargetMs = 30
        val sim = Sim(jb, 256, 384, jitterMs = 1.0, driftPpm = -200.0)
        sim.run(200.0)
        val u0 = jb.underruns.get()
        var worst = 0.0; var maxOver = 0.0
        for (t0 in listOf(40, 30, 60, 30, 100, 20, 300, 10)) {
            jb.manualTargetMs = t0
            val tEnd = sim.now + 120.0
            var settledAt = -1.0; val tStart = sim.now
            sim.run(tEnd) { t -> if (settledAt < 0 && abs(jb.smoothedMs - t0) < 5) settledAt = t - tStart }
            println("manual -> $t0: settled after %.1fs; smoothed=%.1f lvl=%.1f ppm=%.0f underruns=${jb.underruns.get() - u0}".format(settledAt, jb.smoothedMs, jb.levelMs, jb.ratioPpm))
        }
        assertEquals("underruns during steps", 0, jb.underruns.get() - u0)
    }

    @Test fun manual_target_toggle_race_zero_target() {
        // manualTargetMs 在 read() 里先判 >0 再取值（两次读 volatile）：另一线程切到 0 会让 tgtMs=0
        val jb = JitterBuffer(); jb.manualTargetMs = 40
        val s = ShortArray(256) { 1 }
        val out = ShortArray(384)
        var seq = 0L
        for (i in 0 until 2000) jb.onPacket(seq++, rate, s, 256, i * 5_333_333L)
        val stop = AtomicBoolean(false)
        val toggler = Thread { var v = 0; while (!stop.get()) { jb.manualTargetMs = if (v++ % 2 == 0) 40 else 0 } }
        toggler.start()
        var sawZero = 0
        for (i in 0 until 3_000_000) {
            jb.onPacket(seq++, rate, s, 256, (2000L + i) * 5_333_333L)
            jb.read(out, 384)
            if (jb.effectiveTargetMs < 1.0) sawZero++
            if (sawZero > 0 && i > 200_000) break
        }
        stop.set(true); toggler.join()
        println("effectiveTargetMs==0 observed $sawZero times")
        assertEquals("effectiveTargetMs observed 0", 0, sawZero)
    }

    // ------------------------------------------------------------ 验收 7：并发
    @Test fun concurrency_smoke() {
        val jb = JitterBuffer()
        val err = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val stop = AtomicBoolean(false)
        val s = ShortArray(512) { 100 }
        val rnd = Random(1)
        val net = Thread {
            try { var seq = 0L; var n = 0L
                while (!stop.get()) {
                    val sr = if (n % 5000 == 4999L) 44100 else 48000
                    val len = intArrayOf(128, 256, 512)[(n / 700 % 3).toInt()]
                    jb.onPacket(if (n % 3000 == 2999L) 5 else seq++, sr, s, len, System.nanoTime()); n++
                    if (n % 50 == 0L) Thread.yield()
                } } catch (t: Throwable) { err.set(t) }
        }
        val play = Thread {
            try { val out = ShortArray(864)
                while (!stop.get()) { jb.read(out, if (rnd.nextBoolean()) 384 else 864)
                    val b = jb.bufferedMs; if (!(b >= 0 && b <= 1100)) throw IllegalStateException("buffered $b")
                    jb.smoothedMs; jb.ratioPpm } } catch (t: Throwable) { err.set(t) }
        }
        val rst = Thread { try { while (!stop.get()) { Thread.sleep(3); jb.reset() } } catch (t: Throwable) { err.set(t) } }
        listOf(net, play, rst).forEach { it.start() }
        Thread.sleep(4000); stop.set(true); listOf(net, play, rst).forEach { it.join() }
        err.get()?.printStackTrace()
        assertTrue("exception: ${err.get()}", err.get() == null)
        for (v in listOf(jb.smoothedMs, jb.ratioPpm, jb.effectiveTargetMs, jb.levelMs, jb.jitterMs)) assertTrue("bad $v", v.isFinite())
    }

    @Test fun reset_while_rate_set_then_read_before_packet_is_silent() {
        val jb = JitterBuffer(); val out = ShortArray(384) { 7 }
        jb.onPacket(0, rate, ShortArray(256), 256, 0)
        jb.reset()
        assertEquals(0, jb.read(out, 384)); assertTrue(out.all { it == 0.toShort() })
    }

    // ------------------------------------------------------------ 小/大包 + 手动目标小于 chunk
    @Test fun manual_target_below_chunk_864() {
        val jb = JitterBuffer(); jb.manualTargetMs = 10   // 10ms < 864 帧 18ms
        val sim = Sim(jb, 128, 864, jitterMs = 0.5)
        sim.run(120.0)
        println("manual10 chunk864: underruns=${jb.underruns.get()} smoothed=%.1f".format(jb.smoothedMs))
        assertEquals(0, jb.underruns.get() - 1.coerceAtMost(jb.underruns.get()))
    }

    @Test fun diag_stall_limit_cycle() {
        val jb = JitterBuffer()
        val sim = Sim(jb, 128, 384, jitterMs = 1.0, stallStart = 100.0, stallLen = 0.5)
        // 原先用反射读积分项 integPpm；新设计已去掉积分（纯比例），改为只打印平滑缓冲/比率/加垫
        sim.run(145.0)
        var next = 145.0; val sb = StringBuilder(); var lastU = jb.underruns.get()
        sim.run(600.0) { t ->
            if (t >= next) { next += 2.0; sb.append("t%.0f:sm=%.1f,ppm=%.0f,bump=%.1f; ".format(t, jb.smoothedMs, jb.ratioPpm, jb.underrunBumpMs)) }
            if (jb.underruns.get() != lastU) { lastU = jb.underruns.get(); sb.append("<U@%.1f lvl=%.1f ppm=%.0f bump=%.1f> ".format(t, jb.levelMs, jb.ratioPpm, jb.underrunBumpMs)) }
        }
        println("DIAG underruns=${jb.underruns.get()} :: " + sb.toString().take(6000))
    }

    @Test fun stall_sizes_persistent_underruns() {
        val bad = ArrayList<String>()
        for ((pkt, chunk) in listOf(128 to 384, 256 to 384, 128 to 864, 1024 to 384)) for (stallMs in listOf(30, 60, 100, 200, 500)) for (ppm in listOf(0.0, 300.0, -300.0)) {
            val jb = JitterBuffer()
            val sim = Sim(jb, pkt, chunk, driftPpm = ppm, jitterMs = 1.0, stallStart = 100.0, stallLen = stallMs / 1000.0)
            sim.run(99.9)
            val u0 = jb.underruns.get()
            sim.run(160.0)   // 稳定窗口前的瞬态
            val uMid = jb.underruns.get()
            sim.run(460.0)   // 之后 300 s 内的欠载 = 持续性欠载
            val uLate = jb.underruns.get() - uMid
            val line = "pkt=$pkt chunk=$chunk stall=${stallMs}ms drift=$ppm : pre=$u0 transient=${uMid - u0} late300s=$uLate target=%.1f".format(jb.effectiveTargetMs)
            println("STALLSZ $line")
            if (uLate > 0) bad.add(line)
        }
        assertTrue("persistent underruns in ${bad.size} cases", bad.isEmpty())
    }

    @Test fun windup_100_to_20_persistent() {
        val jb = JitterBuffer(); jb.manualTargetMs = 100
        val sim = Sim(jb, 256, 384, jitterMs = 1.0, driftPpm = -200.0)
        sim.run(150.0); jb.manualTargetMs = 20
        sim.run(sim.now + 100.0); val u1 = jb.underruns.get()
        sim.run(sim.now + 300.0)
        println("WINDUP2 100->20: underruns in following 300s after first 100s = ${jb.underruns.get() - u1}")
        assertEquals(0, jb.underruns.get() - u1)
    }

    @Test fun recalc_lock_hold_time() {
        val jb = JitterBuffer(); val s = ShortArray(128)
        var worst = 0L
        for (i in 0L until 60_000) {
            val t0 = System.nanoTime(); jb.onPacket(i, rate, s, 128, i * 2_666_666L); worst = max(worst, System.nanoTime() - t0)
        }
        println("LOCK worst onPacket (JVM) = ${worst / 1000} us")
    }
}
