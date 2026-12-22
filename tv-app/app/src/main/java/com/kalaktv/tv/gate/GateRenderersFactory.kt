package com.kalaktv.tv.gate

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.kalaktv.tv.audio.KaraokeMixAudioProcessor
import com.kalaktv.tv.audio.mp2.Mp2AudioRenderer

/** 解码闸可切换的选项（每次换选项都重建播放器）。 */
data class GateOptions(
    /** 显式要求 AAC 解码器输出全部声道（API < 32 时 Media3 不会自己设）。 */
    val requestMultichannelOutput: Boolean = true,
    /** null = 按系统默认顺序选解码器；否则只用这个名字的解码器。 */
    val forcedAudioDecoder: String? = null,
)

/**
 * - 音频输出：DefaultAudioSink（普通媒体输出、AudioTrack），装上 [mixer]；关闭 offload / tunneling，
 *   与 M3 的 AAudio MMAP 麦克风流分开走。
 * - 音频解码器：MediaCodecAudioRenderer 子类，补设多声道输出参数。所有 API 都设（API≥32 时 Media3 自己设 99，
 *   这里覆盖成 8，同样有效）；对目标电视 API 30 是必需的，因为 Media3 在 API<32 不设。
 */
@UnstableApi
class GateRenderersFactory(
    context: Context,
    private val mixer: KaraokeMixAudioProcessor,
    private val options: GateOptions,
) : DefaultRenderersFactory(context) {

    init {
        setEnableDecoderFallback(true)
        setMediaCodecSelector(selector())
    }

    private fun selector(): MediaCodecSelector {
        val forced = options.forcedAudioDecoder ?: return MediaCodecSelector.DEFAULT
        return MediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
            val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
            if (MimeTypes.isAudio(mimeType)) all.filter { it.name == forced } else all
        }
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = DefaultAudioSink.Builder(context)
        .setAudioProcessors(arrayOf(mixer))
        .setEnableFloatOutput(false)
        .build()

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) = assembleAudioRenderers(
        context, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out,
    )

    /**
     * 音频渲染器列表（顺序有意义）：
     *  1. MediaCodec 渲染器——系统有解码器时用它；
     *  2. MP2 软解兜底（纯 Kotlin，[Mp2AudioRenderer]）——只有系统没有 MP2 解码器时才会被轨道选择选中
     *     （两者都声明可处理时取靠前的）。
     * 两个渲染器拿同一个 [audioSink]，软解的 PCM 同样过 [mixer] 的原唱 / 伴唱混音。
     * 不用 ffmpeg 扩展：见 docs 里的许可证结论（预编译 ffmpeg 包是 GPL，且不带 MP2 解码器）。
     */
    internal fun assembleAudioRenderers(
        context: Context,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler?,
        eventListener: AudioRendererEventListener?,
        out: MutableList<Renderer>,
    ) {
        out.add(
            MultichannelAacRenderer(
                context, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener,
                audioSink, options.requestMultichannelOutput,
            )
        )
        out.add(Mp2AudioRenderer(eventHandler, eventListener, audioSink))
    }

    class MultichannelAacRenderer(
        context: Context,
        selector: MediaCodecSelector,
        fallback: Boolean,
        handler: Handler?,
        listener: AudioRendererEventListener?,
        /** 本渲染器用的输出（测试用来验证与软解渲染器共用同一个）。 */
        val audioSink: AudioSink,
        private val requestMultichannel: Boolean,
    ) : MediaCodecAudioRenderer(context, selector, fallback, handler, listener, audioSink) {
        override fun getMediaFormat(
            format: Format,
            codecMimeType: String,
            codecMaxInputSize: Int,
            codecOperatingRate: Float,
        ): MediaFormat {
            val mf = super.getMediaFormat(format, codecMimeType, codecMaxInputSize, codecOperatingRate)
            if (requestMultichannel && format.channelCount > 2) {
                // 通用键（API 32 起有官方常量）与 AAC 专用键（FDK AAC 解码器在更早版本识别）都设上；
                // 解码器不认识的键会被忽略
                mf.setInteger(KEY_MAX_OUTPUT_CHANNELS, 8)
                mf.setInteger(KEY_AAC_MAX_OUTPUT_CHANNELS, 8)
            }
            return mf
        }
    }

    companion object {
        const val KEY_MAX_OUTPUT_CHANNELS = "max-output-channel-count"
        const val KEY_AAC_MAX_OUTPUT_CHANNELS = "aac-max-output-channel_count"

        /** 系统默认会给 AAC 选的解码器顺序（第一个 = 首选）。 */
        fun defaultAacDecoders(): List<MediaCodecInfo> =
            runCatching { MediaCodecUtil.getDecoderInfos(MimeTypes.AUDIO_AAC, false, false) }
                .getOrDefault(emptyList())
    }
}
