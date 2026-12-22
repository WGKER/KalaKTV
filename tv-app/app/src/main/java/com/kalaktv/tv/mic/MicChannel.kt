package com.kalaktv.tv.mic

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 处理一条 `ctl` 消息后调用方要做的事。 */
sealed class CtlAction {
    data class Send(val json: org.json.JSONObject) : CtlAction()
    data class SetVolume(val percent: Int) : CtlAction()
    /** 发完上一条之后关掉这支麦的连接（版本不匹配）。 */
    object CloseAfterSend : CtlAction()
}

/**
 * 一部手机的状态与协议逻辑（纯 Kotlin，不碰 WebRTC / 线程）：
 * `pcm` 包的校验与送进混音器、`ctl` 消息的处理、每秒一条的 stats。
 * [onPcm] 在 DataChannel 的网络线程调用，[handleCtl] / [stats] 在引擎线程调用，可变状态都是 volatile / 原子量。
 */
class MicChannel(
    val id: String,
    private val mixer: MicMixer,
    private val prefs: BufferPrefs,
    @Volatile var name: String = "",
) {
    @Volatile var kind = "unknown"; private set
    @Volatile var frames = 0; private set
    @Volatile var helloSeen = false; private set
    /** ctl 通道已打开（“连上了”：电视底栏 / 状态栏按它计数）。 */
    @Volatile var ctlOpen = false
    @Volatile var muted = false; private set
    @Volatile var interrupted = false; private set
    @Volatile private var lastRxNs = -1L
    @Volatile private var lastRxBad = false
    private val dropped = AtomicLong()
    private val peak = AtomicInteger()
    // 电平表和 1 Hz stats 各自读后清零，互不抢占峰值。
    private val meter = AtomicInteger()
    fun readMeter(nowNs: Long): Int {
        val value = meter.getAndSet(0)
        return if (state(nowNs) == MicStates.LIVE && nowNs - lastRxNs < 250_000_000L) value else 0
    }
    /** ctl 限流（单条 ≤4 KB、每秒 ≤20 条）。 */
    val ctlGuard = CtlGuard()
    private val hdr = PcmPacket.Header()
    private val scratch = ShortArray(PcmPacket.MAX_FRAMES)

    /** 当前档位（0 = 自动）。以保存的为准，和 stats.buffer_ms 一致。 */
    val bufferMs: Int get() = prefs.peek(id)

    fun state(nowNs: Long): String = MicStates.of(nowNs, lastRxNs, lastRxBad, muted, interrupted)

    /** 网络线程：收到一条 `pcm` 消息。 */
    fun onPcm(buf: ByteBuffer, nowNs: Long) {
        when (PcmPacket.parse(buf, scratch, hdr)) {
            PcmPacket.Result.BAD_FORMAT -> dropped.incrementAndGet()
            PcmPacket.Result.BAD_RATE -> { dropped.incrementAndGet(); lastRxBad = true; lastRxNs = nowNs }
            PcmPacket.Result.OK -> {
                lastRxBad = false
                lastRxNs = nowNs
                val n = hdr.frames
                val p = PcmPacket.peak(scratch, n)
                if (p > meter.get()) meter.set(p)
                if (p > peak.get()) peak.set(p)          // 只有这一个线程写；stats 线程读后清零，偶尔漏一次峰值无所谓
                mixer.onPacket(id, hdr.seq, PcmPacket.RATE, scratch, n, nowNs)
            }
        }
    }

    /** 引擎线程：处理手机发来的一条 `ctl` 文本，返回要回的消息 / 动作。 */
    fun handleCtl(text: String): List<CtlAction> {
        when (val m = CtlProtocol.parse(text) ?: return emptyList()) {
            is CtlMsg.Hello -> {
                if (!CtlProtocol.versionSupported(m.v)) {
                    return listOf(CtlAction.Send(CtlProtocol.helloReply("version")), CtlAction.CloseAfterSend)
                }
                helloSeen = true
                kind = m.kind
                if (m.name.isNotEmpty()) name = m.name
                m.frames?.let { frames = it }
                return listOf(CtlAction.Send(CtlProtocol.helloReply()))
            }
            is CtlMsg.Volume -> if (helloSeen && kind == "android") return listOf(CtlAction.SetVolume(m.percent))
            is CtlMsg.SetBuffer -> if (prefs.set(id, m.ms)) mixer.setManualTarget(id, m.ms)
            is CtlMsg.Mute -> { if (muted != m.on) { muted = m.on; mixer.resetSource(id) } }
            is CtlMsg.Interrupted -> { if (interrupted != m.on) { interrupted = m.on; mixer.resetSource(id) } }
        }
        return emptyList()
    }

    /** 界面 / 设置页给这支麦设档位。值不合法返回 false。 */
    fun setBufferMs(ms: Int): Boolean {
        if (!prefs.set(id, ms)) return false
        mixer.setManualTarget(id, ms)
        return true
    }

    /**
     * 引擎线程每秒一次：取出这一秒的 stats。峰值读后清零，所以 level = 最近 1 秒峰值。
     * [out] / [reopens] / [mics] 来自输出与引擎。
     */
    fun stats(nowNs: Long, out: String, reopens: Int, mics: Int): MicStats {
        val s = mixer.statsOf(id)
        val level = peak.getAndSet(0) / 32768.0
        return MicStats(
            state = state(nowNs),
            out = out,
            bufferMs = bufferMs,
            targetMs = s?.effectiveTargetMs?.let { Math.round(it).toInt() } ?: 0,
            delayMs = s?.smoothedMs?.let { Math.round(it).toInt() } ?: 0,
            underruns = s?.underruns ?: 0,
            lost = (s?.lost ?: 0L).coerceAtLeast(0L),
            dropped = dropped.get(),
            level = level,
            reopens = reopens,
            mics = mics,
        )
    }

    val droppedCount: Long get() = dropped.get()
}
