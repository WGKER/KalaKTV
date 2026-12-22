package com.kalaktv.tv.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 解码闸测试素材里每个源声道放一个不同频率的正弦音（见 tv-app/testmedia/make_test_media.sh）。
 * 两边必须一致，改这里也要改脚本。
 */
object TestTones {
    /** 源声道 i 的正弦频率（Hz）。下标 3 在 5.1 里是 LFE，故用低频。 */
    val FREQS_HZ = intArrayOf(400, 600, 900, 90, 1300, 1700, 2200, 2600)
}

/** 一个解码后声道的读数。 */
data class ChannelReading(
    val rmsDb: Float,
    /** 最强的测试音对应的源声道下标；-1 = 静音或识别不出。 */
    val dominantSource: Int,
    /** 最强测试音占所有测试音能量的比例（1 = 纯净；明显 < 1 说明被下混或串音）。 */
    val purity: Float,
)

data class ProbeResult(val sampleRate: Int, val channels: List<ChannelReading>) {
    /** 每个声道里的主测试音都等于自己的下标 → 声道没有错位、没有被下混。 */
    val mappingIdentity: Boolean
        get() = channels.isNotEmpty() &&
            channels.withIndex().all { (i, c) -> c.dominantSource == i && c.purity > 0.8f }
}

/**
 * 在音频线程上累积一块多声道 PCM，用 Goertzel 在每个声道测各测试频率的能量。
 * 结果通过 [latest] 跨线程发布。计算量：8 频点 × 8 声道 × 4096 帧 ≈ 26 万次乘加 / 块（约 90 ms 一块）。
 */
class ChannelProbe(
    private val sampleRate: Int,
    private val channelCount: Int,
    private val blockFrames: Int = 4096,
    private val freqs: IntArray = TestTones.FREQS_HZ,
) {
    @Volatile
    var latest: ProbeResult? = null
        private set

    private val buf = FloatArray(blockFrames * channelCount)
    private var filled = 0
    private val coefs = FloatArray(freqs.size) { 2f * cos(2.0 * PI * freqs[it] / sampleRate).toFloat() }

    fun feed(interleaved: FloatArray, frames: Int) {
        var f = 0
        while (f < frames) {
            val n = minOf(frames - f, blockFrames - filled)
            System.arraycopy(interleaved, f * channelCount, buf, filled * channelCount, n * channelCount)
            filled += n
            f += n
            if (filled == blockFrames) {
                analyze()
                filled = 0
            }
        }
    }

    private fun analyze() {
        val readings = ArrayList<ChannelReading>(channelCount)
        val power = FloatArray(freqs.size)
        for (ch in 0 until channelCount) {
            var sumSq = 0.0
            var i = ch
            while (i < buf.size) { val x = buf[i]; sumSq += x * x; i += channelCount }
            val rms = sqrt(sumSq / blockFrames).toFloat()
            val rmsDb = if (rms > 1e-7f) 20f * log10(rms) else -140f
            var total = 0f
            var best = -1
            var bestP = 0f
            for (k in freqs.indices) {
                val p = goertzel(ch, coefs[k])
                power[k] = p
                total += p
                if (p > bestP) { bestP = p; best = k }
            }
            val ok = rmsDb > -60f && total > 0f
            readings += ChannelReading(
                rmsDb = rmsDb,
                dominantSource = if (ok) best else -1,
                purity = if (ok) bestP / total else 0f,
            )
        }
        latest = ProbeResult(sampleRate, readings)
    }

    private fun goertzel(ch: Int, coef: Float): Float {
        var s1 = 0f
        var s2 = 0f
        var i = ch
        while (i < buf.size) {
            val s = buf[i] + coef * s1 - s2
            s2 = s1
            s1 = s
            i += channelCount
        }
        return s1 * s1 + s2 * s2 - coef * s1 * s2
    }
}
