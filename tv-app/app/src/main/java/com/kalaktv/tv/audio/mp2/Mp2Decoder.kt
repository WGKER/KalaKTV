package com.kalaktv.tv.audio.mp2

import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Mp2DecoderException(message: String, cause: Throwable? = null) : DecoderException(message, cause)

/**
 * media3 解码器外壳：一个输入样本（TS 提取器给的是一帧 MP2，也容忍一个样本里有多帧）→ 16 位小端交错 PCM。
 * 坏帧丢弃（不报错）；解码线程由 [SimpleDecoder] 管。
 */
@UnstableApi
class Mp2Decoder : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, Mp2DecoderException>(
    unsafeArray(BUFFERS), unsafeArray(BUFFERS),
) {
    private val core = Mp2FrameDecoder()
    private var scratch = ByteArray(4096)
    private val pcm = ShortArray(Mp2FrameDecoder.SAMPLES_PER_FRAME * 2)

    /** 最近解出的格式（首个输出缓冲交给渲染器前已更新）；还没解过帧时给常见值。 */
    val channelCount: Int get() = if (core.channels > 0) core.channels else 2
    val sampleRate: Int get() = if (core.sampleRate > 0) core.sampleRate else 44100

    override fun getName(): String = "Mp2Decoder"

    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

    override fun createOutputBuffer() = SimpleDecoderOutputBuffer(this::releaseOutputBuffer)

    override fun createUnexpectedDecodeException(error: Throwable) = Mp2DecoderException("MP2 解码出现意外错误", error)

    override fun decode(inputBuffer: DecoderInputBuffer, outputBuffer: SimpleDecoderOutputBuffer, reset: Boolean): Mp2DecoderException? {
        if (reset) core.reset()
        val data = inputBuffer.data
        val n = data?.remaining() ?: 0
        if (data == null || n == 0) { outputBuffer.shouldBeSkipped = true; return null }
        if (scratch.size < n) scratch = ByteArray(n)
        data.get(scratch, 0, n)

        // 一个样本里的帧数最多 n / 最小帧长；按 n 估上限，输出按实际写入的 flip
        var out: ByteBuffer? = null
        var pos = core.findSync(scratch, 0, n)
        while (pos >= 0) {
            val size = core.frameSize(scratch, pos, n - pos)
            if (size == 0 || pos + size > n) {            // 坏帧头 / 帧被截断：从下一个字节再找同步
                pos = if (pos + 1 < n) core.findSync(scratch, pos + 1, n - pos - 1) else -1
                continue
            }
            if (core.decodeFrame(scratch, pos, pcm)) {
                val c = core.channels
                if (out == null) {
                    out = outputBuffer.init(inputBuffer.timeUs, (n / MIN_FRAME_BYTES + 1) * Mp2FrameDecoder.SAMPLES_PER_FRAME * c * 2)
                    out.order(ByteOrder.LITTLE_ENDIAN)
                }
                for (i in 0 until Mp2FrameDecoder.SAMPLES_PER_FRAME * c) out.putShort(pcm[i])
            }
            pos += size
            if (pos + 4 > n) break
            if (scratch[pos] != 0xFF.toByte()) pos = core.findSync(scratch, pos, n - pos)
        }
        if (out == null) outputBuffer.shouldBeSkipped = true else out.flip()
        return null
    }

    private companion object {
        const val BUFFERS = 4
        /** MPEG-1 Layer II 最小帧长：32 kbps @ 48 kHz = 96 字节。 */
        const val MIN_FRAME_BYTES = 96

        /** SimpleDecoder 构造时自己按 createXxxBuffer 填满数组，传进去的只要是正确类型、长度的空数组。 */
        inline fun <reified T> unsafeArray(n: Int): Array<T> {
            @Suppress("UNCHECKED_CAST")
            return arrayOfNulls<T>(n) as Array<T>
        }
    }
}
