package com.local.ktv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialSongTest {
    private val path = "/storage/B2B6-18FD/KTV/周杰伦 - 晴天.mkv"
    private fun official(file: String) = Song().apply { id = "a03ed2f2-281f"; dbId = id; filename = file; title = "歌" }

    @Test fun `编号格式以真实曲库为准`() {
        for (ok in listOf("4100007", "8942402", "4119602_GpFr")) assertTrue(ok, OfficialSong.isMusicNo(ok))
        for (bad in listOf(null, "", "1989", "123456", path, "晴天", "7678785.ts", "4100007 ", "4119602_GpFr1", "４１００００７", "4100007&x=1", "a03ed2f2-281f-4615-8f9f-bca0c157b012"))
            assertFalse("$bad", OfficialSong.isMusicNo(bad))
    }

    @Test fun `只有官方曲库的歌有编号`() {
        assertEquals("4100007", OfficialSong.musicNo(official("4100007.ts")))
        assertEquals("4100064", OfficialSong.musicNo(official("4100064.mp3")))
        val local = Song.local(path, "周杰伦 - 晴天.mkv")
        val renamed = Song.local("/storage/x/4100007.ts", "4100007.ts").apply { filename = "4100007.ts" }
        val drive = official("4100007.ts").apply { sourceFile = "4100007.ts" }
        for (song in listOf(local, renamed, drive, official("晴天.ts"))) {
            assertNull(OfficialSong.musicNo(song))
            assertFalse(OfficialSong.canDownload(song))
        }
        // 存进已点再取出来，判断不变；旧版本留下的假地址也不算数
        assertFalse(OfficialSong.canDownload(Song.fromJson(local.apply { downloadUrl = "http://dl.example/fake.ts" }.toJson())))
        assertTrue(OfficialSong.canDownload(Song.fromJson(official("4100007.ts").toJson())))
        assertTrue("自定义曲库用自己的地址", OfficialSong.canDownload(Song.remote(JSONObject("""{"id":"x","url":"http://a/b.mp4"}"""))))
    }

    @Test fun `取址底层拦下不是官方格式的编号`() {
        val asked = ArrayList<String>()
        SongUrlResolver.install { asked += it; null }
        assertNull(SongUrlResolver.resolve(path))
        assertNull(SongApiClient.getSongDownloadUrl(path))
        assertTrue("一个请求都不能发: $asked", asked.isEmpty())

        val host = "http://w.w345.my/music/do.php?appid=1&musicno="
        assertTrue(OfficialSong.allowsRequest("${host}4100007&token=t"))
        assertTrue(OfficialSong.allowsRequest("http://w.w345.my/i.php?appid=1&token=t"))
        assertFalse(OfficialSong.allowsRequest("$host$path&token=t"))
        assertFalse(OfficialSong.allowsRequest("$host%E6%99%B4%E5%A4%A9&token=t"))
        assertFalse(OfficialSong.allowsRequest("${host}4100007&musicno=晴天"))
    }

    @Test fun `日志只认官方编号`() {
        assertEquals("4100007", MiliLog.songNo("4100007"))
        assertEquals("-", MiliLog.songNo("1989"))
        assertEquals("http://w.w345.my/music/do.php musicno=4100007", MiliLog.safeUrl("http://w.w345.my/music/do.php?musicno=4100007&token=t"))
        assertEquals("http://w.w345.my/music/do.php", MiliLog.safeUrl("http://w.w345.my/music/do.php?musicno=$path&token=t"))
    }
}
