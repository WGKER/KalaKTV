package com.local.ktv.player

import kotlin.math.abs

/**
 * 网盘双音轨副播放器的对齐规则，只算数，不碰播放器。
 *
 * - 静音时对到 [CLOSE_MS] 内，切换时就不用再动；连着 [MAX_TRIES] 次对不准就放宽，也隔久一点。
 * - 出声时偏差在 [AUDIBLE_MS] 内不管，超过了也至少隔 [RARE_GAP_MS] 才定位一次，定位一次就会断一下音。
 * - 上一次定位没落定之前不再定位：重新定位会把还没读完的那次作废，网络慢时永远走不起来。
 * - 差得远，或定位迟迟不落定，就重开副播放器（[Step.RESTART]），从主轨现在的缓存重新开始。
 * - 出声的副轨停住 [STUCK_MS] 不动，交回主播放器（[Step.GIVE_UP]）。
 * - 每次定位都有差不多的固定误差，下次提前补上（[Lead]）。刚打开时的那次和之后的误差不一样，分开记。
 */
internal class AlternateSync {
    enum class Step { NONE, SEEK, RESTART, GIVE_UP }

    /** [Step.SEEK] 时副播放器应该定位到的位置。 */
    var target = 0
        private set

    private class Lead(var ms: Int = 120) {
        var known = false
            private set
        /** 第一次照实补；以后每次只补一半，偶尔一次偏得多不至于带歪。 */
        fun learn(drift: Int) {
            ms = (ms - if (known) drift / 2 else drift).coerceIn(-500, 1000)
            known = true
        }
    }
    private val opening = Lead()
    private val running = Lead()
    private var lead = opening
    private var tries = 0
    private var landed = true
    private var measured = false
    private var seekAt = Long.MIN_VALUE / 2
    private var restartAt = Long.MIN_VALUE / 2
    private var landedAt = Long.MIN_VALUE / 2
    private var movedAt = -1L
    private var steppedAt = -1L
    private var lastAlternate = -1
    private var lastMain = -1

    /** 换了歌或副播放器；学到的提前量留着。 */
    fun reset() {
        tries = 0
        landed = true
        measured = false
        seekAt = Long.MIN_VALUE / 2
        landedAt = seekAt
        movedAt = -1
        steppedAt = -1
        lastAlternate = -1
        lastMain = -1
    }

    /** 用户要切过去了：之前放宽的重新对一次。 */
    fun retry() { tries = 0 }

    /** 副播放器刚打开，第一次定位。 */
    fun open(now: Long, main: Int): Int { reset(); return seek(now, main, opening) }

    private fun seek(now: Long, main: Int, by: Lead): Int {
        lead = by
        seekAt = now
        movedAt = now
        landed = false
        measured = true
        target = (main + lead.ms).coerceAtLeast(0)
        lastAlternate = -1
        return target
    }

    fun aligned(now: Long, main: Int, alternate: Int) =
        landed && now - landedAt >= SETTLE_MS && abs(alternate - main) <= SWITCH_MS

    /** 播放中定时调用。[main] 是主播放器的位置，[alternate] 是副播放器的位置。 */
    fun step(now: Long, main: Int, alternate: Int, audible: Boolean): Step {
        // 中间停过（暂停、缓冲、拖动），停着的时间不能算进“走不起来”。
        if (steppedAt >= 0 && now - steppedAt > PAUSED_MS) {
            movedAt = now
            if (!landed) seekAt = now
            lastMain = -1
        }
        steppedAt = now
        val mainMoving = lastMain >= 0 && main != lastMain
        val moving = lastAlternate >= 0 && alternate != lastAlternate
        lastMain = main
        lastAlternate = alternate
        if (moving || movedAt < 0 || !mainMoving) movedAt = now
        if (!landed) {
            // 没落定时播放器报的一直是要求的位置，开始往前走才算落定。
            if (moving) { landed = true; landedAt = now; return Step.NONE }
            if (now - seekAt < STUCK_MS) return Step.NONE
            return if (audible) Step.GIVE_UP else restart(now)
        }
        if (audible && now - movedAt >= STUCK_MS) return Step.GIVE_UP
        // 主画面自己停着缓冲时，位置对比没有意义。
        if (!mainMoving || now - landedAt < SETTLE_MS) return Step.NONE
        val drift = alternate - main
        // 只有落定后第一次量到的偏差才是定位本身的误差，后来出现的是卡顿造成的，不拿来学。
        val seekError = measured && abs(drift) <= LEARN_MS
        measured = false
        if (seekError) lead.learn(drift)
        val tolerance = if (audible) AUDIBLE_MS else if (tries >= MAX_TRIES) LOOSE_MS else CLOSE_MS
        if (abs(drift) <= tolerance) {
            if (abs(drift) <= CLOSE_MS) tries = 0
            return Step.NONE
        }
        if ((audible || tries >= MAX_TRIES) && now - seekAt < RARE_GAP_MS) return Step.NONE
        if (abs(drift) > FAR_MS) return restart(now)
        tries++
        if (!running.known) running.ms = opening.ms
        seek(now, main, running)
        return Step.SEEK
    }

    private fun restart(now: Long): Step {
        if (now - restartAt < RARE_GAP_MS) return Step.NONE
        restartAt = now
        return Step.RESTART
    }

    companion object {
        const val CLOSE_MS = 100
        const val SWITCH_MS = 150
        const val AUDIBLE_MS = 700
        const val LOOSE_MS = 1000
        const val LEARN_MS = 800
        const val MAX_TRIES = 3
        const val SETTLE_MS = 500L
        const val PAUSED_MS = 1_500L
        const val STUCK_MS = 6_000L
        /** 副播放器自己大约存着 3 秒，超出这个范围定位要到缓存外面去找。 */
        const val FAR_MS = 2_500
        const val RARE_GAP_MS = 20_000L
    }
}
