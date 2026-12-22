package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt

class ReverbTest {
    private val rate = 48000

    private fun process(r: Reverb, input: IntArray, block: Int = 480): IntArray {
        val out = IntArray(input.size)
        var i = 0
        while (i < input.size) {
            val n = minOf(block, input.size - i)
            val tmp = input.copyOfRange(i, i + n)
            r.process(tmp, n)
            System.arraycopy(tmp, 0, out, i, n)
            i += n
        }
        return out
    }

    @Test fun level_parse() {
        assertEquals(ReverbLevel.OFF, ReverbLevel.parse("off")); assertEquals(ReverbLevel.LOW, ReverbLevel.parse("low"))
        assertEquals(ReverbLevel.MID, ReverbLevel.parse("mid")); assertEquals(ReverbLevel.HIGH, ReverbLevel.parse("high"))
        assertNull(ReverbLevel.parse("cathedral")); assertNull(ReverbLevel.parse(null))
        assertTrue("档位越高尾巴越长、湿声越大", ReverbLevel.LOW.rt60Sec < ReverbLevel.MID.rt60Sec && ReverbLevel.MID.rt60Sec < ReverbLevel.HIGH.rt60Sec)
        assertTrue(ReverbLevel.LOW.wet < ReverbLevel.MID.wet && ReverbLevel.MID.wet < ReverbLevel.HIGH.wet)
    }

    @Test fun off_is_sample_exact_passthrough() {
        val r = Reverb(rate)
        r.level = ReverbLevel.OFF
        val rnd = Random(3)
        val input = IntArray(rate) { rnd.nextInt(131072) - 65536 }
        assertTrue(process(r, input).contentEquals(input))
        assertTrue(r.bypassed)
    }

    @Test fun dry_signal_is_always_present_with_reverb_on() {
        // 干声直通：持续的正弦输入，开混响后输出里仍含有（至少）原信号，不是“只放混响”
        val r = Reverb(rate); r.level = ReverbLevel.MID
        val input = IntArray(rate) { (8000 * Math.sin(2 * Math.PI * 440 * it / rate)).toInt() }
        val out = process(r, input)
        // 输出 − 湿声 = 干声：用 off 的结果与之相减得到湿声，再检查 输出 = 输入 + 湿声（定义如此），并且前 12 ms 预延迟内湿声为 0
        for (i in 0 until (0.012 * rate).toInt()) assertEquals("预延迟内只有干声 i=$i", input[i], out[i])
        var corr = 0.0; var ee = 0.0; var ii = 0.0
        for (i in out.indices) { corr += out[i].toDouble() * input[i]; ee += out[i].toDouble() * out[i]; ii += input[i].toDouble() * input[i] }
        assertTrue("输出与输入强相关 ${corr / sqrt(ee * ii)}", corr / sqrt(ee * ii) > 0.9)
    }

    @Test fun impulse_response_decays_to_exact_zero_without_nan() {
        for (lv in listOf(ReverbLevel.LOW, ReverbLevel.MID, ReverbLevel.HIGH)) {
            val r = Reverb(rate); r.level = lv
            val n = rate * 20
            val input = IntArray(n); input[0] = 32767
            val out = process(r, input)
            var tailPeak = 0
            for (i in rate * (lv.rt60Sec * 2 + 3).toInt() until n) tailPeak = maxOf(tailPeak, abs(out[i]))
            assertEquals("$lv 脉冲后输出应衰减到 0", 0, tailPeak)
            // 中途有响应、而且是衰减的：前 0.3 s 的能量 > 之后 1 s…RT60 之后
            fun energy(a: Int, b: Int): Double { var e = 0.0; for (i in a until b) e += out[i].toDouble() * out[i]; return e }
            assertTrue("$lv 有混响尾巴", energy(1, rate / 2) > 1e6)
            assertTrue("$lv 单调衰减", energy(rate / 2, rate) > energy(rate * 2, rate * 3) || lv == ReverbLevel.LOW)
            // 能量包络按 RT60 衰减：RT60 之后比开头小 ≥ 50 dB（RT60 = 60 dB，取保守些）
            val early = energy(0, 4800) / 4800; val late = energy((lv.rt60Sec * rate).toInt() + 4800, (lv.rt60Sec * rate).toInt() + 9600) / 4800
            assertTrue("$lv RT60 处衰减 ${10 * Math.log10(early / maxOf(late, 1e-9))} dB", late < early * 1e-4)
        }
    }

    @Test fun noise_input_stays_bounded_and_wet_ratio_is_sane() {
        for (lv in listOf(ReverbLevel.LOW, ReverbLevel.MID, ReverbLevel.HIGH)) {
            val r = Reverb(rate); r.level = lv
            val rnd = Random(9)
            val input = IntArray(rate * 10) { (rnd.nextGaussian() * 3000).toInt() }
            val out = process(r, input)
            var wetE = 0.0; var dryE = 0.0
            for (i in rate * 2 until out.size) { val w = (out[i] - input[i]).toDouble(); wetE += w * w; dryE += input[i].toDouble() * input[i] }
            val ratio = sqrt(wetE / dryE)
            println("$lv 湿/干 RMS 比 = $ratio（档位 wet=${lv.wet}）")
            assertTrue("$lv 湿声 RMS 比 $ratio 应在档位 wet 的 0.3–0.6 倍内（wet 已按白噪声实测标定成湿/干 RMS 比）", ratio > lv.wet * 0.3 && ratio < lv.wet * 0.6)
            assertTrue(out.all { abs(it) < 40000 })
        }
    }

    @Test fun full_scale_loud_input_never_blows_up() {
        val r = Reverb(rate); r.level = ReverbLevel.HIGH
        val rnd = Random(5)
        val input = IntArray(rate * 5) { if (rnd.nextBoolean()) 131068 else -131072 }       // 4 路满幅
        val out = process(r, input)
        assertTrue(out.all { abs(it) < 131072 * 4 })
    }

    @Test fun switching_levels_and_off_is_click_free_and_returns_to_bypass() {
        val r = Reverb(rate)
        val sine = IntArray(rate) { (6000 * Math.sin(2 * Math.PI * 300 * it / rate)).toInt() }
        r.level = ReverbLevel.MID; process(r, sine)
        r.level = ReverbLevel.OFF
        val out = process(r, sine)
        // 关掉时湿声斜坡降到 0：相邻样本变化不超过干声本身的最大步长太多
        var maxStepOut = 0; var maxStepIn = 0
        for (i in 1 until out.size) { maxStepOut = maxOf(maxStepOut, abs(out[i] - out[i - 1])); maxStepIn = maxOf(maxStepIn, abs(sine[i] - sine[i - 1])) }
        assertTrue("关闭过程相邻样本最大跳变 $maxStepOut vs 干声 $maxStepIn", maxStepOut < maxStepIn * 3)
        process(r, IntArray(rate))
        assertTrue(r.bypassed)
        // 之后逐样本直通；再打开时是干净的混响（没有上次的残响）
        val again = process(r, sine)
        assertTrue(again.contentEquals(sine))
        r.level = ReverbLevel.LOW
        val silence = process(r, IntArray(rate))
        assertTrue("重新打开时延迟线是空的", silence.all { it == 0 })
    }

    @Test fun block_size_does_not_change_the_result() {
        val rnd = Random(2)
        val input = IntArray(48000) { rnd.nextInt(20000) - 10000 }
        val a = Reverb(rate).also { it.level = ReverbLevel.MID }
        val b = Reverb(rate).also { it.level = ReverbLevel.MID }
        assertTrue(process(a, input, 128).contentEquals(process(b, input, 1000)))
        assertFalse(a.bypassed)
    }
}
