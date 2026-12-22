package com.local.ktv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedPlaybackTest {
    private val hour = 3600_000L

    @Test fun `同一次开机、12 小时以内才接着放`() {
        assertTrue(SavedPlayback.fresh(3, 5 * hour, 3, 5 * hour + 1000))
        assertTrue(SavedPlayback.fresh(3, 5 * hour, 3, 17 * hour))
        assertFalse("隔了太久", SavedPlayback.fresh(3, 5 * hour, 3, 17 * hour + 1))
        assertFalse("电视重启过", SavedPlayback.fresh(3, 5 * hour, 4, 6 * hour))
        assertFalse("读不到开机次数时，开机时间倒退也说明重启过", SavedPlayback.fresh(0, 5 * hour, 0, 60_000L))
    }
}
