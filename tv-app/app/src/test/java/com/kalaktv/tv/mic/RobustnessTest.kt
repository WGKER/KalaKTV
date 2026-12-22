package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第二轮验证者找到的问题：先有这些会失败的测试，再改代码。 */
class RobustnessTest {
    // 2. 深层嵌套 JSON / 超长文本不能把解析器栈打爆
    @Test fun deeply_nested_json_is_ignored_not_crashing() {
        assertNull(CtlProtocol.parse("[".repeat(200_000)))
        assertNull(CtlProtocol.parse("{\"t\":\"mute\",\"on\":true,\"x\":" + "[".repeat(200_000)))
    }

    @Test fun oversized_ctl_text_is_rejected_before_parsing() {
        val pad = " ".repeat(CtlProtocol.MAX_CTL_CHARS)
        assertNull(CtlProtocol.parse("{\"t\":\"mute\",\"on\":true}$pad"))
        assertEquals(CtlMsg.Mute(true), CtlProtocol.parse("{\"t\":\"mute\",\"on\":true}"))
    }

    // 9. 混响静音输入下所有内部状态（含全通环）必须严格归零，不能卡在次正规数
    @Test fun reverb_state_including_allpass_goes_exactly_to_zero() {
        for (lv in listOf(ReverbLevel.LOW, ReverbLevel.MID, ReverbLevel.HIGH)) {
            val r = Reverb(48000); r.level = lv
            val a = IntArray(480); a[0] = 32767
            r.process(a, 480)
            val z = IntArray(480)
            repeat(48000 * 60 / 480) { java.util.Arrays.fill(z, 0); r.process(z, 480) }   // process 原地改写，每块重新清零
            assertEquals("$lv 静音 60 s 后内部状态应全为 0", 0.0, r.stateAbsSum(), 0.0)
        }
    }

    // 10. 实时路径不分配
    private fun allocated(block: () -> Unit): Long {
        val b = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        block(); block()
        val a0 = b.getThreadAllocatedBytes(id)
        block()
        return b.getThreadAllocatedBytes(id) - a0
    }

    @Test fun mix_does_not_allocate_per_call() {
        val m = MicMixer()
        for (id in listOf("a", "b", "c")) m.newSession(id, 0, keepWhenIdle = true)
        for (k in 0L until 100) for (id in listOf("a", "b", "c")) m.onPacket(id, k, 48000, ShortArray(480) { 500 }, 480, k * 10_000_000L)
        val out = ShortArray(240)
        var t = 2_000_000_000L
        val bytes = allocated { repeat(20000) { m.mix(out, 240, t); t += 5_000_000L } }
        assertTrue("20000 次 mix 共分配 $bytes 字节，应接近 0", bytes < 20_000)
    }

    @Test fun jitter_recalc_does_not_allocate_big_arrays() {
        val jb = JitterBuffer()
        val s = ShortArray(192) { 100 }
        var seq = 0L
        var t = 0L
        val bytes = allocated { repeat(5000) { jb.onPacket(seq++, 48000, s, 192, t); t += 4_000_000L } }
        assertTrue("5000 个包共分配 $bytes 字节（每 0.5 s 一次抖动统计不应再 new 数组）", bytes < 50_000)
    }
}
