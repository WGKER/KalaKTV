package com.local.ktv

import com.local.ktv.BackgroundHold.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundHoldTest {
    private val hold = BackgroundHold<String>()

    @Test fun `前台不拦`() {
        assertFalse(hold.defer(Action.Next(true)))
        assertNull(hold.leave())
    }

    @Test fun `回来接着放离开时的那首`() {
        hold.enter(Action.Play("甲", 42_000, playing = false))
        assertTrue(hold.active)
        assertEquals(Action.Play("甲", 42_000, false), hold.leave())
        assertFalse(hold.active)
        assertNull(hold.leave())
    }

    @Test fun `重复进入后台不覆盖现场`() {
        assertTrue(hold.enter(Action.Play("甲", 42_000)))
        assertFalse(hold.enter(null))
        assertEquals(Action.Play("甲", 42_000), hold.leave())
    }

    @Test fun `后台播完的换歌留到回来再做`() {
        hold.enter(Action.Play("甲", 200_000))
        assertTrue(hold.defer(Action.Next(true)))
        assertEquals(Action.Next(true), hold.leave())
    }

    @Test fun `后台下载好的点歌优先于离开时的随机歌`() {
        hold.enter(Action.Play("随机", 9_000))
        hold.defer(Action.Play("点的"))
        assertEquals(Action.Play("点的"), hold.leave())
    }

    @Test fun `随机续播不顶掉已有的歌`() {
        hold.enter(Action.Play("甲", 1))
        assertTrue(hold.defer(Action.Random))
        assertEquals(Action.Play("甲", 1), hold.leave())
        hold.enter(null)
        hold.defer(Action.Random)
        assertEquals(Action.Random, hold.leave())
    }

    @Test fun `上一轮的动作不带到下一轮`() {
        hold.enter(Action.Play("甲", 1))
        hold.leave()
        hold.enter(null)
        assertNull(hold.leave())
    }
}
