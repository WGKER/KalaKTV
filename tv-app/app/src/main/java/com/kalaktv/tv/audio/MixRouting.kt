package com.kalaktv.tv.audio

/**
 * 原唱轨的性质，对应服务端 meta.json 的 `audio.vocal_kind`。
 */
enum class VocalKind(val wire: String) {
    /** 分离出的纯人声：输出 = 伴奏 + k × 人声。 */
    ISOLATED("isolated"),

    /** 原唱轨本身是完整混音：输出 = (1−k) × 伴奏 + k × 原唱，k=1 时伴奏对静音，避免伴奏翻倍。 */
    ORIGINAL_MIX("original_mix");

    companion object {
        fun parse(s: String?): VocalKind =
            entries.firstOrNull { it.wire == s } ?: ISOLATED
    }
}

/**
 * 声道落位：伴奏对与原唱对在解码后多声道 PCM 里的下标（左, 右）。
 * 以 meta.json 的 instrumental_channels / vocal_channels 为准，不写死。
 */
data class MixRouting(
    val instrumentalLeft: Int,
    val instrumentalRight: Int,
    val vocalLeft: Int,
    val vocalRight: Int,
    val vocalKind: VocalKind,
    /** 左右分轨：一个声道同时喂左右两路，对内允许重复。只有下面的 split 构造会打开。 */
    val allowPairRepeat: Boolean = false,
) {
    constructor(instrumental: List<Int>, vocal: List<Int>, kind: VocalKind) :
        this(instrumental[0], instrumental[1], vocal[0], vocal[1], kind)

    val maxIndex: Int get() = maxOf(instrumentalLeft, instrumentalRight, vocalLeft, vocalRight)

    /** 返回 null 表示能用于 [channelCount] 声道的输入；否则返回不能用的原因。 */
    fun checkAgainst(channelCount: Int): String? {
        val all = listOf(instrumentalLeft, instrumentalRight, vocalLeft, vocalRight)
        if (all.any { it < 0 }) return "声道下标为负"
        if (maxIndex >= channelCount) {
            return "落位需要至少 ${maxIndex + 1} 声道，解码输出只有 $channelCount 声道"
        }
        val instSet = setOf(instrumentalLeft, instrumentalRight)
        val vocSet = setOf(vocalLeft, vocalRight)
        val repeated = !allowPairRepeat && all.toSet().size != 4
        if (repeated || instSet.intersect(vocSet).isNotEmpty()) return "伴奏对与原唱对的声道有重叠"
        return null
    }

    /** 对调伴奏对与原唱对。 */
    fun swapped(): MixRouting = MixRouting(vocalLeft, vocalRight, instrumentalLeft, instrumentalRight, vocalKind, allowPairRepeat)

    companion object {
        /** 服务端默认 4.0：伴奏 0,1；人声 2,3。 */
        fun default40(kind: VocalKind = VocalKind.ISOLATED) = MixRouting(0, 1, 2, 3, kind)

        /** 服务端 5.1：伴奏 0,1；人声 4,5（FC/LFE 静音）。 */
        fun default51(kind: VocalKind = VocalKind.ISOLATED) = MixRouting(0, 1, 4, 5, kind)

        /** 2 声道左右分轨：左声道(0)伴奏、右声道(1)原唱。 */
        fun splitLeftAccomp() = MixRouting(0, 0, 1, 1, VocalKind.ORIGINAL_MIX, allowPairRepeat = true)

        /** 2 声道左右分轨：右声道(1)伴奏、左声道(0)原唱。 */
        fun splitRightAccomp() = MixRouting(1, 1, 0, 0, VocalKind.ORIGINAL_MIX, allowPairRepeat = true)
    }
}
