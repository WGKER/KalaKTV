package com.local.ktv

import com.local.ktv.player.AlternateSync
import com.local.ktv.player.AlternateSync.Step
import org.junit.Assert.*
import org.junit.Test

/** 用假时钟走一遍：主播放器匀速往前，副播放器按 [Alternate] 的规则落定。 */
class AlternateSyncTest {
    private class Rig(val landMs: Long, var alternate: Int = 0) {
        val sync = AlternateSync()
        var now = 10_000L
        var main = 5_000
        var seeks = 0
        var restarts = 0
        var gaveUp = false
        var landAt = -1L
        var stuck = false

        fun run(ms: Long, audible: Boolean = false, mainStops: Boolean = false) {
            val end = now + ms
            while (now < end && !gaveUp) {
                now += 100
                if (!mainStops) main += 100
                if (!stuck && now >= landAt) alternate += 100
                when (sync.step(now, main, alternate, audible)) {
                    Step.SEEK -> { seeks++; alternate = sync.target; landAt = now + landMs }
                    Step.RESTART -> { restarts++; alternate = sync.open(now, main); landAt = now + landMs }
                    Step.GIVE_UP -> gaveUp = true
                    Step.NONE -> Unit
                }
            }
        }
        val drift get() = alternate - main
    }

    @Test fun mutedAlternateConvergesOnceLeadIsKnown() {
        val r = Rig(landMs = 400, alternate = 4_600)
        r.run(10_000)
        assertTrue("drift=${r.drift}", kotlin.math.abs(r.drift) <= AlternateSync.CLOSE_MS)
        assertTrue("seeks=${r.seeks}", r.seeks <= 2)
        assertTrue(r.sync.aligned(r.now, r.main, r.alternate))
        val before = r.seeks
        r.run(180_000)
        assertEquals("对齐后三分钟里不再定位", before, r.seeks)
    }

    @Test fun slowSeekIsNotInterrupted() {
        // 旧规则每 3.5 秒重新定位一次，要 5 秒才落定的定位永远完不成。
        val r = Rig(landMs = 5_000, alternate = 4_000)
        r.run(5_400)
        assertEquals(1, r.seeks)
        r.run(180_000)
        assertTrue("总次数有上限 seeks=${r.seeks} restarts=${r.restarts}", r.seeks <= 4 && r.restarts <= 10)
    }

    @Test fun farDriftReopensInsteadOfSearchingTheFile() {
        val r = Rig(landMs = 400, alternate = 1_000)
        r.run(10_000)
        assertEquals(1, r.restarts)
        assertTrue("seeks=${r.seeks}", r.seeks <= 1)
        assertTrue("drift=${r.drift}", kotlin.math.abs(r.drift) <= AlternateSync.CLOSE_MS)
    }

    @Test fun audibleTrackIgnoresSmallDriftAndSeeksRarely() {
        val r = Rig(landMs = 300, alternate = 4_400)
        r.run(180_000, audible = true)
        assertEquals("600ms 的偏差不值得断一下音", 0, r.seeks)
        val far = Rig(landMs = 300, alternate = 3_800)
        far.run(180_000, audible = true)
        assertEquals(1, far.seeks)
    }

    @Test fun audibleTrackThatStopsHandsBackToMain() {
        val r = Rig(landMs = 0, alternate = 5_000)
        r.run(3_000, audible = true)
        r.stuck = true
        r.run(5_000, audible = true)
        assertFalse(r.gaveUp)
        r.run(3_000, audible = true)
        assertTrue(r.gaveUp)
    }

    @Test fun pauseAndMainBufferingAreNotCountedAsStuck() {
        val r = Rig(landMs = 0, alternate = 5_000)
        r.run(2_000, audible = true)
        r.now += 60_000 // 暂停一分钟，期间不调用
        r.run(3_000, audible = true)
        r.stuck = true
        r.run(30_000, audible = true, mainStops = true)
        assertFalse(r.gaveUp)
        assertEquals(0, r.seeks)
    }
}
