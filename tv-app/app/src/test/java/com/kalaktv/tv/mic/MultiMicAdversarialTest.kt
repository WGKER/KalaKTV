package com.kalaktv.tv.mic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 独立验证者对多手机混音的反例集（MicMixer + Limiter）。每个用例 println 实测数字。 */
class MultiMicAdversarialTest {
    private val ms = 1_000_000L

    /** 往 mixer 灌 total 个 480 样本的包（seq 从 seq0 起），nowNs 随包推进 10ms。 */
    private fun feed(m: MicMixer, id: String, seq0: Long, count: Int, t0: Long, gen: (Int) -> Short = { 1000 }): Long {
        var t = t0
        for (k in 0 until count) {
            val s = ShortArray(480) { gen(it) }
            m.onPacket(id, seq0 + k, 48000, s, 480, t)
            t += 10 * ms
        }
        return t
    }

    private fun primed(m: MicMixer, ids: List<String>, gen: (Int) -> Short): Long {
        var t = 0L
        for (id in ids) t = maxOf(t, feed(m, id, 0, 40, 0, gen))
        return t
    }

    // ------------------------------------------------------------------ 限幅器

    @Test fun limiter_four_full_scale_positive_no_wrap() {
        val m = MicMixer()
        val ids = listOf("a", "b", "c", "d")
        var t = primed(m, ids) { 32767 }
        val out = ShortArray(240)
        var maxAbs = 0; var minV = 0
        for (c in 0 until 30) {
            m.mix(out, 240, t); t += 5 * ms
            for (v in out) { if (v < 0) minV = minOf(minV, v.toInt()); maxAbs = maxOf(maxAbs, Math.abs(v.toInt())) }
        }
        println("4x+32767: max|out|=$maxAbs min=$minV gain=${m.limiterGain}")
        assertEquals("不得回绕成负数", 0, minV)
        assertEquals(32767, maxAbs)
    }

    @Test fun limiter_four_full_scale_negative_no_wrap() {
        val m = MicMixer()
        val ids = listOf("a", "b", "c", "d")
        var t = primed(m, ids) { -32768 }
        val out = ShortArray(240)
        var maxV = -40000; var minV = 0
        for (c in 0 until 30) {
            m.mix(out, 240, t); t += 5 * ms
            for (v in out) { maxV = maxOf(maxV, v.toInt()); minV = minOf(minV, v.toInt()) }
        }
        println("4x-32768: min=$minV max=$maxV gain=${m.limiterGain}")
        assertTrue("不得回绕成正数", maxV <= 0)
        assertEquals(-32768, minV)
    }

    @Test fun limiter_random_extremes_property() {
        val lim = MicMixer.Limiter()
        val rnd = Random(1)
        val n = 4800
        val acc = IntArray(n); val out = ShortArray(n)
        var violations = 0; var identityBroken = 0; var signFlip = 0; var overshoot = 0
        for (iter in 0 until 400) {
            val mode = rnd.nextInt(4)
            for (i in 0 until n) {
                acc[i] = when (mode) {
                    0 -> rnd.nextInt(4 * 65536) - 4 * 32768            // 全范围随机
                    1 -> if (rnd.nextInt(50) == 0) (if (rnd.nextBoolean()) 131068 else -131072) else rnd.nextInt(2000) - 1000
                    2 -> 0                                              // 长静音
                    else -> if (i % 480 == 0) 4 * 32767 else 0
                }
            }
            lim.process(acc, out, n)
            for (i in 0 until n) {
                val x = acc[i]; val y = out[i].toInt()
                if (x in -32768..32767 && lim.gain == 1.0 && y != x) identityBroken++
                if (x > 0 && y < 0 || x < 0 && y > 0) signFlip++
                if (Math.abs(y) > Math.abs(x) && x != 0) overshoot++
                if (y < -32768 || y > 32767) violations++
            }
        }
        println("limiter property: signFlip=$signFlip overshoot=$overshoot identityBroken=$identityBroken violations=$violations")
        assertEquals(0, signFlip); assertEquals(0, overshoot)
    }

    @Test fun limiter_long_silence_then_first_peak() {
        val lim = MicMixer.Limiter()
        val n = 48000 * 30
        val z = IntArray(4800)
        val out = ShortArray(4800)
        repeat(300) { lim.process(z, out, 4800) }
        val pk = IntArray(4800); pk[0] = 4 * 32767; pk[1] = -4 * 32768
        lim.process(pk, out, 4800)
        println("after silence: out[0]=${out[0]} out[1]=${out[1]} gain=${lim.gain}")
        assertEquals(32767, out[0].toInt()); assertEquals(-32768, out[1].toInt())
    }

    @Test fun limiter_new_peak_during_release() {
        val lim = MicMixer.Limiter()
        val out = ShortArray(4800)
        val a = IntArray(4800); a[0] = 100000
        lim.process(a, out, 4800)
        val gAfter = lim.gain
        // 恢复中途（约 20ms 之后）来一个更大的峰值，且紧接着一个小于满幅的值
        val b = IntArray(4800); b[960] = 131068; b[961] = 20000
        lim.process(b, out, 4800)
        println("gainAfterFirst=$gAfter out[960]=${out[960]} out[961]=${out[961]}")
        assertEquals(32767, out[960].toInt())
        assertTrue(out[961] in 1..20000)
    }

    @Test fun mixer_single_source_identical_to_direct_read_including_min_short() {
        val rnd = Random(5)
        val m = MicMixer()
        val ref = JitterBuffer()
        val out = ShortArray(240); val ro = ShortArray(240)
        var t = 0L; var seq = 0L
        var diff = 0
        for (c in 0 until 2000) {
            while (t <= c * 5L * ms + 100 * ms && seq < 400) {
                val s = ShortArray(480) { (rnd.nextInt(65536) - 32768).toShort() } // 含 -32768
                m.onPacket("only", seq, 48000, s, 480, t); ref.onPacket(seq, 48000, s, 480, t)
                seq++; t += 10 * ms
            }
            val now = c * 5L * ms
            m.mix(out, 240, now); ref.read(ro, 240)
            for (i in 0 until 240) if (out[i] != ro[i]) diff++
        }
        println("single source diff samples=$diff gain=${m.limiterGain}")
        assertEquals(0, diff)
    }

    // ------------------------------------------------------------------ 来源生命周期

    @Test fun one_source_underrun_does_not_affect_others() {
        val m = MicMixer()
        var t = feed(m, "a", 0, 40, 0) { 1000 }
        feed(m, "b", 0, 40, 0) { 2000 }
        val out = ShortArray(240)
        // 让 a 停止供包，b 继续
        var seqB = 40L
        var okSteps = 0
        var now = t
        for (c in 0 until 400) {
            if (c % 2 == 0) { m.onPacket("b", seqB++, 48000, ShortArray(480) { 2000 }, 480, now) }
            m.mix(out, 240, now); now += 5 * ms
            if (c > 300 && out.all { it.toInt() == 2000 }) okSteps++
        }
        println("b-only steps with exact 2000: $okSteps")
        assertTrue(okSteps > 50)
    }

    @Test fun late_packet_after_remove_does_not_resurrect_and_newSession_reopens() {
        val m = MicMixer()
        feed(m, "a", 0, 5, 0)
        m.remove("a")
        assertFalse(m.onPacket("a", 99, 48000, ShortArray(480), 480, 1))
        assertEquals(0, m.sourceCount)
        m.newSession("a", 2)
        assertTrue(m.onPacket("a", 0, 48000, ShortArray(480), 480, 3))
        assertEquals(1, m.sourceCount)
    }

    @Test fun rejected_rate_source_is_expired_and_frees_slot() {
        val m = MicMixer(idleTimeoutNs = 5_000_000_000L)
        for (i in 0 until 4) m.onPacket("r$i", 0, 44100, ShortArray(441), 441, 0)
        assertEquals(4, m.sourceCount)
        val out = ShortArray(240)
        m.mix(out, 240, 1_000_000_000L)
        assertEquals(4, m.sourceCount)   // 未到超时
        m.mix(out, 240, 5_100_000_000L)
        assertEquals("被拒采样率的来源也应超时移除", 0, m.sourceCount)
        assertTrue(m.onPacket("new", 0, 48000, ShortArray(480), 480, 5_200_000_000L))
    }

    @Test fun rejected_rate_source_still_sending_never_expires_and_holds_slot() {
        val m = MicMixer()
        val out = ShortArray(240)
        var now = 0L
        for (i in 0 until 4) m.onPacket("r$i", 0, 44100, ShortArray(441), 441, now)
        repeat(1000) { c ->
            now += 10 * ms
            for (i in 0 until 4) m.onPacket("r$i", c + 1L, 44100, ShortArray(441), 441, now)
            m.mix(out, 240, now)
        }
        println("4 路 44.1k 手机持续发包 10s：来源数=${m.sourceCount}，第五路能否加入=${m.onPacket("ok", 0, 48000, ShortArray(480), 480, now)}")
        assertEquals(4, m.sourceCount)
    }

    @Test fun closed_set_growth_with_unique_ids() {
        val m = MicMixer()
        for (i in 0 until 1000) {
            val id = "id$i"
            m.newSession(id, 0)       // offer
            m.remove(id)              // leave
        }
        val f = MicMixer::class.java.getDeclaredField("closed"); f.isAccessible = true
        val size = (f.get(m) as Set<*>).size
        println("closed 集合大小（1000 个互不相同的 id 各 offer+leave 一次）= $size；sourceCount=${m.sourceCount}")
        assertTrue("closed 集合无上限增长: $size", size < 100)
    }

    @Test fun closed_set_growth_with_same_ids_stays_bounded() {
        val m = MicMixer()
        for (i in 0 until 1000) { val id = "id${i % 4}"; m.newSession(id, 0); m.remove(id) }
        val f = MicMixer::class.java.getDeclaredField("closed"); f.isAccessible = true
        println("同 4 个 id 反复：closed=${(f.get(m) as Set<*>).size}")
        assertTrue((f.get(m) as Set<*>).size <= 4)
    }

    @Test fun remove_without_offer_marks_closed_and_blocks_next_packets_until_newSession() {
        // FAILED 清理 / 迟到 leave 之后，手机若没有重新 offer（如同一 PeerConnection 上的 ICE restart）就收不到音频
        val m = MicMixer()
        m.remove("x")
        assertFalse(m.onPacket("x", 0, 48000, ShortArray(480), 480, 0))
    }

    @Test fun newSession_when_full_with_zombie_then_packets_recover_after_expiry() {
        val m = MicMixer()
        val out = ShortArray(240)
        for (i in 0 until 4) m.newSession("z$i", 0)    // 路线 A 的手机：offer 了但没有 DataChannel PCM
        m.newSession("n", 1 * ms)                      // 第五个 id 的 offer（理论上服务端不会放行，除非有僵尸路）
        assertEquals(4, m.sourceCount)
        assertFalse(m.onPacket("n", 0, 48000, ShortArray(480), 480, 2 * ms))
        m.mix(out, 240, 5_500_000_000L)               // 僵尸路超时
        assertTrue(m.onPacket("n", 1, 48000, ShortArray(480), 480, 5_600_000_000L))
    }

    @Test fun route_A_phone_offer_creates_source_that_expires_with_misleading_event() {
        val events = ArrayList<String>()
        val m = MicMixer(onEvent = { synchronized(events) { events.add(it) } })
        m.newSession("a", 0)
        m.mix(ShortArray(240), 240, 6_000_000_000L)
        println("路线 A 手机 offer 之后 6s 内事件：$events")
        assertEquals(0, m.sourceCount)
    }

    @Test fun oversized_packet_does_not_throw() {
        val m = MicMixer()
        val big = ShortArray(48000 * 40)
        m.onPacket("a", 0, 48000, big, big.size, 0)
        m.onPacket("a", 1, 192000, ShortArray(480), 480, 1)   // 中途换采样率（会被拒收）
        m.onPacket("a", 2, 48000, ShortArray(480), 480, 2)
        m.mix(ShortArray(240), 240, 3)
    }

    // ------------------------------------------------------------------ 并发

    @Test fun concurrent_mix_remove_newSession_packets_snapshot() {
        val m = MicMixer(idleTimeoutNs = 200 * ms)
        val stop = AtomicBoolean(false)
        val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        val maxSeen = AtomicInteger(0)
        fun thread(name: String, body: () -> Unit) = Thread({
            try { while (!stop.get()) body() } catch (t: Throwable) { errors.add(t) }
        }, name).also { it.start() }
        val out = ShortArray(240)
        val ts = ArrayList<Thread>()
        ts += thread("mix") { m.mix(out, 240, System.nanoTime()); maxSeen.updateAndGet { maxOf(it, m.sourceCount) }; Thread.sleep(0, 200_000) }
        for (k in 0 until 3) {
            val seq = longArrayOf(0)
            ts += thread("net$k") {
                for (i in 0 until 6) m.onPacket("p$i", seq[0]++, 48000, ShortArray(480) { 30000 }, 480, System.nanoTime())
                Thread.sleep(1)
            }
        }
        val rnd = Random(3)
        ts += thread("churn") {
            val id = "p${rnd.nextInt(6)}"
            when (rnd.nextInt(3)) { 0 -> m.remove(id); 1 -> m.newSession(id, System.nanoTime()); else -> m.snapshot() }
        }
        ts += thread("cfg") { m.defaultTargetMs = if (rnd.nextBoolean()) 0 else 40; m.adjustSnapshot() ; Thread.sleep(1) }
        Thread.sleep(3000)
        stop.set(true)
        for (t in ts) t.join(2000)
        println("并发 3s：异常=${errors.size} ${errors.firstOrNull()}  最大来源数=${maxSeen.get()}")
        assertTrue(errors.toString(), errors.isEmpty())
        assertTrue(maxSeen.get() <= MicMixer.MAX_SOURCES)
        assertTrue(ts.none { it.isAlive })
    }

    private fun MicMixer.adjustSnapshot() { snapshot() }

    @Test fun mix_with_need_larger_than_previous_and_out_buffer_reuse() {
        val m = MicMixer()
        primed(m, listOf("a", "b")) { 5000 }
        val o1 = ShortArray(128); val o2 = ShortArray(1024)
        m.mix(o1, 128, 400 * ms)
        m.mix(o2, 1024, 405 * ms)
        m.mix(o1, 128, 410 * ms)
    }

    @Test fun thousand_join_leave_sourceCount_zero_and_snapshot_empty() {
        val m = MicMixer()
        val out = ShortArray(240)
        var t = 0L
        for (i in 0 until 1000) {
            val id = "x${i % 4}"
            m.newSession(id, t)
            m.onPacket(id, 0, 48000, ShortArray(480), 480, t)
            m.mix(out, 240, t)
            m.remove(id)
            t += ms
        }
        assertEquals(0, m.sourceCount)
        assertTrue(m.snapshot().isEmpty())
    }
}
