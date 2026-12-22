package com.local.ktv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RollingLogTest {
    @get:Rule val folder = TemporaryFolder()

    private fun size() = folder.root.listFiles().orEmpty().sumOf(File::length)

    @Test fun `总量不超过上限，丢最旧的`() {
        val log = RollingLog(folder.root, 4096)
        repeat(1000) { log.append("第 $it 条 " + "x".repeat(40)) }
        assertTrue(size().toString(), size() <= 4096)
        val text = log.readAll()
        assertTrue("第 999 条" in text)
        assertTrue("第 0 条" !in text)
        // 旧文件在前
        assertTrue(text.indexOf("第 998 条") < text.indexOf("第 999 条"))
    }

    @Test fun `超长的一行也不会撑破上限`() {
        val log = RollingLog(folder.root, 4096)
        repeat(5) { log.append("y".repeat(10_000)) }
        assertTrue(size() <= 4096)
    }

    @Test fun `下次启动还读得到`() {
        RollingLog(folder.root, 4096).append("崩溃前")
        assertEquals("崩溃前\n", RollingLog(folder.root, 4096).readAll())
    }

    @Test fun `日志里的歌曲编号和接口地址`() {
        assertEquals("7678785", MiliLog.songNo("7678785"))
        assertEquals("-", MiliLog.songNo("/storage/emulated/0/MaidongKTV/songs/周杰伦 - 晴天.mp4"))
        assertEquals("-", MiliLog.songNo(null))
        assertEquals("http://h.example/music/do.php musicno=7678785",
            MiliLog.safeUrl("http://h.example/music/do.php?device=aa&token=bb&musicno=7678785&sign=cc"))
    }
}
