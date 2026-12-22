package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ctl 消息的解析与校验、hello 回复、stats 字段（协议 3.1 / 3.2）。 */
class CtlProtocolTest {
    @Test fun hello_parses_fields() {
        val m = CtlProtocol.parse("""{"t":"hello","v":1,"kind":"android","name":"爸爸的手机","frames":192}""") as CtlMsg.Hello
        assertEquals(1, m.v); assertEquals("android", m.kind); assertEquals("爸爸的手机", m.name); assertEquals(192, m.frames)
    }

    @Test fun hello_missing_or_bad_fields_are_tolerated_but_version_stays_invalid() {
        val m = CtlProtocol.parse("""{"t":"hello","kind":"toaster","name":"  x\u0007y  ","frames":5000}""") as CtlMsg.Hello
        assertEquals(-1, m.v)
        assertFalse(CtlProtocol.versionSupported(m.v))
        assertEquals("unknown", m.kind); assertEquals("xy", m.name); assertNull("帧数越界不采用", m.frames)
        assertEquals("v 是字符串不算整数", -1, (CtlProtocol.parse("""{"t":"hello","v":"1"}""") as CtlMsg.Hello).v)
    }

    @Test fun hello_name_is_trimmed_to_max() {
        val m = CtlProtocol.parse("""{"t":"hello","v":1,"name":"${"名".repeat(100)}"}""") as CtlMsg.Hello
        assertEquals(CtlProtocol.MAX_NAME, m.name.length)
    }

    @Test fun version_range_is_1_to_1() {
        assertTrue(CtlProtocol.versionSupported(1))
        assertFalse(CtlProtocol.versionSupported(0)); assertFalse(CtlProtocol.versionSupported(2))
    }

    @Test fun set_accepts_only_zero_or_20_to_120_step_10() {
        val ok = listOf(0, 20, 30, 50, 100, 120)
        for (v in ok) assertEquals("$v", CtlMsg.SetBuffer(v), CtlProtocol.parse("""{"t":"set","buffer_ms":$v}"""))
        for (v in listOf(-10, 10, 15, 25, 121, 130, 200, 19)) assertNull("$v 应被忽略", CtlProtocol.parse("""{"t":"set","buffer_ms":$v}"""))
        assertEquals("30.0 是整数值", CtlMsg.SetBuffer(30), CtlProtocol.parse("""{"t":"set","buffer_ms":30.0}"""))
        assertNull(CtlProtocol.parse("""{"t":"set","buffer_ms":30.5}"""))
        assertNull(CtlProtocol.parse("""{"t":"set","buffer_ms":"40"}"""))
        assertNull(CtlProtocol.parse("""{"t":"set","buffer_ms":true}"""))
        assertNull(CtlProtocol.parse("""{"t":"set","buffer_ms":null}"""))
        assertNull(CtlProtocol.parse("""{"t":"set"}"""))
        assertNull(CtlProtocol.parse("""{"t":"set","buffer_ms":1e12}"""))
    }

    @Test fun mute_and_interrupted_need_real_booleans() {
        assertEquals(CtlMsg.Mute(true), CtlProtocol.parse("""{"t":"mute","on":true}"""))
        assertEquals(CtlMsg.Mute(false), CtlProtocol.parse("""{"t":"mute","on":false}"""))
        assertEquals(CtlMsg.Interrupted(true), CtlProtocol.parse("""{"t":"interrupted","on":true}"""))
        assertNull(CtlProtocol.parse("""{"t":"mute","on":"true"}"""))
        assertNull(CtlProtocol.parse("""{"t":"mute","on":1}"""))
        assertNull(CtlProtocol.parse("""{"t":"interrupted"}"""))
    }

    @Test fun unknown_type_garbage_and_non_objects_are_ignored() {
        assertNull(CtlProtocol.parse("""{"t":"dance"}"""))
        assertNull(CtlProtocol.parse("""{"x":1}"""))
        assertNull(CtlProtocol.parse("""{"t":5}"""))
        assertNull(CtlProtocol.parse("not json"))
        assertNull(CtlProtocol.parse("[1,2]"))
        assertNull(CtlProtocol.parse(""))
    }

    @Test fun unknown_fields_are_ignored() {
        assertEquals(CtlMsg.Mute(true), CtlProtocol.parse("""{"t":"mute","on":true,"future":{"a":1}}"""))
    }

    @Test fun hello_reply_shape() {
        val ok = CtlProtocol.helloReply()
        assertEquals("hello", ok.getString("t")); assertEquals(1, ok.getInt("v")); assertEquals(1, ok.getInt("min")); assertEquals(1, ok.getInt("max"))
        assertFalse(ok.has("error"))
        assertEquals("version", CtlProtocol.helloReply("version").getString("error"))
    }

    @Test fun stats_json_has_exactly_the_protocol_fields() {
        val j = MicStats("live", "aaudio_mmap", 0, 28, 31, 2, 14, 0, 0.4234, 0, 2).toJson()
        val keys = j.keys().asSequence().toSet()
        assertEquals(setOf("t", "state", "out", "buffer_ms", "target_ms", "delay_ms", "underruns", "lost", "dropped", "level", "reopens", "mics"), keys)
        assertEquals("stats", j.getString("t")); assertEquals("live", j.getString("state")); assertEquals("aaudio_mmap", j.getString("out"))
        assertEquals(0, j.getInt("buffer_ms")); assertEquals(28, j.getInt("target_ms")); assertEquals(31, j.getInt("delay_ms"))
        assertEquals(2, j.getInt("underruns")); assertEquals(14, j.getLong("lost")); assertEquals(0, j.getLong("dropped"))
        assertEquals(0.42, j.getDouble("level"), 1e-9); assertEquals(0, j.getInt("reopens")); assertEquals(2, j.getInt("mics"))
    }

    @Test fun stats_level_is_clamped_to_0_1() {
        assertEquals(1.0, MicStats("live", "none", 0, 0, 0, 0, 0, 0, 3.0, 0, 1).toJson().getDouble("level"), 0.0)
        assertEquals(0.0, MicStats("live", "none", 0, 0, 0, 0, 0, 0, -1.0, 0, 1).toJson().getDouble("level"), 0.0)
    }

    @Test fun state_rules() {
        val s = 1_000_000_000L
        // 没收到过包
        assertEquals("silent", MicStates.of(5 * s, -1, false, false, false))
        // 2 秒内收到过：live；刚好 2 秒仍算 live，超过算 silent
        assertEquals("live", MicStates.of(5 * s, 4 * s, false, false, false))
        assertEquals("live", MicStates.of(5 * s, 3 * s, false, false, false))
        assertEquals("silent", MicStates.of(5 * s + 1, 3 * s, false, false, false))
        // 手机说的状态优先：静音、被打断（打断优先）
        assertEquals("muted", MicStates.of(5 * s, 4 * s, false, true, false))
        assertEquals("muted", MicStates.of(60 * s, 4 * s, false, true, false))
        assertEquals("interrupted", MicStates.of(5 * s, 4 * s, false, true, true))
        // 最近的包采样率不对
        assertEquals("bad_rate", MicStates.of(5 * s, 4 * s, true, false, false))
        assertEquals("silent", MicStates.of(9 * s, 4 * s, true, false, false))
    }
}
