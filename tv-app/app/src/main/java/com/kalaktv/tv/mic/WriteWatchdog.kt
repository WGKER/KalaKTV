package com.kalaktv.tv.mic

/**
 * AAudio 写入看门狗（纯 Kotlin，不依赖 Android）。
 *
 * 背景：别的应用开始播放后，我们的 AAudio MMAP 流会停住，[AAudioOut.nativeWrite] 每次都"超时返回 0"而不报错，
 * 所以靠"写入出错"的退回逻辑永远不触发。这里按墙钟时间统计连续超时的时长：
 *  - 连续超时累计达到 [stallLimitMs] → [Action.REOPEN]（关流重开，继续用 AAudio）；
 *  - 任何一次成功写入 → 清零；
 *  - [windowMs] 内已经重开过 [maxReopens] 次还要重开 → [Action.FALLBACK]（退回 AudioTrack）。
 * 时间由调用方传入（毫秒，单调时钟），便于单测。
 */
class WriteWatchdog(
    val stallLimitMs: Long = STALL_LIMIT_MS,
    val maxReopens: Int = MAX_REOPENS,
    val windowMs: Long = REOPEN_WINDOW_MS,
) {
    companion object {
        /** 连续写入超时累计到这么久就重开流。 */
        const val STALL_LIMIT_MS = 600L
        /** 窗口内最多允许重开几次；再要重开就退回 AudioTrack。 */
        const val MAX_REOPENS = 3
        /** 统计"频繁重开"的窗口。 */
        const val REOPEN_WINDOW_MS = 10_000L
    }

    enum class Action { NONE, REOPEN, FALLBACK }

    /** 当前这一串连续超时的起点（ms），-1 = 没有在超时中。 */
    private var stallStartMs = -1L
    private val reopenTimes = ArrayDeque<Long>()
    /** 累计重开次数（诊断屏显示）。 */
    var totalReopens = 0
        private set

    /** 写入成功（写出 >0 帧）：清掉连续超时。 */
    fun onWriteOk() { stallStartMs = -1L }

    /** 当前连续超时已持续多久（ms），没在超时中为 0。 */
    fun stalledMs(nowMs: Long): Long = if (stallStartMs < 0) 0 else nowMs - stallStartMs

    /**
     * 一次写入超时返回（0 帧）。nowMs = 返回时刻，elapsedMs = 这次写调用阻塞了多久（用来还原这串超时的起点）。
     * 返回 REOPEN 或 FALLBACK 时连续超时计数已清零。
     */
    fun onTimeout(nowMs: Long, elapsedMs: Long): Action {
        if (stallStartMs < 0) stallStartMs = nowMs - maxOf(0L, elapsedMs)
        if (nowMs - stallStartMs < stallLimitMs) return Action.NONE
        stallStartMs = -1L
        while (reopenTimes.isNotEmpty() && nowMs - reopenTimes.first() > windowMs) reopenTimes.removeFirst()
        if (reopenTimes.size >= maxReopens) return Action.FALLBACK
        reopenTimes.addLast(nowMs)
        totalReopens++
        return Action.REOPEN
    }

    /** 换后端/用户重选后清掉连续超时与重开历史（累计次数保留）。 */
    fun reset() { stallStartMs = -1L; reopenTimes.clear() }
}
