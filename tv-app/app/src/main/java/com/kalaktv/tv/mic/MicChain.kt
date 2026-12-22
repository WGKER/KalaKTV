package com.kalaktv.tv.mic

import kotlin.math.exp

/**
 * 麦克风音量曲线（协议 5）：增益 = (v/100)² × 8，100 = 8 倍、71 ≈ 4 倍、50 = 2 倍、35 ≈ 1 倍（原始电平）、0 = 静音。
 * 手机端不再衰减（固定 1 倍），所以这里要给够余量；大增益下的削顶由混音之后的 [MicMixer.Limiter] 兜底。
 */
object MicVolume {
    const val MAX_GAIN = 8f

    fun gainFor(volume: Int): Float {
        val x = volume.coerceIn(0, 100) / 100f
        return x * x * MAX_GAIN
    }
}

/**
 * 诊断日志的聚合：引擎每秒喂一次各路麦的峰值电平（0..1），攒满 [everyTicks] 次吐出一行文本。
 * 峰值在每路 stats 里读后清零，所以这里取这几秒内的最大值；纯 Kotlin，方便单测。
 */
class MicPeakLog(private val everyTicks: Int = 5) {
    private val peaks = LinkedHashMap<String, Double>()
    private var ticks = 0

    /** [levels]：id → 本秒峰值；[gain]：当前麦克风增益。到点返回要打的一行，否则 null。 */
    fun tick(levels: Map<String, Double>, gain: Float): String? {
        for ((id, v) in levels) peaks[id] = maxOf(peaks[id] ?: 0.0, v)
        if (++ticks < everyTicks) return null
        val line = if (peaks.isEmpty()) "麦克风电平：无麦 增益 ${"%.2f".format(gain)}x"
        else peaks.entries.joinToString("；", "麦克风电平（近 ${everyTicks}s 峰值）：") { (id, v) ->
            "${MicMixer.shortId(id)} ${dbfs(v)}"
        } + " 增益 ${"%.2f".format(gain)}x"
        peaks.clear(); ticks = 0
        return line
    }

    companion object {
        fun dbfs(level: Double): String =
            if (level <= 1e-6) "-inf dBFS" else "%.1f dBFS".format(20.0 * kotlin.math.log10(level))
    }
}

/**
 * 混音之后、限幅之前的处理：麦克风音量（带平滑斜坡防爆音）→ 混响。
 * 默认（增益 1.0、混响 off）整段旁路，输出与输入逐样本一致。线程：设置值随时写，[process] 只在音频线程。
 */
class MicChain(rate: Int = MicMixer.OUTPUT_RATE) {
    companion object {
        /** 增益斜坡时间常数。 */
        const val GAIN_RAMP_MS = 15.0
        private const val SNAP = 1e-4f
    }

    val reverb = Reverb(rate)

    @Volatile var targetGain: Float = 1f
    /** 当前（斜坡中的）增益；初始等于目标，不做从 0 淡入。 */
    @Volatile var currentGain: Float = 1f; private set
    private var gainInit = false
    private val coef = (1.0 - exp(-1.0 / (GAIN_RAMP_MS * 1e-3 * rate))).toFloat()

    fun setVolume(v: Int) { targetGain = MicVolume.gainFor(v) }
    fun setReverb(l: ReverbLevel) { reverb.level = l }

    fun process(acc: IntArray, n: Int) {
        val t = targetGain
        var g = currentGain
        if (!gainInit) { g = t; gainInit = true }
        if (g != 1f || t != 1f) {
            for (i in 0 until n) {
                // 大增益时 float 步长变大，阈值跟着放大，否则会停在离目标 3e-4 处
                if (g != t) { g += (t - g) * coef; if (kotlin.math.abs(t - g) < SNAP * maxOf(1f, t)) g = t }
                acc[i] = Math.round(acc[i] * g)
            }
            currentGain = g
        } else currentGain = 1f
        reverb.process(acc, n)
    }
}
