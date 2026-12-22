package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M3 对 MicMixer 的改动：连着 ctl 的麦只“停放”不摘除、统计保留；closed 集合有上限。 */
class MicMixerPinnedTest {
    private val sec = 1_000_000_000L
    private fun pkt(m: MicMixer, id: String, seq: Long, t: Long, n: Int = 480) = m.onPacket(id, seq, 48000, ShortArray(n) { 1000 }, n, t)

    @Test fun pinned_source_is_parked_not_removed_and_keeps_counters() {
        val m = MicMixer()
        assertTrue(m.newSession("a", 0, keepWhenIdle = true))
        for (k in 0L until 30) pkt(m, "a", k, k * 10_000_000L)
        val out = ShortArray(240)
        m.mix(out, 240, 400_000_000L)
        val before = m.statsOf("a")!!
        assertEquals(30L, before.packets)
        // 6 秒没有包：普通来源会被摘掉，这一路只是不参与混音
        val contributing = m.mix(out, 240, 6 * sec + 400_000_000L)
        assertEquals(0, contributing)
        assertEquals(1, m.sourceCount)
        assertNotNull(m.statsOf("a"))
        assertEquals("统计不清零", 30L, m.statsOf("a")!!.packets)
        // 恢复来包：缓冲先清掉重新预缓冲，计数接着累加
        assertTrue(pkt(m, "a", 30, 7 * sec))
        assertEquals(31L, m.statsOf("a")!!.packets)
        assertEquals(before.underruns, m.statsOf("a")!!.underruns)
    }

    @Test fun unpinned_source_still_expires_as_before() {
        val m = MicMixer()
        pkt(m, "x", 0, 0)
        m.mix(ShortArray(240), 240, 6 * sec)
        assertEquals(0, m.sourceCount)
    }

    @Test fun parked_source_resumes_with_fresh_prebuffer() {
        val m = MicMixer()
        m.newSession("a", 0, keepWhenIdle = true)
        for (k in 0L until 20) pkt(m, "a", k, k * 10_000_000L)
        val out = ShortArray(240)
        // 停放期间缓冲里的 200 ms 陈旧数据，恢复后不应被放出来
        pkt(m, "a", 20, 10 * sec)
        assertTrue("恢复后缓冲从零开始", m.jitterBufferOf("a")!!.bufferedMs < 15.0)
        assertEquals(0, m.mix(out, 240, 10 * sec + 1_000_000L))
    }

    @Test fun new_session_when_full_returns_false() {
        val m = MicMixer()
        for (i in 0 until 4) assertTrue(m.newSession("p$i", 0, keepWhenIdle = true))
        assertFalse(m.newSession("p4", 0, keepWhenIdle = true))
        assertTrue("同 id 重连不占新位置", m.newSession("p2", 1, keepWhenIdle = true))
    }

    @Test fun clear_removes_everything() {
        val m = MicMixer()
        m.newSession("a", 0, keepWhenIdle = true); m.remove("b")
        m.clear()
        assertEquals(0, m.sourceCount)
        assertTrue("clear 后连 closed 记录也没了", pkt(m, "b", 0, 0))
    }

    @Test fun closed_set_is_bounded_and_drops_oldest_first() {
        val m = MicMixer()
        for (i in 0 until 1000) { m.newSession("id$i", 0); m.remove("id$i") }
        val f = MicMixer::class.java.getDeclaredField("closed"); f.isAccessible = true
        assertTrue((f.get(m) as Set<*>).size <= MicMixer.MAX_CLOSED)
        // 最近离开的 id 仍然拒收迟到的包；很久以前离开的已被忘记
        assertFalse(pkt(m, "id999", 0, 0))
        assertTrue(pkt(m, "id0", 0, 0))
    }

    @Test fun reset_source_drops_the_buffer_but_keeps_counters() {
        val m = MicMixer()
        m.newSession("a", 0, keepWhenIdle = true)
        for (k in 0L until 10) pkt(m, "a", k, k * 10_000_000L)
        assertTrue(m.jitterBufferOf("a")!!.bufferedMs > 50)
        m.resetSource("a")
        assertEquals(0.0, m.jitterBufferOf("a")!!.bufferedMs, 0.0)
        assertEquals(10L, m.statsOf("a")!!.packets)
        m.resetSource("nobody")                 // 不存在的 id 不报错
    }

    @Test fun per_id_target_follows_each_source_independently_in_the_mix() {
        val m = MicMixer()
        m.newSession("a", 0, keepWhenIdle = true, manualMs = 100)
        m.newSession("b", 0, keepWhenIdle = true, manualMs = 0)
        for (k in 0L until 40) { pkt(m, "a", k, k * 10_000_000L); pkt(m, "b", k, k * 10_000_000L) }
        val out = ShortArray(240)
        for (c in 0 until 40) m.mix(out, 240, 400_000_000L + c * 5_000_000L)
        val a = m.statsOf("a")!!; val b = m.statsOf("b")!!
        assertEquals(100.0, a.effectiveTargetMs, 0.001); assertFalse(a.isAuto)
        assertTrue(b.isAuto); assertTrue(b.effectiveTargetMs < 60)
    }
}
