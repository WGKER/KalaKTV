package com.kalaktv.tv.play

import androidx.media3.datasource.DataSource
import com.kalaktv.tv.audio.MixRouting

/**
 * 播放时的原/伴唱切换模式。
 */
enum class TrackMode {
    /** NAS 封装的多声道（4.0/5.1），由 KaraokeMixAudioProcessor 混音。 */
    MULTI_CHANNEL,
    /** 2 声道左右分轨（如旧式 KTV 立体声），由 KaraokeMixAudioProcessor 做 L/R 分离。 */
    LR_SPLIT,
    /** 单文件多条独立音轨（MKV/MP4/TS 双音轨），由 ExoPlayer 音轨切换控制。 */
    DUAL_TRACK,
    /** 普通单轨（不支持原伴唱切换，直接透传）。 */
    SINGLE,
}

/**
 * 电视端直连播放描述（用于网盘原画流、maidong 流式解密、本地 U 盘文件等，不经 NAS 封装）。
 */
data class DirectMedia(
    val uri: String,
    val headers: Map<String, String> = emptyMap(),
    val trackMode: TrackMode = TrackMode.DUAL_TRACK,
    /**
     * 默认伴奏位置：
     * - DUAL_TRACK：伴奏音轨下标（0 或 1）；
     * - LR_SPLIT：0 = 左声道伴奏，1 = 右声道伴奏。
     */
    val accompIndex: Int = 0,
    val lyricsText: String? = null,
    val hasVideo: Boolean = true,
    /** 可选自定义 DataSource.Factory（例如 maidong 边下边解密 DataSource）。 */
    val dataSourceFactory: DataSource.Factory? = null,
) {
    fun initialRouting(swapped: Boolean = false): MixRouting? {
        if (trackMode != TrackMode.LR_SPLIT) return null
        val leftAccomp = (accompIndex == 0) xor swapped
        return if (leftAccomp) MixRouting.splitLeftAccomp() else MixRouting.splitRightAccomp()
    }
}

/**
 * 纯逻辑：根据音轨总数、默认伴奏轨、当前是否要原唱、是否人工对调，算出目标音轨下标。
 * 不依赖 Android/Media3，便于 JVM 单测。
 */
object DualTrackSelector {
    /**
     * 返回应选中的音轨下标（0 或 1）；音轨数 < 2 时返回 null（无法切换）。
     */
    fun targetTrackIndex(
        audioTrackCount: Int,
        accompIndex: Int,
        wantOriginal: Boolean,
        swapped: Boolean = false,
    ): Int? {
        if (audioTrackCount < 2) return null
        val normAccomp = if (accompIndex == 1) 1 else 0
        val effectiveAccomp = if (swapped) 1 - normAccomp else normAccomp
        return if (wantOriginal) 1 - effectiveAccomp else effectiveAccomp
    }
}

/** 直连歌曲能不能“对调音轨”：null = 能；否则是给用户看的原因。[mode] 为 null 表示当前不是直连项。 */
internal fun swapBlockReason(mode: TrackMode?, audioTrackCount: Int): String? = when (mode) {
    TrackMode.LR_SPLIT -> null
    TrackMode.DUAL_TRACK -> when {
        audioTrackCount >= 2 -> null
        audioTrackCount == 0 -> "音轨还没读出来，稍后再试"
        else -> "只有 1 条音轨，没有可对调的"
    }
    else -> "当前歌曲不支持直连对调"
}
