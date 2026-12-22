package com.kalaktv.tv.mic

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/** 混响档位（房间设置 `reverb`：off/low/mid/high）。参数是第一版初值，真机上听了再调（协议 5、10 第 5 条）。 */
enum class ReverbLevel(val key: String, val rt60Sec: Float, val wet: Float, val damping: Float) {
    OFF("off", 0f, 0f, 0f),
    LOW("low", 0.7f, 0.36f, 0.35f),
    MID("mid", 1.2f, 0.69f, 0.40f),
    HIGH("high", 1.9f, 1.2f, 0.45f);

    companion object {
        /** 不认识的取值返回 null（调用方保持原档位）。 */
        fun parse(key: String?): ReverbLevel? = values().firstOrNull { it.key == key }
    }
}

/**
 * 轻量混响：预延迟 → 两级串联全通（扩散）→ 4 线反馈延迟网络（FDN，Hadamard 反馈矩阵，线内一阶低通阻尼）。
 * 纯 Kotlin、单声道、处理过程无分配，可在 JVM 上单测。
 *
 * - 干声始终直通：输出 = 干声 + 湿声 × 档位 wet；湿声只走旁路（M0：只放混响不放原声，用户觉得不好）。
 * - 稳定性：Hadamard/2 是正交矩阵，每条线的反馈增益 < 1（由 RT60 推出），阻尼低通增益 ≤ 1，所以环路总是收缩的；
 *   脉冲输入后尾巴按 RT60 衰减，低于 [FLUSH] 的值直接清零（避免次正规数拖慢 CPU），最终严格归零。
 * - off 档：wet 先在 [RAMP_MS] 内斜坡降到 0（不爆音），之后整段旁路并在下一次处理时清空延迟线，
 *   此时 [process] 对样本不做任何改动（逐样本直通）。重新打开时从空的混响开始。
 * - 线程：[level] 可由任意线程设置（volatile）；[process] 只在音频线程调用，延迟线只在那里读写。
 */
class Reverb(private val rate: Int = 48000) {
    companion object {
        /** 低于它的内部状态清零。 */
        const val FLUSH = 1e-15f
        const val RAMP_MS = 30.0
        private const val PREDELAY_MS = 12.0
        private val AP_LEN = intArrayOf(241, 163)
        private const val AP_GAIN = 0.6f
        /** 4 条 FDN 延迟线的长度（48 kHz 下 30–52 ms，互质，取素数）。 */
        private val FDN_LEN = intArrayOf(1453, 1801, 2111, 2503)
        private const val INJECT = 0.5f
    }

    @Volatile var level: ReverbLevel = ReverbLevel.OFF

    private val rateScale = rate / 48000.0
    private val preLen = maxOf(1, (PREDELAY_MS * rate / 1000.0).toInt())
    private val pre = FloatArray(preLen)
    private var preW = 0

    private val apLen = IntArray(2) { maxOf(2, (AP_LEN[it] * rateScale).toInt()) }
    private val apBuf = Array(2) { FloatArray(apLen[it]) }
    private val apPos = IntArray(2)

    private val len = IntArray(4) { maxOf(2, (FDN_LEN[it] * rateScale).toInt()) }
    private val buf = Array(4) { FloatArray(len[it]) }
    private val pos = IntArray(4)
    private val lp = FloatArray(4)
    private val fb = FloatArray(4)
    private val o = FloatArray(4)
    private val ff = FloatArray(4)

    private var damping = 0f
    private var norm = 0f            // 湿声归一化：√(1−g²)，使白噪声输入时湿/干功率比 ≈ wet²
    private var wetTarget = 0f
    private var wet = 0f
    private var active = false       // 延迟线里可能有声音
    private var applied: ReverbLevel? = null
    private val rampCoef = (1.0 - kotlin.math.exp(-1.0 / (RAMP_MS * 1e-3 * rate))).toFloat()

    /** 测试用：所有内部状态绝对值之和。 */
    internal fun stateAbsSum(): Double {
        var t = 0.0
        for (x in pre) t += abs(x)
        for (b in apBuf) for (x in b) t += abs(x)
        for (b in buf) for (x in b) t += abs(x)
        for (x in lp) t += abs(x)
        return t
    }

    /** 当前是否完全旁路（off 且尾巴已清空）。测试用。 */
    val bypassed: Boolean get() = !active && level == ReverbLevel.OFF

    private fun applyLevel(l: ReverbLevel) {
        applied = l
        wetTarget = l.wet
        if (l == ReverbLevel.OFF) return          // 保留旧的反馈参数，让 wet 斜坡降完
        damping = l.damping
        var gSq = 0f
        for (i in 0 until 4) {
            fb[i] = 10.0.pow(-3.0 * len[i] / (l.rt60Sec * rate)).toFloat()
            gSq += fb[i] * fb[i]
        }
        norm = sqrt(1f - gSq / 4f)
        active = true
    }

    private fun clear() {
        java.util.Arrays.fill(pre, 0f); preW = 0
        for (k in 0 until 2) { java.util.Arrays.fill(apBuf[k], 0f); apPos[k] = 0 }
        for (i in 0 until 4) { java.util.Arrays.fill(buf[i], 0f); pos[i] = 0; lp[i] = 0f }
        wet = 0f
    }

    /** 对 acc[0 until n]（int，已乘过麦克风音量的干声）原地加上湿声。 */
    fun process(acc: IntArray, n: Int) {
        val l = level
        if (l != applied) {
            if (applied == null || applied == ReverbLevel.OFF && !active) clear()
            applyLevel(l)
        }
        if (!active) return                        // off 且已清空：不碰样本
        val h = 0.5f
        for (s in 0 until n) {
            val dry = acc[s].toFloat()
            // 湿声增益斜坡
            wet += (wetTarget - wet) * rampCoef
            if (wetTarget == 0f && wet < 1e-4f) wet = 0f
            // 预延迟
            val x0 = pre[preW]; pre[preW] = dry; if (++preW == preLen) preW = 0
            // 两级全通扩散
            var x = x0
            for (k in 0 until 2) {
                val b = apBuf[k]; val p = apPos[k]
                val d = b[p]
                var nb = x + AP_GAIN * d                    // v = x + g·v[n−D]
                var y = d - AP_GAIN * nb                    // y = v[n−D] − g·v：标准 Schroeder 全通
                if (abs(y) < FLUSH) y = 0f             // 全通环也要清次正规数，否则静音输入下会卡在 1e-45 不归零
                if (abs(nb) < FLUSH) nb = 0f
                b[p] = nb
                if (++apPos[k] == apLen[k]) apPos[k] = 0
                x = y
            }
            // FDN：读各线输出 → 阻尼低通 → 乘反馈增益 → Hadamard/2 混合 → 加上输入写回
            for (i in 0 until 4) {
                val v = buf[i][pos[i]]
                o[i] = v
                var q = (1f - damping) * v + damping * lp[i]
                if (abs(q) < FLUSH) q = 0f
                lp[i] = q
                ff[i] = q * fb[i]
            }
            val f0 = ff[0]; val f1 = ff[1]; val f2 = ff[2]; val f3 = ff[3]
            val inj = x * INJECT
            buf[0][pos[0]] = h * (f0 + f1 + f2 + f3) + inj
            buf[1][pos[1]] = h * (f0 - f1 + f2 - f3) + inj
            buf[2][pos[2]] = h * (f0 + f1 - f2 - f3) + inj
            buf[3][pos[3]] = h * (f0 - f1 - f2 + f3) + inj
            for (i in 0 until 4) { if (++pos[i] == len[i]) pos[i] = 0 }
            val w = h * (o[0] - o[1] + o[2] - o[3]) * norm * wet
            acc[s] = Math.round(dry + (if (abs(w) < FLUSH) 0f else w))
        }
        if (wetTarget == 0f && wet == 0f) {
            // wet 已降到 0：延迟线里的尾巴已听不见，清空并旁路
            clear(); active = false
        }
    }
}
