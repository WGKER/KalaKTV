package com.kalaktv.tv.mic

import org.json.JSONObject

/** `ctl` 通道上手机发来的消息（协议 3.1）。解析不了 / 取值不合法的一律返回 null = 忽略。 */
sealed class CtlMsg {
    /** [v] 缺失或不是整数时为 -1（必然不在支持范围内）。 */
    data class Hello(val v: Int, val kind: String, val name: String, val frames: Int?) : CtlMsg()
    data class SetBuffer(val ms: Int) : CtlMsg()
    data class Volume(val percent: Int) : CtlMsg()
    data class Mute(val on: Boolean) : CtlMsg()
    data class Interrupted(val on: Boolean) : CtlMsg()
}

/** `ctl` 消息的解析、校验与构造（协议第 3 节）。纯 Kotlin + org.json，可单测。 */
object CtlProtocol {
    const val VERSION = 1
    const val MIN_VERSION = 1
    const val MAX_VERSION = 1
    const val MAX_NAME = 40
    /** ctl 文本长度上限；超过的不进 JSON 解析。 */
    const val MAX_CTL_CHARS = 4096

    fun versionSupported(v: Int) = v in MIN_VERSION..MAX_VERSION

    /** buffer_ms 合法值：0（自动）或 20–120 步进 10。 */
    fun validBufferMs(ms: Int) = ms == 0 || (ms in 20..120 && ms % 10 == 0)

    fun parse(text: String): CtlMsg? {
        if (text.length > MAX_CTL_CHARS) return null
        // 深层嵌套会让递归解析抛 StackOverflowError（Error，不是 Exception）：一并吞掉，当作垃圾消息忽略
        val o = try { JSONObject(text) } catch (_: Throwable) { return null }
        return when (o.opt("t") as? String) {
            "hello" -> {
                val v = intOf(o.opt("v")) ?: -1
                val kind = (o.opt("kind") as? String)?.takeIf { it == "android" || it == "web" } ?: "unknown"
                val name = cleanName(o.opt("name") as? String)
                val frames = intOf(o.opt("frames"))?.takeIf { it in PcmPacket.MIN_FRAMES..PcmPacket.MAX_FRAMES }
                CtlMsg.Hello(v, kind, name, frames)
            }
            "set" -> intOf(o.opt("buffer_ms"))?.takeIf { validBufferMs(it) }?.let { CtlMsg.SetBuffer(it) }
            // 只接受本通道自己的音量。拒绝携带目标 ID 或静音开关的复合命令。
            "volume" -> intOf(o.opt("volume_pct"))
                ?.takeIf { o.length() == 2 && it in 0..MicMixer.MAX_LEVEL && it % 5 == 0 }
                ?.let { CtlMsg.Volume(it) }
            "mute" -> (o.opt("on") as? Boolean)?.let { CtlMsg.Mute(it) }
            "interrupted" -> (o.opt("on") as? Boolean)?.let { CtlMsg.Interrupted(it) }
            else -> null
        }
    }

    /** 只接受整数值的数字（30 或 30.0），30.5、字符串、布尔都不算。 */
    private fun intOf(x: Any?): Int? {
        val d = (x as? Number)?.toDouble() ?: return null
        if (d.isNaN() || d.isInfinite() || d != Math.floor(d) || d < Int.MIN_VALUE || d > Int.MAX_VALUE) return null
        return d.toInt()
    }

    fun cleanName(s: String?): String =
        (s ?: "").filter { !it.isISOControl() }.trim().take(MAX_NAME)

    /** 电视 → 手机的 hello。版本不匹配时带 `"error":"version"`，发完后调用方关连接。 */
    fun helloReply(error: String? = null): JSONObject {
        val o = JSONObject().put("t", "hello").put("v", VERSION).put("min", MIN_VERSION).put("max", MAX_VERSION)
        if (error != null) o.put("error", error)
        return o
    }
}

/** 一条 `stats` 的内容（协议 3.2）。 */
data class MicStats(
    val state: String,
    val out: String,
    val bufferMs: Int,
    val targetMs: Int,
    val delayMs: Int,
    val underruns: Int,
    val lost: Long,
    val dropped: Long,
    val level: Double,
    val reopens: Int,
    val mics: Int,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("t", "stats")
        .put("state", state)
        .put("out", out)
        .put("buffer_ms", bufferMs)
        .put("target_ms", targetMs)
        .put("delay_ms", delayMs)
        .put("underruns", underruns)
        .put("lost", lost)
        .put("dropped", dropped)
        .put("level", Math.round(level.coerceIn(0.0, 1.0) * 100) / 100.0)
        .put("reopens", reopens)
        .put("mics", mics)
}

/** `stats.state` 的取值与判定（协议 3.2）。 */
object MicStates {
    const val LIVE = "live"
    const val SILENT = "silent"
    const val MUTED = "muted"
    const val INTERRUPTED = "interrupted"
    const val BAD_RATE = "bad_rate"
    /** 这么久内收到过 pcm 包就算 live。 */
    const val LIVE_WINDOW_NS = 2_000_000_000L

    /**
     * 手机自己说的状态优先（打断 > 静音）；其次看最近 2 秒有没有收到过包：
     * 最近那个包采样率不对 → bad_rate，对 → live；没有 → silent。
     * [lastRxNs] < 0 表示还没收到过。
     */
    fun of(nowNs: Long, lastRxNs: Long, lastRxBadRate: Boolean, muted: Boolean, interrupted: Boolean): String = when {
        interrupted -> INTERRUPTED
        muted -> MUTED
        lastRxNs < 0 || nowNs - lastRxNs > LIVE_WINDOW_NS -> SILENT
        lastRxBadRate -> BAD_RATE
        else -> LIVE
    }
}
