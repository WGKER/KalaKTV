package com.local.ktv

import com.kalaktv.tv.pan.PanEntry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogSongsTest {
    private val file = PanEntry("17", "歌手 - 测试歌曲.mp4", false, path = "/歌/测试.mp4", shareFidToken = "secret")

    @Test fun sameNameDoesNotMergeDrivesOrLocal() {
        val a = CatalogSongs.disk("baidu", file)!!
        val b = CatalogSongs.disk("quark", file)!!
        assertNotEquals(a, b)
        assertNotEquals(b, Song().apply { title = b.title; singer = b.singer })
        val saved = a.toJson()
        assertFalse(saved.toString().contains("secret"))
        val restored = Song.fromJson(saved)
        assertEquals(a, restored)
        assertEquals(file.path, restored.sourcePath)
        assertEquals(file.name, restored.sourceFile)
        assertNull(CatalogSongs.item(restored, 3, null).media)
    }

    @Test fun skipsDirectoriesDocumentsAndUnavailableSongs() {
        assertNull(CatalogSongs.disk("baidu", file.copy(isDir = true)))
        assertNull(CatalogSongs.disk("quark", file.copy(name = "歌曲.pdf")))
        assertNull(CatalogSongs.nas(JSONObject("""{"id":1,"title":"歌","status":"ready","ready":false}"""), "http://nas"))
        assertNull(CatalogSongs.nas(JSONObject("""{"id":1,"title":"歌","status":"processing"}"""), "http://nas"))
    }

    @Test fun nasMediaAndIdentitySurviveQueueRestore() {
        val song = CatalogSongs.nas(JSONObject("""{"id":7,"title":"歌","status":"ready","has_video":false}"""), "http://nas")!!
        val restored = Song.fromJson(song.toJson())
        val item = CatalogSongs.item(restored, 9, "http://nas")
        assertFalse(item.hasLyrics)
        assertNull(item.media!!.video)
        assertEquals("/media/7/audio.m4a", item.media.audio)
        assertThrows(IllegalStateException::class.java) { CatalogSongs.item(restored, 9, "http://another") }
    }
}
