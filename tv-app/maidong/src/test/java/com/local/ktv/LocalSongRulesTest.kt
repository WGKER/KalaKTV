package com.local.ktv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class LocalSongRulesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun file(path: String, size: Long): File = File(folder.root, path).apply {
        parentFile!!.mkdirs()
        RandomAccessFile(this, "rw").use { it.setLength(size) }
    }

    @Test fun `U 盘没挂上和文件没了要分开`() {
        val storage = folder.root
        fun missing(path: String) = SongFileValidator.onMissingVolume("${storage.path}/$path", storage)
        assertTrue(missing("AE00-1BEE/KTV/周杰伦 - 晴天.mkv"))
        File(storage, "AE00-1BEE").mkdirs()          // 卸载后可能留下空的挂载点
        assertTrue(missing("AE00-1BEE/KTV/周杰伦 - 晴天.mkv"))
        file("AE00-1BEE/KTV/别的歌.mkv", 10)
        assertFalse(missing("AE00-1BEE/KTV/周杰伦 - 晴天.mkv"))
        assertFalse(missing("emulated/0/MaidongKTV/songs/没了.mkv"))
        assertFalse(SongFileValidator.onMissingVolume(null, storage))
    }

    @Test fun `文件名按歌手减号歌名解析`() {
        fun parsed(name: String) = Song.local("/x/$name", name).let { it.singer to it.title }
        assertEquals("Taylor Swift" to "Lover", parsed("Taylor Swift - Lover.mp4"))
        assertEquals("周杰伦" to "七里香", parsed("周杰伦 - 七里香.mkv"))
        assertEquals("周杰伦" to "七里香", parsed("周杰伦-七里香.mkv"))
        // 以第一个分隔符为准
        assertEquals("刀郎" to "花妖 - 现场", parsed("刀郎 - 花妖 - 现场.mp4"))
        assertEquals("本地歌曲" to "Spider-Man", parsed("Spider-Man.mp4"))
        assertEquals("本地歌曲" to "男人KTV", parsed("03 - 男人KTV.flac"))
        // 版本留在歌名里，原唱和伴奏分得开
        assertEquals("刀郎" to "花妖 (伴奏)", parsed("刀郎 - 花妖 (伴奏).mp3"))
    }

    @Test fun `本地歌曲的歌名和歌手首字母都能搜到`() {
        val song = Song.local("/x/a.mp4", "周杰伦 - 七里香.mp4")
        assertTrue(song.pinyin!!, "qlx" in song.pinyin!!)
        assertTrue(song.pinyin!!, "zjl" in song.pinyin!!)
        val english = Song.local("/x/b.mp4", "Taylor Swift - Love Story.mp4")
        assertTrue(english.pinyin!!, "ls" in english.pinyin!!.split(" "))
        assertTrue(english.pinyin!!, "ts" in english.pinyin!!.split(" "))
    }

    @Test fun `用户的歌只挡残缺文件和非媒体文件`() {
        assertTrue(SongFileValidator.inspect(file("songs/a.mp4", 64 * 1024)).valid)
        assertTrue(SongFileValidator.meetsSizeRule(file("KTV/a.ts", 200_000)))
        assertFalse(SongFileValidator.meetsSizeRule(file("songs/tiny.mp4", 64 * 1024 - 1)))
        assertFalse(SongFileValidator.meetsSizeRule(file("songs/a.txt", 200_000)))
    }

    private val oldRoot = AppPaths.baseDir
    @org.junit.Before fun useTempRoot() { AppPaths.baseDir = folder.root }
    @org.junit.After fun restoreRoot() { AppPaths.baseDir = oldRoot }

    @Test fun `只有下载目录里按编号命名的文件才算官方下载`() {
        for (name in listOf("4100007.ts", "4119602_GpFr.ts", "7584156.kls", "4100064.mp3")) {
            val mine = file("video/cloud-song/$name", SongFileValidator.MIN_VALID_FILE_SIZE - 1)
            assertTrue(name, SongFileValidator.isOfficialDownload(mine))
            assertFalse("官方下载仍按 6MB 拦短预览", SongFileValidator.meetsSizeRule(mine))
            assertFalse(SongFileValidator.inspect(mine).valid)
        }
        assertTrue("路径里绕一圈也认得", SongFileValidator.isOfficialDownload(File(folder.root, "import/../video/cloud-song/4100007.ts").also { it.parentFile!!.parentFile!!.parentFile!!.mkdirs(); File(folder.root, "import").mkdirs() }))
        for (name in listOf("甲 - 我的歌.mp3", "说明.txt", "封面.jpg", "4100007.lrc", "1989.mp3", "20240101.mp4", "4100007 (1).ts", "4100007.ts.bak", "41000071.ts"))
            assertFalse(name, SongFileValidator.isOfficialDownload(file("video/cloud-song/$name", 200_000)))
        assertFalse("子目录不是应用建的", SongFileValidator.isOfficialDownload(file("video/cloud-song/旧歌/4100007.ts", 200_000)))
        assertTrue(SongFileValidator.isOfficialPartial(file("video/cloud-song/4100007.ts.download", 1)))
        assertTrue(SongFileValidator.isOfficialPartial(file("video/cloud-song/4100007.ts.download.decrypted", 1)))
        assertFalse(SongFileValidator.isOfficialPartial(file("video/cloud-song/我的歌.mp4.download", 1)))
    }

    @Test fun `用户放在 cloud-song 开头目录里的歌按用户的歌对待`() {
        for (path in listOf("import/cloud-song旧歌/甲 - 短歌.mkv", "KTV/cloud-song/4100007.ts", "cloud-song0001/4100007.ts")) {
            val mine = file(path, 200_000)
            assertFalse(path, SongFileValidator.isOfficialDownload(mine))
            assertTrue(path, SongFileValidator.meetsSizeRule(mine))
            assertTrue(path, SongFileValidator.inspect(mine).valid)
        }
    }

    @Test fun `扫描跳过隐藏文件和附属音轨`() {
        assertTrue(SongLibrary.isSong(file("usb/歌.mp4", 100_000)))
        assertTrue(SongLibrary.isSong(file("usb/歌.mp3", 100_000)))
        assertFalse(SongLibrary.isSong(file("usb/._歌.mp4", 100_000)))
        assertFalse(SongLibrary.isSong(file("usb/歌.original.mp3", 100_000)))
        assertFalse(SongLibrary.isSong(file("usb/歌.accompany.m4a", 100_000)))
        assertFalse(SongLibrary.isSong(file("usb/残.mp4", 10)))
    }

    @Test fun `伴唱和关闭自动全屏重启后仍在，没选过时保持默认`() {
        val state = File(folder.root, "state.json")
        KtvStore(state).let {
            it.load()
            assertTrue(it.originalVocal)
            assertEquals(30, it.autoFullscreenSeconds)
            it.originalVocal = false
            it.autoFullscreenSeconds = 0
            it.save()
        }
        KtvStore(state).let {
            it.load()
            assertFalse(it.originalVocal)
            assertEquals(0, it.autoFullscreenSeconds)
        }
    }

    @Test fun `用户的 muse 目录绝对不删`() {
        fun dir(name: String) = File(folder.root, name).apply { mkdirs() }
        val mine = dir("mine")
        File(mine, "我的歌.mp3").writeText("x")
        AppPaths.removeNativeLegacyLogDirectory(mine, existedBefore = true)
        AppPaths.removeNativeLegacyLogDirectory(mine, existedBefore = false)
        assertTrue(File(mine, "我的歌.mp3").exists())
        val emptyButMine = dir("empty-mine")
        AppPaths.removeNativeLegacyLogDirectory(emptyButMine, existedBefore = true)
        assertTrue(emptyButMine.exists())
        val created = dir("created")
        AppPaths.removeNativeLegacyLogDirectory(created, existedBefore = false)
        assertFalse(created.exists())
    }

    @Test fun `均衡器频段标签`() {
        assertEquals(
            listOf("60", "230", "910", "1K", "3.6K", "14K", "31.3", "1K"),
            listOf(60f, 230f, 910f, 1000f, 3600f, 14000f, 31.25f, 999.96f).map(KtvEqualizer::bandLabel),
        )
    }
}
