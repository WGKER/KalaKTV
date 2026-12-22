package com.kalaktv.tv.mic

/**
 * 输出流的开关状态机（协议 5）：第一支麦连上时打开，最后一支离开 [closeDelayMs] 之后关闭；
 * 延迟期间有麦回来就取消关闭。纯 Kotlin，时间由调用方传入（毫秒，单调时钟）。
 */
class OutputGate(val closeDelayMs: Long = CLOSE_DELAY_MS) {
    companion object { const val CLOSE_DELAY_MS = 30_000L }

    private var open = false
    private var emptySinceMs = -1L

    /** 输出线程每轮调用：[micCount] = 当前 ctl 已打开的麦数。返回流现在应不应该开着。 */
    fun update(micCount: Int, nowMs: Long): Boolean {
        if (micCount > 0) { open = true; emptySinceMs = -1L; return true }
        if (!open) return false
        if (emptySinceMs < 0) emptySinceMs = nowMs
        if (nowMs - emptySinceMs >= closeDelayMs) { open = false; emptySinceMs = -1L }
        return open
    }

    val isOpen: Boolean get() = open
}

/** `stats.out` 的取值（协议 3.2）与判定。 */
enum class OutBackend { NONE, AAUDIO, TRACK }

object OutNames {
    const val MMAP = "aaudio_mmap"
    const val LEGACY = "aaudio_legacy"
    const val TRACK = "track"
    const val NONE = "none"

    /** [mmap]：AAudio 的 isMMapUsed（1 是、0 否、-1 取不到）。取不到按没进 MMAP 报，宁可保守。 */
    fun of(b: OutBackend, mmap: Int): String = when (b) {
        OutBackend.NONE -> NONE
        OutBackend.TRACK -> TRACK
        OutBackend.AAUDIO -> if (mmap == 1) MMAP else LEGACY
    }
}

/**
 * 输出后端的选择策略（补 M0“已知未修”第 1 条）：AAudio 打不开 / 写入出错 / 看门狗判定反复卡住时退回 AudioTrack，
 * 但不再“永久退回”——隔一段时间再试 AAudio；连续失败退避加倍（[initialRetryMs] → [maxRetryMs]），
 * AAudio 稳定跑满 [stableMs] 后退避归零。纯 Kotlin，时间由调用方传入。
 */
class BackendPolicy(
    private val initialRetryMs: Long = 30_000L,
    private val maxRetryMs: Long = 300_000L,
    private val stableMs: Long = 60_000L,
) {
    private var retryAtMs = 0L
    private var nextRetryMs = initialRetryMs
    private var aaudioSinceMs = -1L

    /** 现在该不该用 AAudio。 */
    fun wantAAudio(nowMs: Long): Boolean = nowMs >= retryAtMs

    /** AAudio 已成功打开并开始写。 */
    fun onAAudioStarted(nowMs: Long) { aaudioSinceMs = nowMs }

    /** AAudio 运行中每轮调用：稳定跑满一段时间就清掉退避。 */
    fun onAAudioRunning(nowMs: Long) {
        if (aaudioSinceMs >= 0 && nowMs - aaudioSinceMs >= stableMs) { nextRetryMs = initialRetryMs; aaudioSinceMs = -1L }
    }

    /** AAudio 打不开 / 写入出错 / 看门狗放弃：退回 AudioTrack，[retryDelayMs] 之后再试。 */
    fun onAAudioFailed(nowMs: Long) {
        aaudioSinceMs = -1L
        retryAtMs = nowMs + nextRetryMs
        nextRetryMs = minOf(maxRetryMs, nextRetryMs * 2)
    }

    val retryDelayMs: Long get() = nextRetryMs
}

/** 底栏 / 状态栏的麦克风计数文案（协议 4“连上了的定义”）。 */
object MicStatusText {
    /** ctl 已打开的连接数、其中 live 的数。 */
    data class Status(val connected: Int = 0, val live: Int = 0) {
        val noSound: Boolean get() = connected > 0 && live == 0
    }

    /** 播放页底栏：“麦克风 未连接” / “麦克风 N” / “麦克风 N（没有声音）”。 */
    fun footer(s: Status): String = when {
        s.connected <= 0 -> "麦克风 未连接"
        s.noSound -> "麦克风 ${s.connected}（没有声音）"
        else -> "麦克风 ${s.connected}"
    }

    /** 状态栏：“已连接 · 麦克风 N 支[（没有声音）]”；没有麦时返回 null（只显示“已连接”）。 */
    fun statusBar(s: Status): String? = when {
        s.connected <= 0 -> null
        s.noSound -> "已连接 · 麦克风 ${s.connected} 支（没有声音）"
        else -> "已连接 · 麦克风 ${s.connected} 支"
    }
}
