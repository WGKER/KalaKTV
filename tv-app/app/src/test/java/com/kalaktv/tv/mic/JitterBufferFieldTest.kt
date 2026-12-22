package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.max

/**
 * "真机工况"与新设计（纯比例 / 目标下限 / 欠载自适应 / 卡顿后快速回落）的回归用例。
 * 网络模型同其他测试：FIFO（到达时刻 = max(上一包到达, 发送 + 延迟)）。
 */
class JitterBufferFieldTest {
    private val rate = 48000

    /** 到达抖动每包 0~jitMs 均匀；每隔 [stallEvery] 秒随机出现一次 [stallLen] 秒停顿（停顿内发出的包在停顿结束时到达）。 */
    private class FieldSim(
        val jb: JitterBuffer, val pkt: Int, val chunk: Int, val driftPpm: Double, val jitMs: Double, seed: Long,
        val stallEvery: ClosedFloatingPointRange<Double>?, val stallLen: ClosedFloatingPointRange<Double>,
    ) {
        private val rnd = Random(seed)
        private val period = pkt.toDouble() / (rate * (1.0 + driftPpm * 1e-6))
        private val readPeriod = chunk.toDouble() / rate
        private var seq = 0L
        private var lastArr = 0.0
        private var nArr = 0.0; private var nSent = 0.0; private var nSeq = 0L; private var have = false
        private var stallAt = if (stallEvery != null) uni(stallEvery) else Double.MAX_VALUE
        private var stallEnd = stallAt + uni(stallLen)
        private val out = ShortArray(chunk)
        private val data = ShortArray(pkt) { 1000 }
        var now = 0.0
        var stalls = 0
        /** 每次停顿的 (开始时刻, 时长) */
        val stallList = ArrayList<Pair<Double, Double>>()
        init { if (stallEvery != null) stallList.add(stallAt to stallEnd - stallAt) }
        /** (发送时刻, 到达−发送) */
        val delays = ArrayList<Pair<Double, Double>>()

        companion object { const val rate = 48000 }
        private fun uni(r: ClosedFloatingPointRange<Double>) = r.start + rnd.nextDouble() * (r.endInclusive - r.start)

        private fun prepare() {
            if (have) return
            nSeq = seq++
            nSent = nSeq * period
            while (nSent >= stallEnd) { stallAt = stallEnd + uni(stallEvery!!); stallEnd = stallAt + uni(stallLen); stalls++; stallList.add(stallAt to stallEnd - stallAt) }
            var arr = nSent + rnd.nextDouble() * jitMs / 1000.0
            if (nSent >= stallAt) arr = max(arr, stallEnd)
            arr = max(arr, lastArr); lastArr = arr; nArr = arr
            delays.add(nSent to (arr - nSent))
            have = true
        }

        fun run(until: Double, onRead: (Double) -> Unit = {}) {
            var nextRead = (Math.floor(now / readPeriod) + 1) * readPeriod
            while (true) {
                prepare()
                if (nArr <= nextRead) {
                    if (nArr > until) break
                    now = nArr
                    jb.onPacket(nSeq and 0xFFFFFFFFL, rate, data, pkt, (nArr * 1e9).toLong())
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

    private fun pct(v: List<Double>, p: Double): Double {
        val s = v.sorted(); return s[minOf(s.size - 1, (p * (s.size - 1) + 0.5).toInt())]
    }

    private data class FieldResult(val underruns: Int, val trims: Int, val medianSmoothed: Double, val p99: Double,
                                   val medianJitterReading: Double, val medianTarget: Double, val stalls: Int,
                                   /** 不在任何停顿 [开始, 结束+2 s] 内发生的欠载（= 停顿之间的自发欠载） */ val orphanUnderruns: Int)

    private fun field(pkt: Int, chunk: Int, ppm: Double, seed: Long,
                      stallEvery: ClosedFloatingPointRange<Double>?, stallLen: ClosedFloatingPointRange<Double>,
                      manual: Int = 0): FieldResult {
        val jb = JitterBuffer(); jb.manualTargetMs = manual
        val sim = FieldSim(jb, pkt, chunk, ppm, 25.0, seed, stallEvery, stallLen)
        sim.run(60.0)
        val u0 = jb.underruns.get(); val tr0 = jb.trimmed.get()
        val sm = ArrayList<Double>(); val jr = ArrayList<Double>(); val tg = ArrayList<Double>()
        val uTimes = ArrayList<Double>(); var lastU = u0
        sim.run(600.0) { t ->
            sm.add(jb.smoothedMs); jr.add(jb.jitterMs); tg.add(jb.effectiveTargetMs)
            if (jb.underruns.get() != lastU) { lastU = jb.underruns.get(); uTimes.add(t) }
        }
        val orphans = uTimes.count { t -> sim.stallList.none { (st, len) -> t >= st && t <= st + len + 2.0 } }
        val d = sim.delays.filter { it.first >= 60.0 }.map { it.second * 1000.0 }
        val minD = d.min()
        return FieldResult(jb.underruns.get() - u0, jb.trimmed.get() - tr0, pct(sm, 0.5), pct(d.map { it - minD }, 0.99),
            pct(jr, 0.5), pct(tg, 0.5), sim.stallList.count { it.first >= 60.0 && it.first < 600.0 }, orphans)
    }

    /**
     * 真机工况（按需求原文）：128 帧包、384 帧 chunk、到达抖动 0~25 ms、每 5~20 s 一次 40~120 ms 停顿、漂移 ±200 ppm、10 分钟。
     * 判据：60 s 后欠载 ≤ 2、硬修剪 = 0、平滑缓冲中位数 ≤ 抖动 P99 + chunk + 包时长 + 10 ms。
     *
     * 忽略原因：这组判据彼此矛盾，任何控制器都做不到（见 [field_feasibility_fixed_targets]）。
     * 停顿不可预测，要扛住一次 S ms 的停顿，停顿开始时缓冲里就得有约 S ms；欠载 ≤ 2 次要求扛住几乎所有 ≤120 ms 的停顿，
     * 实测固定目标需 ≥100 ms（中位缓冲 ≈99 ms），而上限只有 ≈45.5 ms（P99≈24.8 不含停顿，停顿包只占 0.6%）。
     */
    @Ignore("判据物理上不可同时满足，见 field_feasibility_fixed_targets 与报告")
    @Test fun field_128_384_with_stalls_literal() {
        val chunkMs = 384 * 1000.0 / rate; val pktMs = 128 * 1000.0 / rate
        val fails = ArrayList<String>()
        for (ppm in listOf(200.0, -200.0)) for (seed in listOf(11L, 12L)) {
            val r = field(128, 384, ppm, seed, 5.0..20.0, 0.040..0.120)
            val limit = r.p99 + chunkMs + pktMs + 10.0
            if (r.underruns > 2 || r.trims != 0 || r.medianSmoothed > limit) fails.add(describe(r, ppm, seed, limit))
        }
        assertTrue("真机工况不达标:\n" + fails.joinToString("\n"), fails.isEmpty())
    }

    private fun describe(r: FieldResult, ppm: Double, seed: Long, limit: Double) =
        "FIELD ppm=$ppm seed=$seed 60s后停顿=${r.stalls} 欠载=${r.underruns}(停顿外 ${r.orphanUnderruns}) 修剪=${r.trims} " +
            "平滑缓冲中位=%.1f ms  P99(到达延迟,60s后)=%.1f ms  上限=%.1f ms  jitterMs中位=%.1f  目标中位=%.1f".format(
                r.medianSmoothed, r.p99, limit, r.medianJitterReading, r.medianTarget)

    /**
     * 同一真机工况下能保证的性质：没有极限环（欠载次数 ≤ 停顿次数，即每次停顿至多一次欠载、停顿之间不欠载）、
     * 零修剪、延迟有界（平滑缓冲中位数 ≤ P99 + chunk + 包时长 + 欠载加垫上限）。
     */
    @Test fun field_128_384_with_stalls_bounded() {
        val chunkMs = 384 * 1000.0 / rate; val pktMs = 128 * 1000.0 / rate
        for (ppm in listOf(200.0, -200.0)) for (seed in listOf(11L, 12L)) {
            val r = field(128, 384, ppm, seed, 5.0..20.0, 0.040..0.120)
            val limit = r.p99 + chunkMs + pktMs + 10.0
            println(describe(r, ppm, seed, limit))
            assertEquals("修剪", 0, r.trims)
            assertTrue("欠载 ${r.underruns} > 停顿 ${r.stalls}", r.underruns <= r.stalls)
            assertEquals("停顿之间的自发欠载（极限环）", 0, r.orphanUnderruns)
            assertTrue("平滑缓冲中位 ${r.medianSmoothed}", r.medianSmoothed <= r.p99 + chunkMs + pktMs + JitterBuffer.BUMP_MAX_MS)
        }
    }

    /**
     * 可行性证据：同一真机工况、固定手动目标（无自适应），欠载次数随目标的变化。
     * 目标 ≈ 判据上限（46 ms）时欠载几十次；欠载 ≤ 2 需要目标 ≥ ~100 ms。
     */
    @Test fun field_feasibility_fixed_targets() {
        val res = LinkedHashMap<Int, FieldResult>()
        for (m in listOf(46, 60, 80, 100, 120)) {
            val r = field(128, 384, -200.0, 11L, 5.0..20.0, 0.040..0.120, manual = m)
            res[m] = r
            println("FEASIBILITY manual=$m 欠载(60s后)=${r.underruns}/${r.stalls}次停顿 平滑缓冲中位=%.1f P99=%.1f".format(r.medianSmoothed, r.p99))
        }
        assertTrue("目标 46 ms 时应大量欠载", res[46]!!.underruns > 10)
        assertTrue("目标 120 ms 时应几乎不欠载", res[120]!!.underruns <= 2)
    }

    /** 同一工况去掉停顿：只有 0~25 ms 抖动 + 漂移时，60 s 后应零欠载、零修剪，且平滑缓冲中位数满足同一上限。 */
    @Test fun field_128_384_jitter_only() {
        val chunkMs = 384 * 1000.0 / rate; val pktMs = 128 * 1000.0 / rate
        for (ppm in listOf(200.0, -200.0)) {
            val r = field(128, 384, ppm, 21L, null, 0.0..0.0)
            println("FIELD-NOSTALL ppm=$ppm underruns=${r.underruns} trims=${r.trims} medianSmoothed=%.1f P99=%.1f target中位=%.1f".format(
                r.medianSmoothed, r.p99, r.medianTarget))
            assertEquals(0, r.underruns); assertEquals(0, r.trims); assertEquals(0, r.orphanUnderruns)
            assertTrue(r.medianSmoothed <= r.p99 + chunkMs + pktMs + 10.0)
        }
    }

    /** 500 ms 卡顿后 15 s 内目标回到卡顿前 +5 ms 以内（多种包长/chunk）。 */
    @Test fun stall_500ms_target_back_within_15s() {
        for ((pkt, chunk) in listOf(128 to 384, 256 to 384, 1024 to 864, 128 to 864)) {
            val jb = JitterBuffer()
            // 单次卡顿：同 Adversarial 的语义，100 s 处 0.5 s 停顿
            val s2 = JitterBufferAdversarialTestSim(jb, pkt, chunk)
            s2.run(99.9)
            val pre = jb.effectiveTargetMs
            var peak = 0.0
            s2.run(100.5 + 15.0) { peak = max(peak, jb.effectiveTargetMs) }
            val at15 = jb.effectiveTargetMs
            println("STALL500 pkt=$pkt chunk=$chunk pre=%.1f peak=%.1f at+15s=%.1f bump=%.1f".format(pre, peak, at15, jb.underrunBumpMs))
            assertTrue("pkt=$pkt chunk=$chunk 卡顿后 15 s 目标 $at15 > 卡顿前 $pre + 5", at15 <= pre + 5.0)
            assertTrue("卡顿应把目标抬起来过", peak > pre + 10)
        }
    }

    /** 单次卡顿用的简单 FIFO 模拟（抖动 1 ms，[100, 100.5) 内发出的包在 100.5 s 到达）。 */
    private class JitterBufferAdversarialTestSim(val jb: JitterBuffer, val pkt: Int, val chunk: Int) {
        private val rnd = Random(7)
        private val period = pkt.toDouble() / 48000
        private val readPeriod = chunk.toDouble() / 48000
        private var seq = 0L; private var lastArr = 0.0; private var nArr = 0.0; private var nSeq = 0L; private var have = false
        private val out = ShortArray(chunk); private val data = ShortArray(pkt) { 1000 }
        var now = 0.0
        fun run(until: Double, onRead: () -> Unit = {}) {
            var nextRead = (Math.floor(now / readPeriod) + 1) * readPeriod
            while (true) {
                if (!have) {
                    nSeq = seq++; val sent = nSeq * period
                    var arr = sent + rnd.nextDouble() * 0.001
                    if (sent >= 100.0 && sent < 100.5) arr = 100.5
                    arr = max(arr, lastArr); lastArr = arr; nArr = arr; have = true
                }
                if (nArr <= nextRead) {
                    if (nArr > until) break
                    now = nArr; jb.onPacket(nSeq, 48000, data, pkt, (nArr * 1e9).toLong()); have = false
                } else {
                    if (nextRead > until) break
                    now = nextRead; jb.read(out, chunk); onRead(); nextRead += readPeriod
                }
            }
            now = until
        }
    }

    /** 平稳抖动下目标不来回抖：0~25 ms 抖动、128/384，120 s 后目标极差 < 5 ms，且不触发欠载加垫。 */
    @Test fun steady_jitter_target_is_stable() {
        val jb = JitterBuffer()
        val sim = FieldSim(jb, 128, 384, 0.0, 25.0, 3L, null, 0.0..0.0)
        sim.run(120.0)
        var mn = 1e9; var mx = 0.0
        sim.run(600.0) { mn = minOf(mn, jb.effectiveTargetMs); mx = max(mx, jb.effectiveTargetMs) }
        println("STEADY target range %.2f..%.2f".format(mn, mx))
        // 极差主要来自估计器本身（FIFO 下窗口最小延迟的统计起伏）；旧实现同工况为 4.2 ms
        assertTrue("目标极差 ${mx - mn}", mx - mn < 5.0)
        assertEquals(0.0, jb.underrunBumpMs, 0.0)
    }

    /** 手动目标低于下限：按下限执行，manualRaised = true；不再持续欠载。 */
    @Test fun manual_below_floor_is_raised() {
        val jb = JitterBuffer(); jb.manualTargetMs = 10
        val sim = FieldSim(jb, 1024, 864, -300.0, 1.0, 4L, null, 0.0..0.0)
        sim.run(60.0)
        val u0 = jb.underruns.get()
        sim.run(300.0)
        val floor = 864 * 1000.0 / rate + 1024 * 1000.0 / rate + JitterBuffer.SAFETY_MS
        println("MANUAL10 1024/864: effective=%.1f floor=%.1f raised=${jb.manualRaised} underruns(60s后)=${jb.underruns.get() - u0}".format(jb.effectiveTargetMs, floor))
        assertEquals(floor, jb.effectiveTargetMs, 1e-9)
        assertEquals(floor, jb.targetFloorMs, 1e-9)
        assertTrue(jb.manualRaised)
        assertEquals(0, jb.underruns.get() - u0)
        jb.manualTargetMs = 60
        sim.run(310.0)
        assertTrue(!jb.manualRaised); assertEquals(60.0, jb.effectiveTargetMs, 1e-9)
    }

    /** 欠载自适应：稳定播放中的欠载让自动目标加垫一档，之后缓慢回落到 0。 */
    @Test fun underrun_bumps_auto_target_then_decays() {
        val jb = JitterBuffer()
        val sim = JitterBufferAdversarialTestSim(jb, 256, 384)
        sim.run(99.9)
        assertEquals(0.0, jb.underrunBumpMs, 0.0)
        val u0 = jb.underruns.get()
        sim.run(101.0)
        assertTrue("500 ms 卡顿应欠载", jb.underruns.get() > u0)
        val b = jb.underrunBumpMs
        println("BUMP after stall=%.2f".format(b))
        assertTrue(b > JitterBuffer.BUMP_STEP_MS - 1.0 && b <= JitterBuffer.BUMP_STEP_MS)
        sim.run(101.0 + JitterBuffer.BUMP_STEP_MS / JitterBuffer.BUMP_DECAY_MS_PER_SEC + 1.0)
        assertEquals(0.0, jb.underrunBumpMs, 0.0)
    }

    /** 重复包与迟到包语义：重复不动 lost/late，迟到让 lost 减回、late +1。 */
    @Test fun duplicate_vs_late_semantics() {
        val jb = JitterBuffer(); val s = ShortArray(128) { 1 }
        jb.onPacket(10, rate, s, 128, 0)
        jb.onPacket(14, rate, s, 128, 1)            // 丢 11,12,13
        assertEquals(3L, jb.lost.get())
        jb.onPacket(14, rate, s, 128, 2)            // 重复
        jb.onPacket(10, rate, s, 128, 3)            // 重复（会话首包）
        assertEquals(3L, jb.lost.get()); assertEquals(0L, jb.late.get()); assertEquals(2L, jb.duplicates.get())
        jb.onPacket(12, rate, s, 128, 4)            // 迟到
        assertEquals(2L, jb.lost.get()); assertEquals(1L, jb.late.get())
        jb.onPacket(12, rate, s, 128, 5)            // 迟到包的重复
        assertEquals(2L, jb.lost.get()); assertEquals(1L, jb.late.get()); assertEquals(3L, jb.duplicates.get())
        jb.onPacket(9, rate, s, 128, 6)             // 早于会话起点：从没计入 lost，不应减
        assertEquals(2L, jb.lost.get())
        for (q in 15L..100L) jb.onPacket(q, rate, s, 128, 7 + q)
        jb.onPacket(13, rate, s, 128, 200)          // 迟到但在 50 以内？100−13 > 50 → 新会话
        assertTrue(jb.bufferedMs < 3.0)
    }

    @Test fun no_double_read_of_manual_target_drift_free_floor() {
        // 包长切换：下限随之变化，自动目标立即不低于新下限
        val jb = JitterBuffer(); val out = ShortArray(864); var t = 0L; var seq = 0L
        repeat(3000) { jb.onPacket(seq++, rate, ShortArray(128), 128, t); t += 2_666_666; if (it % 3 == 2) jb.read(out, 384) }
        val f1 = jb.targetFloorMs
        repeat(400) { jb.onPacket(seq++, rate, ShortArray(1024), 1024, t); t += 21_333_333; jb.read(out, 864); jb.read(out, 864) }
        println("floor 128/384=%.1f  1024/864=%.1f  target=%.1f".format(f1, jb.targetFloorMs, jb.effectiveTargetMs))
        assertTrue(jb.effectiveTargetMs >= jb.targetFloorMs - 1e-9)
        assertTrue(abs(jb.targetFloorMs - (18.0 + 21.333 + JitterBuffer.SAFETY_MS)) < 0.01)
    }
}
