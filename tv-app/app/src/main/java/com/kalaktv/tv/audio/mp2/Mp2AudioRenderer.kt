package com.kalaktv.tv.audio.mp2

import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer

/**
 * MP2（audio/mpeg-L2）软解兜底渲染器：系统没有 MP2 的 MediaCodec 解码器时由它接手。
 *
 * 必须和 MediaCodec 音频渲染器用**同一个** [sink]（GateRenderersFactory 里的 DefaultAudioSink + KaraokeMixAudioProcessor），
 * 这样软解出来的 PCM 同样经过原唱 / 伴唱混音链。排在 MediaCodec 渲染器之后：两者都声明“可处理”时轨道选择取靠前的，
 * 即系统有解码器就用系统的，只有系统渲染器报“不支持”时才轮到这里。
 */
@UnstableApi
class Mp2AudioRenderer(
    handler: Handler?,
    listener: AudioRendererEventListener?,
    /** 与 MediaCodec 渲染器共用的输出（测试用来验证共用）。 */
    val audioSink: AudioSink,
) : DecoderAudioRenderer<Mp2Decoder>(handler, listener, audioSink) {

    override fun getName(): String = "Mp2AudioRenderer"

    override fun supportsFormatInternal(format: Format): Int {
        if (format.sampleMimeType != MimeTypes.AUDIO_MPEG_L2) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        // 只支持 MPEG-1 的三档采样率；格式里没写（-1）就放行，真不符的帧解码时丢弃
        if (format.sampleRate != Format.NO_VALUE && format.sampleRate !in SUPPORTED_RATES) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        val channels = if (format.channelCount in 1..2) format.channelCount else 2
        val out = pcmFormat(channels, if (format.sampleRate != Format.NO_VALUE) format.sampleRate else 44100)
        if (!sinkSupportsFormat(out)) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        return RendererCapabilities.create(C.FORMAT_HANDLED)
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Mp2Decoder = Mp2Decoder()

    override fun getOutputFormat(decoder: Mp2Decoder): Format = pcmFormat(decoder.channelCount, decoder.sampleRate)

    private fun pcmFormat(channels: Int, rate: Int): Format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setChannelCount(channels)
        .setSampleRate(rate)
        .setPcmEncoding(C.ENCODING_PCM_16BIT)
        .build()

    companion object {
        val SUPPORTED_RATES = setOf(44100, 48000, 32000)
    }
}
