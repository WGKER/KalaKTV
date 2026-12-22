package com.kalaktv.tv.audio

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 纯 DSP：把交错的多声道 float PCM 按 [MixRouting] 混成交错立体声。
 *
 * - 原唱音量 k ∈ [0,1] 可连续调节。伴奏增益与人声增益各自按每帧固定步长线性逼近目标，
 *   从 0 到 1 用时 [rampMs]，切换无阶跃（无爆音）：
 *     isolated：     伴奏 1，人声 k
 *     original_mix： 伴奏 1−k，原唱 k
 *   vocal_kind 在播放中改变，也只是增益目标变化，同样走斜坡。
 * - 声道下标在播放中改变：先在 [rampMs] 内淡出、换落位、再淡入，不会把两套落位的样本硬拼在一起。
 * - 输出过一个无前视的立体声联动峰值限幅器：瞬时压到 [ceiling] 以下，再按 [releaseMs] 缓慢恢复。
 *   正常电平（不超过 ceiling）时增益恒为 1，输出与公式逐样本相等。
 *
 * 不依赖 Android 或 Media3，可在 JVM 单测。只在音频线程调用 [process]；
 * [targetLevel] / [targetRouting] 可跨线程写，下一个处理块开始生效。
 */
class StereoMixCore(
    val sampleRate: Int,
    initialRouting: MixRouting,
    val rampMs: Float = DEFAULT_RAMP_MS,
    val ceiling: Float = DEFAULT_CEILING,
    val releaseMs: Float = DEFAULT_RELEASE_MS,
) {
    @Volatile
    var targetLevel: Float = 0f
        set(value) { if (!value.isNaN()) field = value.coerceIn(0f, 1f) }

    @Volatile
    var targetRouting: MixRouting = initialRouting

    /** 当前生效的落位（只在音频线程读写）。 */
    var activeRouting: MixRouting = initialRouting
        private set

    var instGain: Float = 1f
        private set
    var vocalGain: Float = 0f
        private set

    /** 当前（已斜坡后的）原唱音量 = 人声增益。 */
    val currentLevel: Float get() = vocalGain

    /** 换落位用的淡入淡出增益。 */
    var switchGain: Float = 1f
        private set

    /** 当前限幅增益（1 = 未压缩）。 */
    var limiterGain: Float = 1f
        private set

    /** 自上次读取以来限幅器最大压缩量（线性增益最小值），供诊断显示。 */
    @Volatile
    var minLimiterGainSinceRead: Float = 1f

    private val rampFrames: Int = max(1, (rampMs * sampleRate / 1000f).roundToInt())
    private val rampStep: Float = 1f / rampFrames
    private val releaseCoef: Float =
        exp(-1.0 / (releaseMs.toDouble() * sampleRate / 1000.0)).toFloat()

    /** 跳过所有斜坡，立刻到目标（seek/flush 后没有连续性需要保持）。 */
    fun snapToTarget() {
        activeRouting = targetRouting
        val k = targetLevel
        vocalGain = k
        instGain = instTarget(activeRouting.vocalKind, k)
        switchGain = 1f
        limiterGain = 1f
    }

    private fun instTarget(kind: VocalKind, k: Float) = if (kind == VocalKind.ORIGINAL_MIX) 1f - k else 1f

    private fun sameChannels(a: MixRouting, b: MixRouting) =
        a.instrumentalLeft == b.instrumentalLeft && a.instrumentalRight == b.instrumentalRight &&
            a.vocalLeft == b.vocalLeft && a.vocalRight == b.vocalRight

    /**
     * @param input 交错多声道，[frames] × [inChannels]；[inChannels] 必须大于落位里的最大下标
     * @param out   交错立体声，至少 [frames] × 2
     */
    fun process(input: FloatArray, frames: Int, inChannels: Int, out: FloatArray) {
        val k = targetLevel
        var r = activeRouting
        // 目标落位超出当前声道数（跨线程设置的竞态）就先不换，绝不越界读
        val wanted = targetRouting.takeIf { it.maxIndex < inChannels } ?: r
        if (wanted.vocalKind != r.vocalKind && sameChannels(wanted, r)) r = wanted   // 只改 kind：增益斜坡即可
        val needSwitch = !sameChannels(wanted, r)

        var gI = instGain
        var gV = vocalGain
        var sw = switchGain
        var gain = limiterGain
        var minGain = minLimiterGainSinceRead
        val step = rampStep
        val c = ceiling
        val rel = releaseCoef
        var swapPending = needSwitch

        var il = r.instrumentalLeft; var ir = r.instrumentalRight
        var vl = r.vocalLeft; var vr = r.vocalRight
        var gIT = instTarget(r.vocalKind, k)

        var inPos = 0
        var outPos = 0
        for (f in 0 until frames) {
            if (swapPending) {
                sw -= step
                if (sw <= 0f) {
                    sw = 0f
                    r = wanted
                    il = r.instrumentalLeft; ir = r.instrumentalRight
                    vl = r.vocalLeft; vr = r.vocalRight
                    gIT = instTarget(r.vocalKind, k)
                    swapPending = false
                }
            } else if (sw < 1f) {
                sw = minOf(1f, sw + step)
            }
            if (gV != k) gV = if (gV < k) minOf(k, gV + step) else maxOf(k, gV - step)
            if (gI != gIT) gI = if (gI < gIT) minOf(gIT, gI + step) else maxOf(gIT, gI - step)

            var l = sw * (gI * input[inPos + il] + gV * input[inPos + vl])
            var rr = sw * (gI * input[inPos + ir] + gV * input[inPos + vr])

            // 限幅：先向 1 释放，再按峰值瞬时压
            gain = 1f - (1f - gain) * rel
            val peak = max(abs(l), abs(rr))
            if (peak * gain > c) gain = c / peak
            if (gain < minGain) minGain = gain
            l *= gain
            rr *= gain
            out[outPos] = l.coerceIn(-1f, 1f)        // 安全钳位（理论上不会触发）
            out[outPos + 1] = rr.coerceIn(-1f, 1f)

            inPos += inChannels
            outPos += 2
        }
        activeRouting = r
        instGain = gI
        vocalGain = gV
        switchGain = sw
        limiterGain = gain
        minLimiterGainSinceRead = minGain
    }

    companion object {
        const val DEFAULT_RAMP_MS = 30f
        const val DEFAULT_CEILING = 0.98f
        const val DEFAULT_RELEASE_MS = 150f
    }
}
