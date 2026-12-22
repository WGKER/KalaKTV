package com.kalaktv.tv.audio

/**
 * 落位不可用时的兜底：把多声道缩混成立体声“原唱”（所有声道都出来，人声也在）。
 * 不直通多声道是因为有的机器建不出 4 声道 AudioTrack（模拟器上实测抛 IllegalStateException），
 * 直通会让整首播放失败。
 *
 * - 4 声道（4.0：FL FR BL BR）：L = FL + BL，R = FR + BR
 * - 6 声道（5.1：FL FR FC LFE BL BR）：L = FL + 0.707·FC + 0.707·BL，R 对称，LFE 丢弃
 * - 其他：偶数下标进左、奇数下标进右（单声道进两边）
 * 再按每边最大可能和归一化，保证不削波。
 */
object FoldDown {
    private const val M3DB = 0.70710677f

    /** 每个输入声道分到左右的增益（已归一化）。 */
    fun gains(ch: Int): Pair<FloatArray, FloatArray> {
        val l = FloatArray(ch); val r = FloatArray(ch)
        when (ch) {
            1 -> { l[0] = 1f; r[0] = 1f }
            4 -> { l[0] = 1f; l[2] = 1f; r[1] = 1f; r[3] = 1f }
            6 -> { l[0] = 1f; l[2] = M3DB; l[4] = M3DB; r[1] = 1f; r[2] = M3DB; r[5] = M3DB }
            else -> for (i in 0 until ch) if (i % 2 == 0) l[i] = 1f else r[i] = 1f
        }
        val ls = l.sum().coerceAtLeast(1f); val rs = r.sum().coerceAtLeast(1f)
        for (i in 0 until ch) { l[i] /= ls; r[i] /= rs }
        return l to r
    }

    /** [input] 交错 [frames]×[ch] → [out] 交错 [frames]×2。 */
    fun process(input: FloatArray, frames: Int, ch: Int, out: FloatArray, g: Pair<FloatArray, FloatArray> = gains(ch)) {
        val (gl, gr) = g
        for (f in 0 until frames) {
            var l = 0f; var r = 0f
            val base = f * ch
            for (c in 0 until ch) { val x = input[base + c]; l += x * gl[c]; r += x * gr[c] }
            out[f * 2] = l.coerceIn(-1f, 1f)
            out[f * 2 + 1] = r.coerceIn(-1f, 1f)
        }
    }
}
