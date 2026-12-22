package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferPrefsTest {
    private class MemStore(var raw: String? = null) : KeyValueStore {
        override fun getString(key: String) = raw
        override fun putString(key: String, value: String) { raw = value }
    }

    @Test fun default_is_auto_and_nothing_is_stored_for_unknown_ids() {
        val s = MemStore(); val p = BufferPrefs(s)
        assertEquals(0, p.get("p_new")); assertEquals(0, p.peek("p_new"))
        assertEquals(null, s.raw)
    }

    @Test fun set_get_and_persist_across_instances() {
        val s = MemStore(); val p = BufferPrefs(s)
        assertTrue(p.set("p_a", 40)); assertTrue(p.set("p_b", 120))
        assertEquals(40, p.get("p_a")); assertEquals(120, p.get("p_b"))
        val p2 = BufferPrefs(s)
        assertEquals(40, p2.peek("p_a")); assertEquals(120, p2.peek("p_b"))
    }

    @Test fun invalid_values_and_ids_are_rejected_and_change_nothing() {
        val p = BufferPrefs(MemStore())
        p.set("a", 50)
        for (bad in listOf(-10, 10, 15, 125, 130, 1000)) assertFalse("$bad", p.set("a", bad))
        assertFalse(p.set("bad;id", 30)); assertFalse(p.set("bad=id", 30)); assertFalse(p.set("", 30)); assertFalse(p.set("a b", 30))
        assertEquals(50, p.peek("a"))
        assertEquals(listOf("a"), p.ids())
    }

    @Test fun zero_means_auto_and_frees_the_slot() {
        val p = BufferPrefs(MemStore())
        p.set("a", 50); p.set("a", 0)
        assertEquals(0, p.peek("a")); assertTrue(p.ids().isEmpty())
    }

    @Test fun at_most_32_ids_and_the_least_recently_used_goes_first() {
        val p = BufferPrefs(MemStore())
        for (i in 1..32) p.set("id$i", 20)
        assertEquals(32, p.ids().size)
        p.get("id1")                       // id1 刚被套用过，id2 成了最久没用的
        p.set("id33", 30)
        assertEquals(32, p.ids().size)
        assertEquals("id2 被淘汰", 0, p.peek("id2"))
        assertEquals(20, p.peek("id1")); assertEquals(30, p.peek("id33")); assertEquals(20, p.peek("id3"))
        // 被设置也算用
        p.set("id3", 40); p.set("id34", 50)
        assertEquals("id4 是现在最久没用的", 0, p.peek("id4")); assertEquals(40, p.peek("id3"))
        assertEquals(32, p.ids().size)
    }

    @Test fun eviction_order_survives_a_restart() {
        val s = MemStore(); val p = BufferPrefs(s)
        for (i in 1..32) p.set("id$i", 20)
        p.get("id1")
        val p2 = BufferPrefs(s)
        p2.set("new", 30)
        assertEquals(0, p2.peek("id2")); assertEquals(20, p2.peek("id1"))
    }

    @Test fun corrupt_storage_is_ignored_piecewise() {
        val s = MemStore("a=40;;junk;b=abc;c=15;d=60;=30;e=999999999999;f=0;bad id=30")
        val p = BufferPrefs(s)
        assertEquals(listOf("a", "d"), p.ids())
        assertEquals(40, p.peek("a")); assertEquals(60, p.peek("d"))
    }

    @Test fun oversized_storage_is_trimmed_on_load() {
        val raw = (1..50).joinToString(";") { "id$it=20" }
        val p = BufferPrefs(MemStore(raw))
        assertEquals(32, p.ids().size)
        assertEquals("留下的是最近的", 0, p.peek("id18")); assertEquals(20, p.peek("id19")); assertEquals(20, p.peek("id50"))
    }

    @Test fun get_of_known_id_counts_as_use_but_peek_does_not() {
        val p = BufferPrefs(MemStore(), maxIds = 2)
        p.set("a", 20); p.set("b", 30)
        p.peek("a")
        p.set("c", 40)
        assertEquals("peek 不算用，a 被淘汰", 0, p.peek("a"))
        p.get("b"); p.set("d", 50)
        assertEquals(30, p.peek("b")); assertEquals(0, p.peek("c"))
    }
}
