package com.local.ktv.player

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.decoder.DecoderInputBuffer
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/** DVD 播放诊断开关。平时关着：逐帧和定时日志在电视上持续占 CPU。 */
internal const val DVD_DIAG = false

private const val TAG = "DvdDiag"
private const val LOG_LIMIT = 600

/** 纯诊断：逐帧记录视频渲染器的输入/输出/上屏/丢帧，行为一律原样调用 super。 */
internal class DiagVideoRenderer(builder: Builder) : MediaCodecVideoRenderer(builder) {
    private val nIn = AtomicInteger()
    private val nOut = AtomicInteger()
    private val nRender = AtomicInteger()
    private val nDrop = AtomicInteger()
    private val nSkip = AtomicInteger()
    private var logIn = 0
    private var logOut = 0
    private var logAct = 0
    private var lastSummaryMs = 0L

    private fun summary() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSummaryMs >= 2000) {
            lastSummaryMs = now
            Log.i(TAG, "SUMMARY in=${nIn.get()} out=${nOut.get()} render=${nRender.get()} drop=${nDrop.get()} skip=${nSkip.get()}")
        }
    }

    override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
        val f = formatHolder.format
        Log.i(TAG, "INPUT_FORMAT ${f?.width}x${f?.height} fps=${f?.frameRate} mime=${f?.sampleMimeType}")
        return super.onInputFormatChanged(formatHolder)
    }

    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        nIn.incrementAndGet()
        if (logIn < LOG_LIMIT) {
            logIn++
            Log.i(TAG, "IN t=${buffer.timeUs} key=${buffer.isKeyFrame} bytes=${buffer.data?.limit() ?: 0}")
        }
        super.onQueueInputBuffer(buffer)
        summary()
    }

    override fun processOutputBuffer(
        positionUs: Long, elapsedRealtimeUs: Long, codec: MediaCodecAdapter?, buffer: ByteBuffer?,
        bufferIndex: Int, bufferFlags: Int, sampleCount: Int, bufferPresentationTimeUs: Long,
        isDecodeOnlyBuffer: Boolean, isLastBuffer: Boolean, format: Format,
    ): Boolean {
        val r = super.processOutputBuffer(
            positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags, sampleCount,
            bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format,
        )
        if (r) nOut.incrementAndGet()
        if (logOut < LOG_LIMIT) {
            logOut++
            Log.i(TAG, "OUT pts=$bufferPresentationTimeUs pos=$positionUs diffMs=${(bufferPresentationTimeUs - positionUs) / 1000.0} " +
                "decodeOnly=$isDecodeOnlyBuffer last=$isLastBuffer ret=$r")
        }
        summary()
        return r
    }

    private fun act(kind: String, t: Long, counter: AtomicInteger) {
        counter.incrementAndGet()
        if (logAct < LOG_LIMIT) {
            logAct++
            Log.i(TAG, "$kind pts=$t")
        }
    }

    override fun skipOutputBuffer(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long) {
        act("SKIP", presentationTimeUs, nSkip)
        super.skipOutputBuffer(codec, index, presentationTimeUs)
    }

    override fun dropOutputBuffer(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long) {
        act("DROP", presentationTimeUs, nDrop)
        super.dropOutputBuffer(codec, index, presentationTimeUs)
    }

    override fun renderOutputBuffer(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long) {
        act("RENDER", presentationTimeUs, nRender)
        super.renderOutputBuffer(codec, index, presentationTimeUs)
    }

    override fun renderOutputBufferV21(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long, releaseTimeNs: Long) {
        act("RENDER", presentationTimeUs, nRender)
        super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs)
    }
}

internal fun diagVideoRenderer(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    selector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
    joiningMs: Long,
    enableFallback: Boolean,
    handler: Handler?,
    listener: androidx.media3.exoplayer.video.VideoRendererEventListener?,
): MediaCodecVideoRenderer {
    val builder = MediaCodecVideoRenderer.Builder(context)
        .setCodecAdapterFactory(codecAdapterFactory)
        .setMediaCodecSelector(selector)
        .setAllowedJoiningTimeMs(joiningMs)
        .setEnableDecoderFallback(enableFallback)
        .setEventHandler(handler)
        .setEventListener(listener)
        .setMaxDroppedFramesToNotify(50)
    return if (DVD_DIAG) DiagVideoRenderer(builder) else builder.build()
}

internal class DiagAnalytics : AnalyticsListener {
    private fun l(s: String) { Log.i(TAG, "AN $s") }
    override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) =
        l("droppedFrames count=$droppedFrames elapsedMs=$elapsedMs pos=${eventTime.currentPlaybackPositionMs}")
    override fun onVideoFrameProcessingOffset(eventTime: AnalyticsListener.EventTime, totalProcessingOffsetUs: Long, frameCount: Int) =
        l("frameProcessingOffset totalUs=$totalProcessingOffsetUs frames=$frameCount")
    override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) =
        l("audioUnderrun size=$bufferSize sizeMs=$bufferSizeMs sinceFeedMs=$elapsedSinceLastFeedMs")
    override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) =
        l("audioPositionAdvancing start=$playoutStartSystemTimeMs")
    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
        Log.e(TAG, "AN playerError ${error.errorCodeName}", error)
    }
    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime, oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int,
    ) = l("positionDiscontinuity reason=$reason old=${oldPosition.positionMs} new=${newPosition.positionMs}")
    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) = l("isPlaying=$isPlaying")
    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) = l("playbackState=$state")
    override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) =
        l("audioInputFormat mime=${format.sampleMimeType} ch=${format.channelCount} rate=${format.sampleRate}")
    override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) =
        l("videoDecoder=$decoderName initMs=$initializationDurationMs")
    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) =
        l("renderedFirstFrame at=$renderTimeMs")
    private fun li(i: androidx.media3.exoplayer.source.LoadEventInfo, m: androidx.media3.exoplayer.source.MediaLoadData) =
        "pos=${i.dataSpec.position} bytes=${i.bytesLoaded} loadMs=${i.loadDurationMs} track=${m.trackType}"
    override fun onLoadStarted(eventTime: AnalyticsListener.EventTime, loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData, retryCount: Int) =
        l("loadStarted ${li(loadEventInfo, mediaLoadData)} retry=$retryCount")
    override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData) =
        l("loadCompleted ${li(loadEventInfo, mediaLoadData)}")
    override fun onLoadCanceled(eventTime: AnalyticsListener.EventTime, loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData) =
        l("loadCanceled ${li(loadEventInfo, mediaLoadData)}")
    override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData, error: java.io.IOException, wasCanceled: Boolean) =
        l("loadError ${li(loadEventInfo, mediaLoadData)} canceled=$wasCanceled err=$error")
    override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: androidx.media3.common.Tracks) {
        tracks.groups.filter { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO }.forEachIndexed { gi, g ->
            val ids = (0 until g.length).joinToString(",") { g.getTrackFormat(it).id.toString() }
            l("tracksChanged audioGroup#$gi id=${g.mediaTrackGroup.id} formatIds=$ids selected=${g.isSelected}")
        }
    }
    override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) =
        l("audioDecoderInit name=$decoderName initMs=$initializationDurationMs")
    override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) = l("audioDecoderReleased name=$decoderName")
    override fun onAudioDisabled(eventTime: AnalyticsListener.EventTime, decoderCounters: androidx.media3.exoplayer.DecoderCounters) = l("audioDisabled")
    override fun onAudioEnabled(eventTime: AnalyticsListener.EventTime, decoderCounters: androidx.media3.exoplayer.DecoderCounters) = l("audioEnabled")
    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) = l("audioSinkError $audioSinkError")
    override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) =
        l("audioTrackInitialized rate=${audioTrackConfig.sampleRate} ch=${audioTrackConfig.channelConfig} bufBytes=${audioTrackConfig.bufferSize}")
    override fun onAudioTrackReleased(eventTime: AnalyticsListener.EventTime, audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) =
        l("audioTrackReleased rate=${audioTrackConfig.sampleRate} ch=${audioTrackConfig.channelConfig}")
    override fun onIsLoadingChanged(eventTime: AnalyticsListener.EventTime, isLoading: Boolean) = l("isLoading=$isLoading")
}
