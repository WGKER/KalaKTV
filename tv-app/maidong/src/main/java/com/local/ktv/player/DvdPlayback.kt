package com.local.ktv.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.kalaktv.tv.play.DualTrackSelector
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ts.KtvPsExtractor
import tv.danmaku.ijk.media.player.misc.IMediaDataSource
import java.io.IOException

/**
 * TCL 只有一个 AC3 解码器。DVD 的两条 AC3 子流（0x80/0x81）由同一个 KtvPsExtractor 分成两条音轨，
 * 一个 ProgressiveMediaSource 只读一遍文件；切原唱/伴唱是同一 period 内切轨，统一输出 PCM。
 */
internal fun newDvdPlayer(context: Context, source: IMediaDataSource): ExoPlayer {
    val renderers = object : DefaultRenderersFactory(context) {
        override fun buildVideoRenderers(
            context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean, eventHandler: android.os.Handler,
            eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long, out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>,
        ) {
            // DVD_DIAG 打开时换成带日志的子类；参数与默认一致（含 50 帧丢帧通知阈值）
            out.add(diagVideoRenderer(context, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs, enableDecoderFallback, eventHandler, eventListener))
        }
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            object : ForwardingAudioSink(DefaultAudioSink.Builder(context).build()) {
                override fun supportsFormat(format: Format) =
                    format.sampleMimeType == MimeTypes.AUDIO_RAW && super.supportsFormat(format)
                override fun getFormatSupport(format: Format) =
                    if (format.sampleMimeType == MimeTypes.AUDIO_RAW) super.getFormatSupport(format)
                    else AudioSink.SINK_FORMAT_UNSUPPORTED
            }
    }
    renderers.setEnableDecoderFallback(true)
    renderers.setMediaCodecSelector { type, secure, tunneling ->
        val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(type, secure, tunneling)
        if (type == MimeTypes.VIDEO_MPEG2) codecs.sortedByDescending { it.softwareOnly } else codecs
    }
    val media = source.progressive("SRC-A")
    return ExoPlayer.Builder(context, renderers).build().apply {
        if (DVD_DIAG) addAnalyticsListener(DiagAnalytics())
        setMediaSource(media)
        if (DVD_DIAG) startPosPoll(this)
    }
}

/**
 * 按子流号排序后再选：小子流号（0x80）= 下标 0 = 原唱，大子流号 = 伴唱，与旧的
 * DvdAudioSource(first = true) 读 0x80 作原唱一致；不依赖子流在文件里出现的先后。
 */
internal fun ExoPlayer.chooseDvdTrack(original: Boolean): Boolean {
    val tracks = sortDvdAudioGroups(currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO })
    val index = DualTrackSelector.targetTrackIndex(tracks.size, 1, original) ?: return false
    if (!tracks[index].isSelected) {
        trackSelectionParameters = trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .addOverride(TrackSelectionOverride(tracks[index].mediaTrackGroup, 0))
            .build()
    }
    return true
}

/** 音轨组按 DVD 子流号升序；认不出子流号的排在后面，保持原相对顺序。 */
internal fun sortDvdAudioGroups(groups: List<androidx.media3.common.Tracks.Group>): List<androidx.media3.common.Tracks.Group> =
    groups.sortedBy { dvdSubstreamKey(it.getTrackFormat(0).id) }

internal fun dvdSubstreamKey(formatId: String?): Int =
    KtvPsExtractor.dvdSubstreamOf(formatId).let { if (it < 0) Int.MAX_VALUE else it }

private fun IMediaDataSource.progressive(tag: String): ProgressiveMediaSource {
    val source = this
    val factory = DataSource.Factory {
        object : BaseDataSource(true) {
            private var cursor = 0L
            private var remaining = 0L
            private var opened = false
            private var readBytes = 0L
            private var openedNs = 0L
            override fun getUri(): Uri = Uri.parse(DVD_MEDIA_URI)
            override fun open(spec: DataSpec): Long {
                transferInitializing(spec)
                cursor = spec.position
                remaining = source.size - cursor
                if (remaining < 0) throw IOException("DVD offset out of range")
                if (spec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, spec.length)
                opened = true
                readBytes = 0L
                openedNs = System.nanoTime()
                if (DVD_DIAG) android.util.Log.i("DvdDiag", "$tag open pos=${spec.position} len=${spec.length}")
                transferStarted(spec)
                return remaining
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (remaining == 0L) return C.RESULT_END_OF_INPUT
                val n = source.readAt(cursor, buffer, offset, minOf(remaining, length.toLong()).toInt())
                if (n <= 0) throw IOException("DVD read interrupted")
                cursor += n
                readBytes += n
                remaining -= n
                bytesTransferred(n)
                return n
            }

            override fun close() {
                if (opened) {
                    if (DVD_DIAG) android.util.Log.i("DvdDiag", "$tag close readBytes=$readBytes ms=${(System.nanoTime() - openedNs) / 1_000_000}")
                    transferEnded()
                }
                opened = false
            }
        }
    }
    // 占位 Uri 必须带非本地 scheme：Uri.EMPTY 没有 scheme，DefaultLoadControl.isLocalPlayback 会判为本地播放，
    // 缓冲下限只剩 1 秒；"quark" 不在 LOCAL_PLAYBACK_SCHEMES 里，走流媒体默认值（50 秒）。数据源不读 uri。
    return ProgressiveMediaSource.Factory(factory, androidx.media3.extractor.ExtractorsFactory { arrayOf(KtvPsExtractor(true)) })
        .createMediaSource(MediaItem.fromUri(Uri.parse(DVD_MEDIA_URI)))
}

private const val DVD_MEDIA_URI = "quark://dvd"

/** 诊断：每 500ms 打一行播放位置/缓冲；播放器释放（onPlayerReleased）或进入 IDLE 后停止。 */
private fun startPosPoll(player: ExoPlayer) {
    val handler = android.os.Handler(player.applicationLooper)
    var stopped = false
    val tick = object : Runnable {
        override fun run() {
            if (stopped) return
            android.util.Log.i("DvdDiag", "POS pos=${player.currentPosition} buf=${player.bufferedPosition} totalBuf=${player.totalBufferedDuration} state=${player.playbackState} loading=${player.isLoading}")
            handler.postDelayed(this, 500)
        }
    }
    player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
        override fun onPlayerReleased(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime) {
            stopped = true
            handler.removeCallbacks(tick)
        }
    })
    handler.postDelayed(tick, 500)
}
