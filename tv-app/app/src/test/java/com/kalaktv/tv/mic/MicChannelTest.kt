package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MicChannelTest {
    private val ms = 1_000_000L

    private class MemStore : KeyValueStore {
        val m = HashMap<String, String>()
        override fun getString(key: String) = m[key]
        override fun putString(key: String, value: String) { m[key] = value }
    }

    private fun packet(seq: Long, rate: Int = 48000, frames: Int = 192, extraBytes: Int = 0, value: Int = 1000): ByteBuffer {
        val bb = ByteBuffer.allocate(8 + frames * 2 + extraBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(seq.toInt()); bb.putInt(rate)
        for (i in 0 until frames) bb.putShort(value.toShort())
        bb.rewind()
        return bb
    }

    private fun setup(id: String = "p_abc123xyz"): Triple<MicChannel, MicMixer, BufferPrefs> {
        val mixer = MicMixer()
        val prefs = BufferPrefs(MemStore())
        mixer.newSession(id, 0, keepWhenIdle = true, manualMs = prefs.get(id))
        return Triple(MicChannel(id, mixer, prefs), mixer, prefs)
    }

    @Test fun meterIsIndependentOfStatsAndOtherInputs() {
        val (a, _, _) = setup("a")
        val (b, _, _) = setup("b")
        a.onPcm(packet(0, value = -16384), 0)
        a.onPcm(packet(1, value = 100), ms)
        b.onPcm(packet(0, value = 8192), ms)
        assertEquals(16384, a.readMeter(100 * ms))
        assertEquals(0, a.readMeter(150 * ms))
        assertEquals(0.5, a.stats(150 * ms, "track", 0, 2).level, 0.0)
        assertEquals(0.25, b.stats(150 * ms, "track", 0, 2).level, 0.0)
        assertEquals(8192, b.readMeter(160 * ms))
        a.onPcm(packet(2), 200 * ms)
        assertEquals(0, a.readMeter(600 * ms))
        b.onPcm(packet(1), 220 * ms)
        b.handleCtl("""{"t":"mute","on":true}""")
        assertEquals(0, b.readMeter(230 * ms))
    }

    @Test fun onlyOwnVolumeIsAcceptedAfterAndroidHello() {
        val (ch, _, _) = setup()
        fun set(value: String) = ch.handleCtl("""{"t":"volume","volume_pct":$value}""")
        assertTrue(set("50").isEmpty())
        ch.handleCtl("""{"t":"hello","kind":"android","v":1}""")
        for (v in listOf(0, 55, 100, 150)) assertEquals(listOf(CtlAction.SetVolume(v)), set(v.toString()))
        for (v in listOf("-5", "155", "51", "true", "1.5", "null", "\"50\"", """50,"id":"other" """, """50,"tv_muted":false"""))
            assertTrue(v, set(v).isEmpty())
    }

    // ------------------------------------------------------------ pcm 校验

    @Test fun frame_count_bounds() {
        val (ch, mixer, _) = setup()
        for (n in listOf(0, 1, 63, 1025, 4096)) ch.onPcm(packet(0, frames = n), 0)
        assertEquals("越界的包都计入 dropped", 5L, ch.droppedCount)
        assertEquals(0L, mixer.statsOf(ch.id)!!.packets)
        ch.onPcm(packet(0, frames = 64), 1 * ms)
        ch.onPcm(packet(1, frames = 1024), 2 * ms)
        ch.onPcm(packet(2, frames = 192), 3 * ms)
        assertEquals(5L, ch.droppedCount)
        assertEquals(3L, mixer.statsOf(ch.id)!!.packets)
    }

    @Test fun odd_length_and_short_packets_are_dropped() {
        val (ch, mixer, _) = setup()
        ch.onPcm(packet(0, extraBytes = 1), 0)
        ch.onPcm(ByteBuffer.allocate(7), 0)
        ch.onPcm(ByteBuffer.allocate(0), 0)
        assertEquals(3L, ch.droppedCount)
        assertEquals(0L, mixer.statsOf(ch.id)!!.packets)
    }

    @Test fun wrong_sample_rate_is_not_mixed_and_marks_bad_rate() {
        val (ch, mixer, _) = setup()
        val s = 1_000_000_000L
        ch.onPcm(packet(0, rate = 44100), 1 * s)
        assertEquals("bad_rate", ch.state(1 * s + 10 * ms))
        assertEquals(1L, ch.droppedCount)
        assertEquals("不混入", 0L, mixer.statsOf(ch.id)!!.packets)
        // 之后来了对的包：恢复 live
        ch.onPcm(packet(1), 1 * s + 20 * ms)
        assertEquals("live", ch.state(1 * s + 30 * ms))
        assertEquals(1L, mixer.statsOf(ch.id)!!.packets)
    }

    @Test fun live_then_silent_after_two_seconds() {
        val (ch, _, _) = setup()
        assertEquals("silent", ch.state(0))
        ch.onPcm(packet(0), 1_000_000_000L)
        assertEquals("live", ch.state(2_500_000_000L))
        assertEquals("silent", ch.state(3_100_000_000L))
    }

    @Test fun sequence_wraparound_is_a_valid_packet() {
        val (ch, mixer, _) = setup()
        // u32 序号回绕：0xFFFFFFFF 之后是 0（JitterBuffer 按 Long 序号看到大幅回退，当作新会话，不报错）
        ch.onPcm(packet(0xFFFFFFFFL), 0)
        ch.onPcm(packet(0), 10 * ms)
        assertEquals(2L, mixer.statsOf(ch.id)!!.packets)
        assertEquals(0L, ch.droppedCount)
    }

    @Test fun level_is_peak_over_the_last_second_and_resets_on_read() {
        val (ch, _, _) = setup()
        ch.onPcm(packet(0, value = 16384), 0)
        ch.onPcm(packet(1, value = 1000), 10 * ms)
        assertEquals(0.5, ch.stats(20 * ms, "none", 0, 1).level, 1e-9)
        assertEquals("读一次就清零", 0.0, ch.stats(30 * ms, "none", 0, 1).level, 0.0)
        ch.onPcm(packet(2, value = -32768), 40 * ms)
        assertEquals(1.0, ch.stats(50 * ms, "none", 0, 1).level, 0.0)
    }

    // ------------------------------------------------------------ ctl 处理

    @Test fun hello_ok_replies_and_records_identity() {
        val (ch, _, _) = setup()
        val acts = ch.handleCtl("""{"t":"hello","v":1,"kind":"web","name":"妈妈的 iPhone","frames":256}""")
        assertEquals(1, acts.size)
        val reply = (acts[0] as CtlAction.Send).json
        assertEquals("hello", reply.getString("t")); assertFalse(reply.has("error"))
        assertEquals("web", ch.kind); assertEquals("妈妈的 iPhone", ch.name); assertEquals(256, ch.frames); assertTrue(ch.helloSeen)
    }

    @Test fun web_mic_256_frame_packets_flow_after_hello() {
        // 网页麦（协议 8）：hello kind=web frames=256，之后每包 256 帧、48000，应被收下、算 live、不计 dropped
        val (ch, mixer, _) = setup()
        ch.handleCtl("""{"t":"hello","v":1,"kind":"web","name":"iPhone","frames":256}""")
        for (i in 0 until 20) ch.onPcm(packet(i.toLong(), frames = 256, value = 8000), (i * 5L) * ms)
        assertEquals(0L, ch.droppedCount)
        assertEquals(20L, mixer.statsOf(ch.id)!!.packets)
        assertEquals("live", ch.state(100 * ms))
        assertEquals("web", ch.kind)
    }

    @Test fun hello_with_wrong_version_replies_error_and_asks_to_close() {
        val (ch, _, _) = setup()
        val acts = ch.handleCtl("""{"t":"hello","v":2,"kind":"android","name":"x"}""")
        assertEquals(2, acts.size)
        assertEquals("version", (acts[0] as CtlAction.Send).json.getString("error"))
        assertTrue(acts[1] === CtlAction.CloseAfterSend)
        assertFalse(ch.helloSeen)
        // 没带 v 也一样
        assertEquals(2, ch.handleCtl("""{"t":"hello"}""").size)
    }

    @Test fun set_buffer_persists_per_id_and_applies_to_the_mixer_source() {
        val store = MemStore()
        val mixer = MicMixer(); val prefs = BufferPrefs(store)
        mixer.newSession("a", 0, keepWhenIdle = true, manualMs = 0)
        mixer.newSession("b", 0, keepWhenIdle = true, manualMs = 0)
        val a = MicChannel("a", mixer, prefs); val b = MicChannel("b", mixer, prefs)
        assertTrue(a.handleCtl("""{"t":"set","buffer_ms":60}""").isEmpty())
        assertEquals(60, a.bufferMs); assertEquals(0, b.bufferMs)
        assertEquals(60, mixer.jitterBufferOf("a")!!.manualTargetMs); assertEquals(0, mixer.jitterBufferOf("b")!!.manualTargetMs)
        assertEquals("存进了存储", 60, BufferPrefs(store).peek("a"))
        // 不合法的值忽略，档位不变
        a.handleCtl("""{"t":"set","buffer_ms":15}""")
        assertEquals(60, a.bufferMs); assertEquals(60, mixer.jitterBufferOf("a")!!.manualTargetMs)
        // 回到自动
        a.handleCtl("""{"t":"set","buffer_ms":0}""")
        assertEquals(0, a.bufferMs); assertEquals(0, mixer.jitterBufferOf("a")!!.manualTargetMs)
    }

    @Test fun reconnect_applies_the_saved_level_and_stats_report_it() {
        val store = MemStore()
        run {
            val m = MicMixer(); val p = BufferPrefs(store)
            m.newSession("a", 0, keepWhenIdle = true, manualMs = 0)
            MicChannel("a", m, p).handleCtl("""{"t":"set","buffer_ms":70}""")
        }
        // 新进程、新连接：按 id 套用保存的档位
        val m2 = MicMixer(); val p2 = BufferPrefs(store)
        assertTrue(m2.newSession("a", 0, keepWhenIdle = true, manualMs = p2.get("a")))
        val ch = MicChannel("a", m2, p2)
        assertEquals(70, m2.jitterBufferOf("a")!!.manualTargetMs)
        assertEquals(70, ch.stats(0, "none", 0, 1).bufferMs)
    }

    @Test fun mute_and_interrupted_change_state_and_reset_the_source() {
        val (ch, mixer, _) = setup()
        ch.onPcm(packet(0), 1_000_000_000L)
        assertEquals("live", ch.state(1_100_000_000L))
        ch.handleCtl("""{"t":"mute","on":true}""")
        assertEquals("muted", ch.state(1_100_000_000L))
        ch.handleCtl("""{"t":"interrupted","on":true}""")
        assertEquals("interrupted", ch.state(1_100_000_000L))
        ch.handleCtl("""{"t":"interrupted","on":false}""")
        assertEquals("muted", ch.state(1_100_000_000L))
        ch.handleCtl("""{"t":"mute","on":false}""")
        assertEquals("live", ch.state(1_100_000_000L))
        assertEquals("统计保留，缓冲清掉", 1L, mixer.statsOf(ch.id)!!.packets)
        assertEquals(0.0, mixer.jitterBufferOf(ch.id)!!.bufferedMs, 0.0)
    }

    @Test fun garbage_ctl_does_nothing() {
        val (ch, _, _) = setup()
        assertTrue(ch.handleCtl("}{").isEmpty())
        assertTrue(ch.handleCtl("""{"t":"nope"}""").isEmpty())
        assertEquals("silent", ch.state(0))
    }

    // ------------------------------------------------------------ stats

    @Test fun stats_fields_follow_the_mixer_and_the_engine() {
        val (ch, mixer, _) = setup()
        var t = 0L
        for (s in 0L until 30) { ch.onPcm(packet(s), t); t += 4 * ms }
        // 丢两个包
        ch.onPcm(packet(32), t)
        val st = ch.stats(t, OutNames.MMAP, 3, 2)
        assertEquals("live", st.state); assertEquals("aaudio_mmap", st.out); assertEquals(3, st.reopens); assertEquals(2, st.mics)
        assertEquals(2L, st.lost)
        assertEquals(0L, st.dropped)
        assertEquals(0, st.bufferMs)
        assertTrue("target_ms 至少是下限", st.targetMs >= 0)
        assertEquals(mixer.statsOf(ch.id)!!.underruns, st.underruns)
    }

    @Test fun stats_when_source_is_gone_are_zero_not_crash() {
        val (ch, mixer, _) = setup()
        mixer.remove(ch.id)
        val st = ch.stats(0, "none", 0, 0)
        assertEquals(0, st.targetMs); assertEquals(0, st.delayMs); assertEquals(0, st.underruns); assertEquals(0L, st.lost)
    }
}
