package com.local.ktv

import com.local.ktv.AppUpdateManager.Check
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URL

class AppUpdateTest {
    @get:Rule val folder = TemporaryFolder()

    private fun asset(name: String, url: String = "https://github.com/dl/$name", digest: String? = null) =
        """{"name":"$name","browser_download_url":"$url","size":123,"digest":${digest?.let { "\"$it\"" }}}"""

    private fun release(tag: String, vararg assets: String) =
        """{"tag_name":"$tag","name":null,"body":null,"assets":[${assets.joinToString(",")}]}"""

    @Test fun `版本比较`() {
        assertTrue(AppUpdateManager.compareVersions("1.11.0", "1.10.13-local-diag") > 0)
        assertEquals(0, AppUpdateManager.compareVersions("v1.11", "1.11.0"))
        assertTrue(AppUpdateManager.compareVersions("1.9.9", "1.11.0") < 0)
    }

    @Test fun `只取电视包，不拿手机麦的`() {
        val check = AppUpdateManager.parseRelease(release(
            "v1.12.0", asset("kalaktv-mic-1.12.0.apk"), asset("kalaktv-tv-1.12.0.txt"),
            asset("kalaktv-tv-1.12.0.apk", digest = "sha256:ab"),
        ), "1.11.0") as Check.Available
        assertEquals("kalaktv-tv-1.12.0.apk", check.release.apkName)
        assertEquals("sha256:ab", check.release.digest)
        assertEquals("KalaKTV 1.12.0", check.release.title)
        assertEquals("", check.release.notes)
    }

    @Test fun `没有新版、没有电视包、非 HTTPS 附件`() {
        val tv = asset("kalaktv-tv.apk")
        assertEquals(Check.UpToDate, AppUpdateManager.parseRelease(release("v1.11.0", tv), "1.11.0"))
        assertEquals(Check.UpToDate, AppUpdateManager.parseRelease(release("v2.0.0", asset("kalaktv-mic.apk")), "1.11.0"))
        assertEquals(Check.UpToDate,
            AppUpdateManager.parseRelease(release("v2.0.0", asset("kalaktv-tv.apk", "http://x/kalaktv-tv.apk")), "1.11.0"))
        assertEquals("", (AppUpdateManager.parseRelease(release("v2.0.0", tv), "1.11.0") as Check.Available).release.digest)
    }

    @Test fun `大小和校验值`() {
        val file = folder.newFile("a.apk").apply { writeText("abc") }
        val good = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertNull(AppUpdateManager.fileProblem(file, 3, good))
        assertNull(AppUpdateManager.fileProblem(file, 0, good.uppercase()))
        for (missing in listOf("", "sha256:", "abc")) assertTrue("U 盘" in AppUpdateManager.fileProblem(file, 3, missing)!!)
        assertNotNull(AppUpdateManager.fileProblem(file, 4, good))
        assertNotNull(AppUpdateManager.fileProblem(file, 3, good.dropLast(1) + "0"))
        assertNotNull(AppUpdateManager.fileProblem(file, 3, "md5:900150983cd24fb0"))
    }

    @Test fun `跳转后也必须是 HTTPS`() {
        val from = URL("https://github.com/a")
        assertEquals("https://github.com/b", HttpsFetch.redirect(from, "/b").toString())
        assertThrows(IllegalArgumentException::class.java) { HttpsFetch.redirect(from, "http://evil/a.apk") }
        assertThrows(IllegalArgumentException::class.java) { HttpsFetch.redirect(from, null) }
    }

    @Test fun `自动检查一天一次`() {
        val day = 24 * 3600_000L
        assertTrue(AppUpdateManager.dueForAutoCheck(0L, 0L, 10 * day))
        assertTrue(!AppUpdateManager.dueForAutoCheck(10 * day, 0L, 10 * day + day - 1))
        assertTrue(AppUpdateManager.dueForAutoCheck(10 * day, 0L, 11 * day))
        assertTrue(AppUpdateManager.dueForAutoCheck(10 * day, 0L, 9 * day))
        // 没查成：当天还会再试，但不马上重试
        val minute = 60_000L
        assertTrue(!AppUpdateManager.dueForAutoCheck(0L, 10 * day, 10 * day + 29 * minute))
        assertTrue(AppUpdateManager.dueForAutoCheck(0L, 10 * day, 10 * day + 30 * minute))
    }
}
