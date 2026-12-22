package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 输出流开关状态机、后端退避策略、`out` 取值、底栏文案。 */
class OutputTest {
    // ------------------------------------------------------------ OutputGate

    @Test fun gate_stays_closed_until_first_mic() {
        val g = OutputGate()
        assertFalse(g.update(0, 0)); assertFalse(g.update(0, 100_000)); assertFalse(g.isOpen)
        assertTrue(g.update(1, 100_001)); assertTrue(g.isOpen)
    }

    @Test fun gate_closes_30_seconds_after_the_last_mic_leaves() {
        val g = OutputGate()
        assertTrue(g.update(2, 0))
        assertTrue(g.update(1, 1_000))
        assertTrue("最后一支离开的那一刻不关", g.update(0, 10_000))
        assertTrue(g.update(0, 10_000 + 29_999))
        assertFalse("满 30 s 关", g.update(0, 10_000 + 30_000))
        assertFalse(g.update(0, 10_000 + 60_000))
        assertFalse(g.isOpen)
    }

    @Test fun gate_cancels_the_close_when_a_mic_comes_back() {
        val g = OutputGate()
        g.update(1, 0); g.update(0, 1_000)
        assertTrue(g.update(0, 20_000))
        assertTrue(g.update(1, 25_000))           // 回来了
        // 倒计时重新开始：从 25 s 再次离开起算
        assertTrue(g.update(0, 26_000))
        assertTrue(g.update(0, 26_000 + 29_000))
        assertFalse(g.update(0, 26_000 + 30_000))
    }

    @Test fun gate_reopens_immediately_for_a_new_mic_after_closing() {
        val g = OutputGate()
        g.update(1, 0); g.update(0, 1); g.update(0, 40_000)
        assertFalse(g.isOpen)
        assertTrue(g.update(1, 41_000))
    }

    @Test fun gate_custom_delay() {
        val g = OutputGate(closeDelayMs = 100)
        g.update(1, 0); g.update(0, 10)
        assertTrue(g.update(0, 109)); assertFalse(g.update(0, 110))
    }

    // ------------------------------------------------------------ out 取值

    @Test fun out_names_cover_all_four_values() {
        assertEquals("none", OutNames.of(OutBackend.NONE, 1))
        assertEquals("track", OutNames.of(OutBackend.TRACK, 1))
        assertEquals("aaudio_mmap", OutNames.of(OutBackend.AAUDIO, 1))
        assertEquals("aaudio_legacy", OutNames.of(OutBackend.AAUDIO, 0))
        assertEquals("取不到 MMAP 标志按 legacy 报", "aaudio_legacy", OutNames.of(OutBackend.AAUDIO, -1))
    }

    // ------------------------------------------------------------ BackendPolicy

    @Test fun policy_uses_aaudio_at_first() {
        assertTrue(BackendPolicy().wantAAudio(0))
        assertTrue(BackendPolicy().wantAAudio(1_000_000))
    }

    @Test fun policy_retries_aaudio_after_a_failure_with_doubling_backoff() {
        val p = BackendPolicy(initialRetryMs = 30_000, maxRetryMs = 120_000, stableMs = 60_000)
        p.onAAudioFailed(10_000)
        assertFalse(p.wantAAudio(10_000)); assertFalse(p.wantAAudio(39_999)); assertTrue(p.wantAAudio(40_000))
        p.onAAudioFailed(40_000)                       // 再失败：等 60 s
        assertFalse(p.wantAAudio(99_999)); assertTrue(p.wantAAudio(100_000))
        p.onAAudioFailed(100_000)                      // 120 s 封顶
        assertFalse(p.wantAAudio(219_999)); assertTrue(p.wantAAudio(220_000))
        p.onAAudioFailed(220_000)
        assertFalse("封顶，不再翻倍", p.wantAAudio(339_999)); assertTrue(p.wantAAudio(340_000))
    }

    @Test fun policy_resets_backoff_after_a_stable_run() {
        val p = BackendPolicy(initialRetryMs = 30_000, maxRetryMs = 300_000, stableMs = 60_000)
        p.onAAudioFailed(0); p.onAAudioFailed(30_000)          // 退避升到 120 s
        assertEquals(120_000, p.retryDelayMs)
        p.onAAudioStarted(90_000)
        p.onAAudioRunning(149_000)
        assertEquals("还没稳定", 120_000, p.retryDelayMs)
        p.onAAudioRunning(150_000)
        assertEquals(30_000, p.retryDelayMs)
        p.onAAudioFailed(200_000)
        assertTrue(p.wantAAudio(230_000))
    }

    @Test fun policy_failure_during_the_first_seconds_does_not_count_as_stable() {
        val p = BackendPolicy(initialRetryMs = 10, maxRetryMs = 1000, stableMs = 100)
        p.onAAudioStarted(0); p.onAAudioRunning(50); p.onAAudioFailed(60)
        p.onAAudioRunning(500)                          // 失败后没重新 started，不能清退避
        assertEquals(20, p.retryDelayMs)
    }

    // ------------------------------------------------------------ 文案

    @Test fun footer_text_follows_ctl_open_count_and_live() {
        assertEquals("麦克风 未连接", MicStatusText.footer(MicStatusText.Status(0, 0)))
        assertEquals("麦克风 2", MicStatusText.footer(MicStatusText.Status(2, 1)))
        assertEquals("麦克风 1", MicStatusText.footer(MicStatusText.Status(1, 1)))
        assertEquals("麦克风 2（没有声音）", MicStatusText.footer(MicStatusText.Status(2, 0)))
    }

    @Test fun status_bar_text() {
        assertEquals(null, MicStatusText.statusBar(MicStatusText.Status(0, 0)))
        assertEquals("已连接 · 麦克风 3 支", MicStatusText.statusBar(MicStatusText.Status(3, 2)))
        assertEquals("已连接 · 麦克风 1 支（没有声音）", MicStatusText.statusBar(MicStatusText.Status(1, 0)))
    }

    // ------------------------------------------------------------ 信令辅助

    @Test fun backoff_doubles_to_cap_and_resets() {
        val b = Backoff()
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 8000L, 10_000L, 10_000L), List(7) { b.next() })
        b.reset(); assertEquals(500L, b.next())
    }

    @Test fun signal_url() {
        assertEquals("ws://192.168.1.2:8000/ws/signal?room=default&role=tv&id=tv_abc", SignalClient.urlFor("http://192.168.1.2:8000", "tv_abc"))
        assertEquals("wss://ktv.example.com/ws/signal?room=default&role=tv&id=tv_abc", SignalClient.urlFor("https://ktv.example.com/", "tv_abc"))
    }

    /** 模拟器实测：arm64 上句柄是带标记位的指针（如 0xb400007a…），按有符号数是负的，曾被 h <= 0 误判为打开失败。 */
    @Test fun tagged_pointer_handles_are_not_errors() {
        assertFalse(AAudioOut.isError(0xb400007aa2501230uL.toLong()))
        assertFalse(AAudioOut.isError(0x7aa2501230L))
        assertFalse(AAudioOut.isError(-1571944624L))
        assertTrue(AAudioOut.isError(0L))
        assertTrue(AAudioOut.isError(-899L))   // AAUDIO_ERROR_DISCONNECTED
        assertTrue(AAudioOut.isError(-880L))
    }
}
