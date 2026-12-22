package com.kalaktv.tv.mic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * MicMixer：多路模拟发送端 + 一个模拟输出设备时钟。
 * 每个发送端可有独立的时钟漂移、网络抖动、起止时间、卡顿窗口、采样率和样本内容；
 * 同一批包还可以同时喂给"参照"JitterBuffer（单独一个、直接 read），用来逐样本/逐统计比对。
 */
class MicMixerTest {
    private val rate = 48000

    private class Sender(
        val id: String, val pkt: Int,
        val driftPpm: Double = 0.0, val maxDelayMs: Double = 0.0, seed: Long = 1,
        val startSec: Double = 0.0, val stopSec: Double = Double.MAX_VALUE,
        /** [start, end)：这段时间发出的包全部推迟到 end 才到达 */
        val stalls: List<Pair<Double, Double>> = emptyList(),
        val sampleRate: Int = 48000,
        val gen: (seq: Long, i: Int) -> Short = { _, _ -> 1000 },
        /** 收到包的同时喂给这个参照缓冲（可为空） */
        val ref: JitterBuffer? = null,
    ) {
        private val rnd = Random(seed)
        private val sendPeriod = pkt.toDouble() / (sampleRate * (1.0 + driftPpm * 1e-6))
        private var seq = 0L
        private var lastArr = 0.0
        var nextArr = 0.0; private set
        var nextSeq = 0L; private set
        var done = false; private set

        init { prepare() }

        fun prepare() {
            val s = seq++
            val sent = startSec + s * sendPeriod
            if (sent >= stopSec) { done = true; nextArr = Double.MAX_VALUE; return }
            var arr = sent + rnd.nextDouble() * maxDelayMs / 1000.0
            for ((a, b) in stalls) if (sent >= a && sent < b) arr = maxOf(arr, b)
            arr = maxOf(arr, lastArr)
            lastArr = arr; nextArr = arr; nextSeq = s
        }

        fun samples(): ShortArray = ShortArray(pkt) { gen(nextSeq, it) }
    }

    private class Sim(val mixer: MicMixer, val chunk: Int, val senders: List<Sender>, val refRead: List<JitterBuffer> = emptyList()) {
        private val readPeriod = chunk.toDouble() / 48000
        val out = ShortArray(chunk)
        val refOut = refRead.map { ShortArray(chunk) }
        var now = 0.0
        var nextRead = readPeriod
        var reads = 0L

        fun ns(t: Double) = (t * 1e9).toLong()

        /** 推进到 untilSec；每次 mix 后回调 onRead(时间, 混出路数)。 */
        fun run(untilSec: Double, onRead: (Double, Int) -> Unit = { _, _ -> }) {
            while (true) {
                val s = senders.filter { !it.done }.minByOrNull { it.nextArr }
                if (s != null && s.nextArr <= nextRead) {
                    if (s.nextArr > untilSec) break
                    now = s.nextArr
                    val data = s.samples()
                    mixer.onPacket(s.id, s.nextSeq, s.sampleRate, data, s.pkt, ns(now))
                    s.ref?.onPacket(s.nextSeq, s.sampleRate, data, s.pkt, ns(now))
                    s.prepare()
                } else {
                    if (nextRead > untilSec) break
                    now = nextRead
                    val n = mixer.mix(out, chunk, ns(now))
                    for ((k, jb) in refRead.withIndex()) jb.read(refOut[k], chunk)
                    reads++
                    onRead(now, n)
                    nextRead += readPeriod
                }
            }
            now = untilSec
        }
    }

    // ------------------------------------------------------------------ 单路恒等

    @Test fun single_source_output_equals_direct_read_sample_by_sample() {
        for ((pkt, chunk, manual) in listOf(Triple(512, 384, 0), Triple(128, 864, 30), Triple(480, 256, 0))) {
            val ref = JitterBuffer(); ref.manualTargetMs = manual
            val mixer = MicMixer(); mixer.defaultTargetMs = manual
            val noise = Random(42)
            // 满幅随机噪声（含 −32768 / 32767）+ 抖动 + 漂移 + 一次卡顿（触发欠载、重新起播丢弃）
            val tx = Sender("a", pkt, driftPpm = 250.0, maxDelayMs = 12.0, seed = 3, stalls = listOf(20.0 to 20.6),
                gen = { _, i -> if (i == 0) Short.MIN_VALUE else if (i == 1) Short.MAX_VALUE else (noise.nextInt(65536) - 32768).toShort() },
                ref = ref)
            val sim = Sim(mixer, chunk, listOf(tx), refRead = listOf(ref))
            var compared = 0L
            var nonSilent = 0L
            sim.run(40.0) { _, _ ->
                assertArrayEquals("pkt=$pkt chunk=$chunk 第 ${sim.reads} 次读", sim.refOut[0], sim.out)
                compared += chunk
                if (sim.out.any { it != 0.toShort() }) nonSilent++
            }
            val tag = "pkt=$pkt chunk=$chunk manual=$manual"
            assertTrue("$tag 应有大量非静音输出 $nonSilent", nonSilent > sim.reads * 9 / 10)
            assertTrue("$tag 应发生过欠载（覆盖重新起播路径）", ref.underruns.get() >= 1)
            assertEquals("$tag 单路时限幅器不应起控", 0L, mixer.limiterActiveChunks)
            assertEquals(1.0, mixer.limiterGain, 0.0)
            val st = mixer.snapshot().single()
            assertEquals(ref.packets.get(), st.packets)
            assertEquals(ref.underruns.get(), st.underruns)
            assertEquals(ref.smoothedMs, st.smoothedMs, 0.0)
        }
    }

    // ------------------------------------------------------------------ 限幅

    @Test fun limiter_static_curve_is_identity_in_range_and_monotone_bounded_beyond() {
        var prev = Int.MIN_VALUE
        var x = -4 * 32768
        while (x <= 4 * 32768) {
            val lim = MicMixer.Limiter()           // 每点用新的限幅器 = 静态特性
            val o = ShortArray(1)
            lim.process(intArrayOf(x), o, 1)
            val y = o[0].toInt()
            if (x in -32768..32767) assertEquals("x=$x 范围内必须恒等", x, y)
            assertTrue("x=$x y=$y 越界", y in -32768..32767)
            assertTrue("x=$x y=$y 符号必须一致（不回绕）", (x >= 0) == (y >= 0))
            assertTrue("x=$x y=$y 非单调（上一点 $prev）", y >= prev)
            prev = y
            x += 7
        }
    }

    @Test fun limiter_rising_ramp_is_monotone_and_never_wraps() {
        val lim = MicMixer.Limiter()
        val n = 48000
        val acc = IntArray(n) { (it.toLong() * 4 * 32768 / n).toInt() }   // 0 → 131072 单调上升
        val out = ShortArray(n)
        lim.process(acc, out, n)
        for (i in 1 until n) assertTrue("i=$i ${out[i - 1]} → ${out[i]}", out[i] >= out[i - 1])
        assertEquals(32767, out[n - 1].toInt())
    }

    @Test fun two_fullscale_in_phase_sources_do_not_wrap() {
        val mixer = MicMixer(); mixer.defaultTargetMs = 30
        val sine = { seq: Long, i: Int, pkt: Int ->
            val t = (seq * pkt + i).toDouble() / 48000
            (32767.0 * sin(2 * PI * 997.0 * t)).toInt().toShort()
        }
        // 两部手机发完全相同的满幅正弦（同相），起点、节奏一致
        val a = Sender("a", 480, gen = { s, i -> sine(s, i, 480) })
        val b = Sender("b", 480, gen = { s, i -> sine(s, i, 480) })
        val sim = Sim(mixer, 480, listOf(a, b))
        var maxAbs = 0
        var checked = 0
        var both = 0
        sim.run(10.0) { t, n ->
            if (n == 2) both++
            if (t < 2.0 || n != 2) return@run
            // 两路缓冲状态相同 → 每个样本的累加和 = 2 × 单路，输出必须与其同号、受限
            val single = mixer.jitterBufferOf("a")!!
            for (v in sim.out) {
                maxAbs = maxOf(maxAbs, abs(v.toInt()))
                checked++
            }
            assertTrue(single.underruns.get() == 0)
        }
        assertTrue("两路应同时有声 $both", both > 800)
        assertTrue("限幅器应起控", mixer.limiterActiveChunks > 0)
        assertTrue("压下后的增益 ${mixer.limiterGain} 应 ≈0.5", mixer.limiterGain in 0.45..0.55)
        assertTrue("输出应接近满幅而不是被压没 $maxAbs", maxAbs > 30000)
        assertTrue(checked > 0)
        // 逐样本比对：混音输出 = 单路 × 2 × g，必须与单路同号（检查回绕）
        val ref = JitterBuffer(); ref.manualTargetMs = 30
        val mixer2 = MicMixer(); mixer2.defaultTargetMs = 30
        val a2 = Sender("a", 480, gen = { s, i -> sine(s, i, 480) }, ref = ref)
        val b2 = Sender("b", 480, gen = { s, i -> sine(s, i, 480) })
        val sim2 = Sim(mixer2, 480, listOf(a2, b2), refRead = listOf(ref))
        var wraps = 0
        var compared = 0
        sim2.run(5.0) { _, n ->
            if (n != 2) return@run
            for (i in 0 until 480) {
                val s = sim2.refOut[0][i].toInt(); val o = sim2.out[i].toInt()
                compared++
                if (s > 0 && o < 0 || s < 0 && o > 0) wraps++
                assertTrue("|输出| $o 不应超过 2×|单路| ${2 * abs(s)}", abs(o) <= 2 * abs(s) + 1)
            }
        }
        assertTrue(compared > 100_000)
        assertEquals("出现符号翻转（整数回绕）", 0, wraps)
    }

    // ------------------------------------------------------------------ 互不影响

    @Test fun underrun_or_prebuffer_in_one_source_does_not_affect_other() {
        // A 稳定；B 10 s 才加入（预缓冲）、20 s 卡 1 s（欠载）、30 s 停发（5 s 后超时移除）。
        // B 的样本全为 0：只要 A 不受影响，混音输出必须与 A 单独直接 read 逐样本一致，A 的统计也一致。
        val refA = JitterBuffer()
        val mixer = MicMixer()
        val a = Sender("a", 512, maxDelayMs = 8.0, seed = 11, gen = { s, i -> ((s * 37 + i * 13) % 20000 - 10000).toShort() }, ref = refA)
        val b = Sender("b", 128, maxDelayMs = 20.0, seed = 12, startSec = 10.0, stopSec = 30.0,
            stalls = listOf(20.0 to 21.0), gen = { _, _ -> 0 })
        val sim = Sim(mixer, 384, listOf(a, b), refRead = listOf(refA))
        var bUnder = 0
        sim.run(40.0) { t, _ ->
            assertArrayEquals("t=$t", sim.refOut[0], sim.out)
            mixer.snapshot().firstOrNull { it.id == "b" }?.let { bUnder = maxOf(bUnder, it.underruns) }
        }
        assertTrue("B 应发生过欠载 $bUnder", bUnder >= 1)
        val st = mixer.snapshot()
        assertEquals("B 应已超时移除", listOf("a"), st.map { it.id })
        val sa = st.single()
        assertEquals(refA.packets.get(), sa.packets)
        assertEquals(refA.underruns.get(), sa.underruns)
        assertEquals(refA.lost.get(), sa.lost)
        assertEquals(refA.trimmed.get(), sa.trimmed)
        assertEquals(refA.smoothedMs, sa.smoothedMs, 0.0)
        assertEquals(refA.ratioPpm, sa.ratioPpm, 0.0)
        assertEquals(refA.effectiveTargetMs, sa.effectiveTargetMs, 0.0)
    }

    @Test fun two_sources_with_opposite_drift_each_track_their_own_target_for_5_minutes() {
        for ((pkt, chunk) in listOf(512 to 384, 128 to 864)) {
            val refP = JitterBuffer(); val refM = JitterBuffer()
            val mixer = MicMixer()
            val p = Sender("plus", pkt, driftPpm = +300.0, maxDelayMs = 5.0, seed = 21, ref = refP)
            val m = Sender("minus", pkt, driftPpm = -300.0, maxDelayMs = 5.0, seed = 22, ref = refM)
            val sim = Sim(mixer, chunk, listOf(p, m), refRead = listOf(refP, refM))
            val settle = 120.0
            var worstP = 0.0; var worstM = 0.0
            var underAt: Pair<Int, Int>? = null
            sim.run(300.0) { t, _ ->
                if (t < settle) return@run
                val jp = mixer.jitterBufferOf("plus")!!; val jm = mixer.jitterBufferOf("minus")!!
                if (underAt == null) underAt = jp.underruns.get() to jm.underruns.get()
                worstP = maxOf(worstP, abs(jp.smoothedMs - jp.effectiveTargetMs))
                worstM = maxOf(worstM, abs(jm.smoothedMs - jm.effectiveTargetMs))
            }
            val tag = "pkt=$pkt chunk=$chunk"
            val jp = mixer.jitterBufferOf("plus")!!; val jm = mixer.jitterBufferOf("minus")!!
            assertTrue("$tag +300 路平滑缓冲偏离目标 $worstP ms", worstP <= 5.0)
            assertTrue("$tag −300 路平滑缓冲偏离目标 $worstM ms", worstM <= 5.0)
            assertEquals("$tag 稳定后 +300 路欠载", underAt!!.first, jp.underruns.get())
            assertEquals("$tag 稳定后 −300 路欠载", underAt!!.second, jm.underruns.get())
            assertEquals(0, jp.trimmed.get()); assertEquals(0, jm.trimmed.get())
            // 各自补偿各自的漂移：比率符号相反、量级 ≈300 ppm（纯比例，带抖动读数起伏）
            assertTrue("$tag +300 路比率 ${jp.ratioPpm}", jp.ratioPpm in 150.0..450.0)
            assertTrue("$tag −300 路比率 ${jm.ratioPpm}", jm.ratioPpm in -450.0..-150.0)
            // 互不干扰的最强形式：与各自单独运行的 JitterBuffer 状态完全一致
            assertEquals(refP.smoothedMs, jp.smoothedMs, 0.0); assertEquals(refM.smoothedMs, jm.smoothedMs, 0.0)
            assertEquals(refP.ratioPpm, jp.ratioPpm, 0.0); assertEquals(refM.ratioPpm, jm.ratioPpm, 0.0)
            assertEquals(refP.underruns.get(), jp.underruns.get()); assertEquals(refM.underruns.get(), jm.underruns.get())
        }
    }

    // ------------------------------------------------------------------ 采样率

    @Test fun non_48k_source_is_rejected_without_affecting_others() {
        val events = ArrayList<String>()
        val refA = JitterBuffer()
        val mixer = MicMixer(onEvent = { synchronized(events) { events.add(it) } })
        val a = Sender("aaaa1111", 512, maxDelayMs = 5.0, seed = 31, gen = { s, i -> ((s + i) % 3000).toShort() }, ref = refA)
        val b = Sender("bbbb2222", 441, sampleRate = 44100, seed = 32, gen = { _, _ -> 20000 })
        val sim = Sim(mixer, 384, listOf(a, b), refRead = listOf(refA))
        sim.run(20.0) { t, _ -> assertArrayEquals("t=$t", sim.refOut[0], sim.out) }
        val st = mixer.snapshot().associateBy { it.id }
        val sb = st.getValue("bbbb2222")
        assertEquals(44100, sb.rejectedRate)
        assertTrue(sb.rejectedPackets > 1000)
        assertEquals("被拒的路不进抖动缓冲", 0L, sb.packets)
        assertEquals(0, st.getValue("aaaa1111").rejectedRate)
        assertEquals(refA.packets.get(), st.getValue("aaaa1111").packets)
        assertEquals("采样率不支持只报一次", 1, events.count { it.contains("采样率 44100 不支持") })
        assertTrue(events.any { it.contains("bbbb") && it.contains("44100") })
        // 被拒的路有包就不算超时，仍留在诊断里
        assertTrue(mixer.snapshot().any { it.id == "bbbb2222" })
    }

    // ------------------------------------------------------------------ 生命周期

    private fun pkt(mixer: MicMixer, id: String, seq: Long, tSec: Double, sr: Int = 48000, n: Int = 480): Boolean =
        mixer.onPacket(id, seq, sr, ShortArray(n) { 1000 }, n, (tSec * 1e9).toLong())

    @Test fun lifecycle_join_leave_timeout_rejoin() {
        val events = ArrayList<String>()
        val mixer = MicMixer(onEvent = { events.add(it) })
        val out = ShortArray(480)
        // 加入：第一个包自动建路
        assertTrue(pkt(mixer, "p1", 0, 0.00))
        assertTrue(pkt(mixer, "p2", 0, 0.00))
        assertEquals(2, mixer.sourceCount)
        for (s in 1L..9L) { pkt(mixer, "p1", s, s * 0.01); pkt(mixer, "p2", s, s * 0.01) }
        mixer.mix(out, 480, (0.1 * 1e9).toLong())
        assertEquals(10L, mixer.snapshot().first { it.id == "p1" }.packets)

        // 离开：立即移除，迟到的包不会把它建回来
        mixer.remove("p1")
        assertEquals(listOf("p2"), mixer.snapshot().map { it.id })
        assertFalse("离开后迟到的包应被丢弃", pkt(mixer, "p1", 10, 0.11))
        assertNull(mixer.jitterBufferOf("p1"))

        // 同 id 重入（新 offer）：新会话，统计清零，可以再收包
        mixer.newSession("p1", (0.2 * 1e9).toLong())
        val fresh = mixer.snapshot().first { it.id == "p1" }
        assertEquals(0L, fresh.packets); assertEquals(0, fresh.underruns)
        assertTrue(pkt(mixer, "p1", 0, 0.21))
        assertEquals(1L, mixer.snapshot().first { it.id == "p1" }.packets)

        // 已有会话上的 newSession 也清旧状态
        for (s in 10L..20L) pkt(mixer, "p2", s, s * 0.01)
        assertEquals(21L, mixer.snapshot().first { it.id == "p2" }.packets)
        mixer.newSession("p2", (0.3 * 1e9).toLong())
        assertEquals(0L, mixer.snapshot().first { it.id == "p2" }.packets)

        // 超时：p2 之后不再发包；p1 一直发。超过 5 s 后下一次 mix 移除 p2
        var t = 0.3
        var seq = 1L
        while (t < 5.25) { t += 0.01; pkt(mixer, "p1", seq++, t); mixer.mix(out, 480, (t * 1e9).toLong()) }
        assertNotNull("未满 5 s 不应移除", mixer.jitterBufferOf("p2"))
        while (t < 5.4) { t += 0.01; pkt(mixer, "p1", seq++, t); mixer.mix(out, 480, (t * 1e9).toLong()) }
        assertNull("超过 5 s 没有包应移除", mixer.jitterBufferOf("p2"))
        assertTrue(events.any { it.contains("p2") && it.contains("没有包") })
        // 超时移除后再来包 = 新会话（不像 leave 那样被拒）
        assertTrue(pkt(mixer, "p2", 500, t))
        assertEquals(1L, mixer.snapshot().first { it.id == "p2" }.packets)
    }

    @Test fun at_most_four_sources_and_manual_target_is_per_id() {
        val mixer = MicMixer()
        val saved = mutableMapOf("id1" to 40, "id3" to 80)       // 按 id 保存的档位（BufferPrefs 的角色）
        mixer.targetLookup = { saved[it] ?: 0 }
        for (k in 1..4) assertTrue(pkt(mixer, "id$k", 0, 0.0))
        assertFalse("第 5 路应被拒", pkt(mixer, "id5", 0, 0.0))
        assertEquals(4, mixer.sourceCount)
        assertEquals(1L, mixer.overflowPackets.get())
        assertEquals(40, mixer.jitterBufferOf("id1")!!.manualTargetMs)
        assertEquals(0, mixer.jitterBufferOf("id2")!!.manualTargetMs)
        assertEquals(80, mixer.jitterBufferOf("id3")!!.manualTargetMs)
        // 改某一路只影响它自己
        mixer.setManualTarget("id2", 60)
        assertEquals(60, mixer.jitterBufferOf("id2")!!.manualTargetMs)
        assertEquals(40, mixer.jitterBufferOf("id1")!!.manualTargetMs)
        mixer.setManualTarget("id1", 0)
        assertEquals(0, mixer.jitterBufferOf("id1")!!.manualTargetMs)
        // 有一路离开后第 5 路可以进来，套用它自己 id 的档位
        saved["id5"] = 70
        mixer.remove("id2")
        assertTrue(pkt(mixer, "id5", 0, 0.0))
        assertEquals(70, mixer.jitterBufferOf("id5")!!.manualTargetMs)
        // 显式传入的档位优先于 lookup
        mixer.remove("id4")
        assertTrue(mixer.newSession("id4", 0, manualMs = 20))
        assertEquals(20, mixer.jitterBufferOf("id4")!!.manualTargetMs)
    }

    @Test fun no_sources_outputs_silence() {
        val mixer = MicMixer()
        val out = ShortArray(256) { 123 }
        assertEquals(0, mixer.mix(out, 256, 0))
        assertTrue(out.all { it == 0.toShort() })
    }
}
