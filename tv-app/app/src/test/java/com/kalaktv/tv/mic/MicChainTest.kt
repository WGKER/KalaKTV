package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

/** 麦克风音量曲线与增益斜坡。 */
class MicChainTest {
    @Test fun volume_curve_is_square_times_eight() {
        assertEquals(0f, MicVolume.gainFor(0), 0f)
        assertEquals(0.08f, MicVolume.gainFor(10), 1e-6f)
        assertEquals("35 ≈ 原始电平", 0.98f, MicVolume.gainFor(35), 1e-6f)
        assertEquals("50 = 2 倍", 2f, MicVolume.gainFor(50), 1e-6f)
        assertEquals("71 ≈ 4 倍", 4.0328f, MicVolume.gainFor(71), 1e-3f)
        assertEquals(5.12f, MicVolume.gainFor(80), 1e-5f)
        assertEquals("100 = 8 倍", 8f, MicVolume.gainFor(100), 0f)
    }

    @Test fun volume_curve_is_monotonic_and_clamped() {
        var prev = -1f
        for (v in 0..100) { val g = MicVolume.gainFor(v); assertTrue("v=$v", g > prev || v == 0); prev = g }
        assertEquals(MicVolume.gainFor(0), MicVolume.gainFor(-50), 0f)
        assertEquals(MicVolume.gainFor(100), MicVolume.gainFor(500), 0f)
    }

    private fun run(chain: MicChain, input: IntArray, block: Int = 240): IntArray {
        val out = IntArray(input.size)
        var i = 0
        while (i < input.size) {
            val n = minOf(block, input.size - i)
            val tmp = input.copyOfRange(i, i + n)
            chain.process(tmp, n)
            System.arraycopy(tmp, 0, out, i, n)
            i += n
        }
        return out
    }

    @Test fun default_chain_is_bit_exact_passthrough() {
        val rnd = Random(1)
        val input = IntArray(48000) { rnd.nextInt(4 * 65536) - 4 * 32768 }
        assertTrue(run(MicChain(), input).contentEquals(input))
    }

    @Test fun gain_applies_after_the_first_block_without_fade_in() {
        val c = MicChain(); c.setVolume(25)          // 增益 0.5
        val out = run(c, IntArray(2400) { 10000 })
        assertEquals("第一个样本就是目标增益，不从 0 淡入", 5000, out[0])
        assertEquals(5000, out[2399])
    }

    @Test fun gain_changes_ramp_smoothly_without_steps() {
        val c = MicChain(); c.setVolume(100)         // 8.0
        run(c, IntArray(480) { 1000 })               // 先让增益初始化到 8.0
        c.setVolume(0)                               // 突然静音
        val out = run(c, IntArray(48000) { 1000 })
        var maxStep = 0
        for (i in 1 until out.size) maxStep = maxOf(maxStep, abs(out[i] - out[i - 1]))
        assertTrue("相邻样本跳变 $maxStep 应远小于直接跳到 0 的 8000", maxStep < 30)
        assertEquals(0, out[out.size - 1])
        assertTrue("降到 0 不会过冲成负数", out.all { it >= 0 })
        assertTrue("斜坡不是瞬间的", out[10] > 7000)
    }

    @Test fun gain_ramp_converges_exactly_then_bypasses_when_unity() {
        val c = MicChain(); c.setVolume(71)
        run(c, IntArray(480) { 100 })
        c.setVolume(100)
        run(c, IntArray(48000) { 100 })
        assertEquals(8f, c.currentGain, 0f)
        val c2 = MicChain(); c2.setVolume(50); run(c2, IntArray(480) { 1 })   // 2.0
        c2.targetGain = 1f
        run(c2, IntArray(48000) { 1 })
        assertEquals(1f, c2.currentGain, 0f)
        val x = IntArray(100) { it * 100 - 5000 }
        assertTrue("回到 1.0 后逐样本直通", run(c2, x).contentEquals(x))
    }

    @Test fun mixer_applies_chain_before_limiter() {
        val m = MicMixer()
        m.chain.setVolume(100)                       // 8 倍
        for (k in 0 until 20) m.onPacket("a", k.toLong(), 48000, ShortArray(480) { 20000 }, 480, k * 10_000_000L)
        val out = ShortArray(240)
        var peak = 0
        for (c in 0 until 20) { m.mix(out, 240, 200_000_000L + c * 5_000_000L); for (v in out) peak = maxOf(peak, abs(v.toInt())) }
        assertEquals("20000×8 = 160000 超出 16 位，被限幅器贴住满幅", 32767, peak)
    }

    /** 8 倍增益 + 满幅输入（含 4 路叠加、正负两个方向）：限幅器输出必须落在 int16 内、符号不回绕。 */
    @Test fun max_gain_with_full_scale_input_never_overflows_int16() {
        for ((level, sign) in listOf(32767 to 1, -32768 to -1)) {
            for (sources in 1..4) {
                val m = MicMixer()
                m.chain.setVolume(100)                         // 8 倍
                val ids = (0 until sources).map { "p$it" }
                for (k in 0 until 20) for (id in ids)
                    m.onPacket(id, k.toLong(), 48000, ShortArray(480) { level.toShort() }, 480, k * 10_000_000L)
                val out = ShortArray(240)
                var peak = 0
                var checked = 0
                for (c in 0 until 20) {
                    m.mix(out, 240, 200_000_000L + c * 5_000_000L)
                    for (v in out) {
                        val x = v.toInt()
                        if (x != 0) { assertTrue("符号回绕 level=$level sources=$sources v=$x", x * sign > 0); checked++ }
                        peak = maxOf(peak, abs(x))
                    }
                }
                assertTrue("应有非零输出", checked > 0)
                assertEquals("level=$level sources=$sources", if (sign > 0) 32767 else 32768, peak)
            }
        }
    }

    @Test fun peak_log_prints_every_fifth_tick_with_max_dbfs_and_gain() {
        val log = MicPeakLog(5)
        for (i in 1..4) assertEquals(null, log.tick(mapOf("abcd1234" to 0.1 * i), 4f))
        val line = log.tick(mapOf("abcd1234" to 0.5), 4f)!!
        assertTrue(line, line.contains("abcd") && line.contains("-6.0 dBFS") && line.contains("4.00x"))
        assertEquals("打印后重新计数", null, log.tick(mapOf("abcd1234" to 0.0), 1f))
        assertEquals("-inf dBFS", MicPeakLog.dbfs(0.0))
        assertEquals("0.0 dBFS", MicPeakLog.dbfs(1.0))
    }
}
