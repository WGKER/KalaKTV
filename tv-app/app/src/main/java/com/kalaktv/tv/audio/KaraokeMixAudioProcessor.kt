package com.kalaktv.tv.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Media3 音频处理器：解码后的多声道 PCM → 原/伴唱混音后的立体声。
 *
 * 因为伴奏和原唱在同一条音轨、同一个解码器里出来，逐帧在这里相加，
 * 两路天然采样级对齐；原唱音量变化走 [StereoMixCore] 的短斜坡。
 *
 * 线程：[setRouting] / [vocalLevel] 可在任意线程调用，下一个处理块就生效（都带斜坡，不依赖 seek/flush）；
 * 其余由播放线程调用。落位需要的声道数超过当前解码输出时不生效，等下次 configure 再检查。
 */
class KaraokeMixAudioProcessor(
    private val enableProbe: Boolean = false,
) : BaseAudioProcessor() {

    data class Status(
        /** 解码器输出给本处理器的格式（声道数/采样率/编码），即“解码输出格式”。 */
        val input: AudioFormat?,
        val active: Boolean,
        /** 未启用混音时的原因。 */
        val reason: String?,
    )

    @Volatile private var pendingRouting: MixRouting? = null
    @Volatile private var targetLevel: Float = 0f
    /** 当前已配置的输入声道数（0 = 未激活），供跨线程校验落位。 */
    @Volatile private var activeChannels: Int = 0
    /** configure 时校验通过的落位（flush 时 pending 失效则用它，保证激活状态下一定有 core）。 */
    @Volatile private var configuredRouting: MixRouting? = null

    @Volatile
    var status: Status = Status(null, false, "尚未配置")
        private set

    /** flush 次数（诊断用）。 */
    @Volatile var flushCount = 0
        private set

    @Volatile private var core: StereoMixCore? = null

    /** 落位不可用且输入超过 2 声道：不混音，缩混成立体声原唱（见 [FoldDown]）。 */
    @Volatile var foldingDown = false
        private set
    private var foldGains: Pair<FloatArray, FloatArray>? = null

    /** 每次 configure 加一：播放端用它判断 [status] 是不是这首歌的。 */
    @Volatile var configureSeq = 0
        private set
    private var probe: ChannelProbe? = null
    private var inScratch = FloatArray(0)
    private var outScratch = FloatArray(0)

    /** 原唱音量 0..1（isolated：叠加人声比例；original_mix：伴奏→原唱的交叉淡化位置）。 */
    var vocalLevel: Float
        get() = targetLevel
        set(value) {
            if (value.isNaN()) return                 // NaN 会让增益永久变 NaN（静音），直接忽略
            val v = value.coerceIn(0f, 1f)
            targetLevel = v
            core?.targetLevel = v
        }

    /** 请求的落位。 */
    val requestedRouting: MixRouting? get() = pendingRouting

    /** 音频线程上实际生效的落位（诊断显示用，非严格同步读）。 */
    val activeRouting: MixRouting? get() = core?.activeRouting

    fun setRouting(r: MixRouting?) {
        pendingRouting = r
        val c = core
        if (c != null && r != null && r.checkAgainst(activeChannels) == null) c.targetRouting = r
    }

    val probeResult: ProbeResult? get() = probe?.latest

    /** 读取并清零限幅器最大压缩量（线性增益最小值）。 */
    fun takeMinLimiterGain(): Float {
        val c = core ?: return 1f
        val g = c.minLimiterGainSinceRead
        c.minLimiterGainSinceRead = 1f
        return g
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        val r = pendingRouting
        val problem = if (r == null) "未设置声道落位" else r.checkAgainst(inputAudioFormat.channelCount)
        if (problem != null) {
            // 混音不生效。立体声及以下直通；多声道缩混成立体声原唱（直通多声道在有的机器上建不出 AudioTrack）。
            // 解码闸页面和播放页都会把这当作“混音未生效”显示出来。
            status = Status(inputAudioFormat, false, problem)
            foldingDown = inputAudioFormat.channelCount > 2
            configureSeq++                  // status 写完再加：播放端看到 seq 变了时读到的一定是这首的 status
            return if (foldingDown) AudioFormat(inputAudioFormat.sampleRate, 2, enc) else AudioFormat.NOT_SET
        }
        foldingDown = false
        status = Status(inputAudioFormat, true, null)
        configureSeq++
        configuredRouting = r
        return AudioFormat(inputAudioFormat.sampleRate, 2, enc)
    }

    override fun onFlush() {
        // 新的输入/输出格式在 flush 时才生效（BaseAudioProcessor 约定）
        flushCount++
        val fmt = inputAudioFormat
        if (fmt == AudioFormat.NOT_SET || outputAudioFormat == AudioFormat.NOT_SET) {
            core = null
            activeChannels = 0
            return
        }
        // 先让跨线程的 setRouting 看到“未激活”，避免它拿旧声道数校验后写进旧 core
        activeChannels = 0
        if (foldingDown) {
            core = null
            foldGains = FoldDown.gains(fmt.channelCount)
            return
        }
        val r = pendingRouting?.takeIf { it.checkAgainst(fmt.channelCount) == null }
            ?: configuredRouting?.takeIf { it.checkAgainst(fmt.channelCount) == null }
        if (r == null) {
            core = null
            status = Status(fmt, false, "flush 时没有可用落位")
            return
        }
        // 每次 flush 新建 core：声道数可能变了，不复用带旧落位的实例
        val c = StereoMixCore(fmt.sampleRate, r)
        c.targetLevel = targetLevel
        c.snapToTarget()
        core = c
        activeChannels = fmt.channelCount
        // 补上 flush 期间到达的 setRouting
        pendingRouting?.let { p -> if (p != r && p.checkAgainst(fmt.channelCount) == null) c.targetRouting = p }
        probe = if (enableProbe) ChannelProbe(fmt.sampleRate, fmt.channelCount) else null
    }

    override fun onReset() {
        core = null
        activeChannels = 0
        foldingDown = false
        foldGains = null
        configuredRouting = null
        probe = null
        inScratch = FloatArray(0)
        outScratch = FloatArray(0)
        status = Status(null, false, "已重置")
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val fmt = inputAudioFormat
        val c = core
        val fold = if (c == null && foldingDown) foldGains else null
        if (c == null && fold == null) {
            // 理论上 isActive=false 时不会走到这里；防御：输出等长静音，不吞时长
            val n = inputBuffer.remaining() / fmt.bytesPerFrame
            inputBuffer.position(inputBuffer.position() + n * fmt.bytesPerFrame)
            val out = replaceOutputBuffer(n * 2 * (fmt.bytesPerFrame / fmt.channelCount))
            while (out.hasRemaining()) out.put(0)
            out.flip()
            return
        }
        val ch = fmt.channelCount
        val isFloat = fmt.encoding == C.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val frames = inputBuffer.remaining() / (ch * bytesPerSample)
        if (frames == 0) return

        val inSamples = frames * ch
        if (inScratch.size < inSamples) inScratch = FloatArray(inSamples)
        if (outScratch.size < frames * 2) outScratch = FloatArray(frames * 2)

        val src = inputBuffer.slice().order(ByteOrder.nativeOrder())
        if (isFloat) {
            for (i in 0 until inSamples) inScratch[i] = src.getFloat(i * 4)
        } else {
            for (i in 0 until inSamples) inScratch[i] = src.getShort(i * 2) / 32768f        // 与输出同一刻度，往返逐位一致
        }
        inputBuffer.position(inputBuffer.position() + inSamples * bytesPerSample)

        probe?.feed(inScratch, frames)
        if (c != null) c.process(inScratch, frames, ch, outScratch)
        else FoldDown.process(inScratch, frames, ch, outScratch, fold!!)

        val out = replaceOutputBuffer(frames * 2 * bytesPerSample)
        if (isFloat) {
            for (i in 0 until frames * 2) out.putFloat(outScratch[i])
        } else {
            for (i in 0 until frames * 2) out.putShort(floatToPcm16(outScratch[i]))
        }
        out.flip()
    }

    companion object {
        fun floatToPcm16(x: Float): Short {
            val v = Math.round(x * 32768f)
            return v.coerceIn(-32768, 32767).toShort()
        }
    }
}
