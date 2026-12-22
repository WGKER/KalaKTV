package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WriteWatchdogTest {
    private val NONE = WriteWatchdog.Action.NONE
    private val REOPEN = WriteWatchdog.Action.REOPEN
    private val FALLBACK = WriteWatchdog.Action.FALLBACK

    @Test fun 连续超时累计到600ms才触发重开() {
        val w = WriteWatchdog()
        // 每次阻塞 200 ms 超时：200、400 不触发，600 触发
        assertEquals(NONE, w.onTimeout(200, 200))
        assertEquals(NONE, w.onTimeout(400, 200))
        assertEquals(REOPEN, w.onTimeout(600, 200))
        assertEquals(1, w.totalReopens)
    }

    @Test fun 一次成功写入清零() {
        val w = WriteWatchdog()
        assertEquals(NONE, w.onTimeout(200, 200))
        assertEquals(NONE, w.onTimeout(400, 200))
        w.onWriteOk()
        assertEquals(0L, w.stalledMs(400))
        // 清零后重新从头算：再来两次超时仍不触发
        assertEquals(NONE, w.onTimeout(600, 200))
        assertEquals(NONE, w.onTimeout(800, 200))
        assertEquals(REOPEN, w.onTimeout(1000, 200))
    }

    @Test fun 触发后计数清零需再累计一轮() {
        val w = WriteWatchdog()
        w.onTimeout(200, 200); w.onTimeout(400, 200)
        assertEquals(REOPEN, w.onTimeout(600, 200))
        assertEquals(NONE, w.onTimeout(800, 200))
        assertEquals(NONE, w.onTimeout(1000, 200))
        assertEquals(REOPEN, w.onTimeout(1200, 200))
    }

    @Test fun 写调用立即返回0时按墙钟累计() {
        val w = WriteWatchdog()
        var t = 0L
        var act = NONE
        while (act == NONE && t < 5000) { t += 5; act = w.onTimeout(t, 0) }
        // 起点是第一次超时返回的时刻（5 ms），到 605 ms 才满 600
        assertEquals(REOPEN, act)
        assertEquals(605L, t)
    }

    @Test fun 十秒内重开超过3次退回AudioTrack() {
        val w = WriteWatchdog()
        var t = 0L
        fun stall(): WriteWatchdog.Action {
            var a = NONE
            repeat(3) { t += 200; a = w.onTimeout(t, 200) }
            return a
        }
        assertEquals(REOPEN, stall()) // t=600
        assertEquals(REOPEN, stall()) // t=1200
        assertEquals(REOPEN, stall()) // t=1800
        assertEquals(FALLBACK, stall()) // 第 4 次：10 s 内已重开 3 次
        assertEquals(3, w.totalReopens)
    }

    @Test fun 间隔超过窗口的重开不累计() {
        val w = WriteWatchdog()
        var t = 0L
        repeat(10) {
            var a = NONE
            repeat(3) { t += 200; a = w.onTimeout(t, 200) }
            assertEquals(REOPEN, a)
            t += 11_000 // 隔很久才再卡一次
        }
        assertEquals(10, w.totalReopens)
    }

    @Test fun reset后重开历史清空() {
        val w = WriteWatchdog()
        var t = 0L
        repeat(3) { repeat(3) { t += 200; w.onTimeout(t, 200) } }
        w.reset()
        var a = NONE
        repeat(3) { t += 200; a = w.onTimeout(t, 200) }
        assertEquals(REOPEN, a)
        assertTrue(w.totalReopens == 4)
    }
}

class MicMixerResetAllTest {
    @Test fun resetAll丢掉各路积压但保留来源与计数() {
        val m = MicMixer()
        val pkt = ShortArray(480) { 1000 }
        for (id in listOf("aaaa", "bbbb")) for (s in 0 until 20L) m.onPacket(id, s, 48000, pkt, 480, s * 10_000_000L)
        assertTrue(m.snapshot().all { it.bufferedMs > 50 })
        m.resetAll()
        val st = m.snapshot()
        assertEquals(2, st.size)
        assertTrue(st.all { it.bufferedMs == 0.0 })
        assertTrue(st.all { it.packets == 20L })
        // 重置后新包能继续收（序号可从任意值开始）
        assertTrue(m.onPacket("aaaa", 21, 48000, pkt, 480, 300_000_000L))
    }
}
