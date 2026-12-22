package com.local.ktv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class ProblemReportTest {
    private fun clean(text: String, secrets: List<String> = emptyList()) = ProblemReport.sanitize(text, secrets)

    private fun assertGone(input: String, vararg leaked: String, secrets: List<String> = emptyList()) {
        val output = clean(input, secrets)
        leaked.forEach { assertFalse("$it 还在: $output", output.contains(it, ignoreCase = true)) }
    }

    @Test fun `地址、MAC、设备号`() {
        assertGone("NET connect to 192.168.1.20:8000 failed", "192.168", "8000")
        assertGone("failed to connect to nas.home.lan/10.0.0.3", "10.0.0.3", "nas.home.lan")
        assertGone("ip=fe80::1c2b:3dff:fe4e:5f60%wlan0 end", "fe80", "5f60")
        assertGone("v6 2408:8207:1234:abcd:1:2:3:4", "2408:8207", "abcd")
        assertGone("hw 08:00:27:de:ed:4f / 08-00-27-DE-ED-4F", "27:de", "27-DE")
        assertGone("device=080027deed4f_2d7bb4a7d7f8", "080027deed4f", "2d7bb4a7d7f8")
        assertGone("sn=ABC123XYZ androidid: 9f3a serialno=R58N", "ABC123XYZ", "9f3a", "R58N")
    }

    @Test fun `令牌、Cookie、查询参数`() {
        assertGone("Cookie: muse-portal-connector=s%3Aabc; BDUSS=zzz", "s%3Aabc", "zzz")
        assertGone("set muse-portal-connector=s%3Aqqq123", "qqq123")
        assertGone("Authorization: Bearer eyJhbGciOi.payload.sig", "eyJhbGciOi", "payload")
        assertGone("token=abcd1234efgh&sign=ffff00", "abcd1234efgh", "ffff00")
        assertGone("""{"access_token":"tok-998877","pwd":"x9y8"}""", "tok-998877", "x9y8")
        val url = clean("HTTP-403 GET https://pan.baidu.com/api/list?dir=%2F%E6%AD%8C&bdstoken=aaa")
        assertEquals("HTTP-403 GET https://pan.baidu.com/…", url)
        assertGone("x" + "Ab1".repeat(20), "Ab1Ab1")
    }

    @Test fun `NAS 地址和网盘账号、文件`() {
        assertGone("GET http://mynas.example.org:8000/media/12/video.mp4", "mynas", "/media/")
        assertGone("Unable to resolve host \"mynas.example.org\"", "mynas")
        assertGone("打开 mynas.example.org 失败", "mynas", secrets = listOf("mynas.example.org"))
        assertGone("play quark:0f3a9c song=baidu:881234 nas:-12345:77", "0f3a9c", "881234", "-12345")
        assertGone("account=someone@example.com phone 13800138000 username: xiaoming",
            "someone@example.com", "13800138000", "xiaoming")
    }

    @Test fun `路径和文件名里的歌名`() {
        assertGone("open failed /storage/emulated/0/MaidongKTV/songs/周杰伦 - 晴天.mp4 (ENOENT)", "周杰伦", "晴天")
        assertGone("java.io.FileNotFoundException: /sdcard/KTV/Taylor Swift - Lover: open failed", "Taylor", "Lover")
        assertGone("2026-12-22 10:00:00.000 ERROR DL-FAIL id=- 无法保存 周杰伦 - 晴天.ts", "周杰伦", "晴天")
        assertGone("content://media/external/歌曲/晴天", "晴天")
        assertGone("title=晴天 keyword=zjl", "晴天", "zjl")
    }

    @Test fun `JSON、主机名、少见格式、昵称`() {
        assertGone("""收到 {"title":"晴天","singer" : "周杰伦","name":"七里香"}""", "晴天", "周杰伦", "七里香")
        assertGone("""{\"title\":\"晴天\"}""", "晴天")
        assertGone("Hostname nas.home.lan not verified: certificate: sha256/abc DN: CN=nas.home.lan subjectAltNames: [nas.home.lan]", "home.lan")
        assertGone("Hostname 'nas.home.lan' was not verified", "home.lan")
        assertGone("java.net.UnknownHostException: nas.home.lan", "home.lan")
        assertGone("RAW-ERR UnknownHostException: nas.home.lan 第2次", "home.lan")
        assertGone("open /storage/1A2B-3C4D/KTV/周杰伦 - 晴天 (EP版).ape", "晴天", "周杰伦", "EP版")
        assertGone("open /storage/1A2B-3C4D/KTV/周杰伦 - 晴天 (EPIC).rmvb failed", "晴天", "EPIC")
        assertGone("DL-ERR 周杰伦 - 晴天.ape", "晴天")
        assertGone("DL-ERR 周杰伦 - 晴天.rmvb", "晴天")
        assertGone("nick_name: 小明同学 ptoken=ab12 user=xiaoming nickname=小 明 end=1", "小明", "ab12", "xiaoming", "小 明")
        assertEquals("open failed: <路径> (ENOENT)", clean("open failed: /storage/emulated/0/a b (ENOENT)"))
    }

    @Test fun `地址里带歌名和空格时，问号后面整段去掉`() {
        assertGone("JS [KtvApi] Token error: http://w.w345.my, Illegal character in query at index 215: " +
            "http://w.w345.my/music/do.php?appid=d4ee&device=0215ea000000_2d7b&musicno=/storage/AAAA-1111/KTV/周杰伦 - 晴天&resolution=720&token=tkv9&sign=ff00",
            "晴天", "周杰伦", "0215ea", "tkv9", "ff00", "AAAA")
        assertEquals("JS Token error: http://w.w345.my, timeout", clean("JS Token error: http://w.w345.my, timeout"))
        val once = clean("HTTP-403 GET http://w.w345.my/music/do.php?token=tok /storage/a/b.mkv Unable to resolve host \"x.lan\"")
        assertEquals("重复脱敏结果不变", once, clean(once))
    }

    @Test fun `排查要用的内容保留`() {
        assertEquals("Failed to connect to mconn.cherryonline.cn/<IP>",
            clean("Failed to connect to mconn.cherryonline.cn/120.79.213.181:443"))
        val line = "2026-12-22 10:11:12.345 ERROR PLAY-ERR id=7678785 what=1 extra=-1004 local"
        assertEquals(line, clean(line))
        val stack = "\tat com.local.ktv.MainActivity.play(MainActivity.kt:4675)"
        assertEquals(stack, clean(stack))
        assertEquals("ver=1.11.0 free=3.20GB dbMB=965", clean("ver=1.11.0 free=3.20GB dbMB=965"))
        val state = clean("2026-12-22 10:11:12.345 INFO STORAGE root=/storage/emulated/0/MaidongKTV writable=true")
        assertEquals("2026-12-22 10:11:12.345 INFO STORAGE root=<路径> writable=true", state)
        assertEquals("2026-12-22 10:11:12.345 WARN DL-ERR <文件>",
            clean("2026-12-22 10:11:12.345 WARN DL-ERR 晴天.mp4"))
    }

    private val info = "应用版本：1.11.0（66）\n机型：TCL TV"
    private fun body(url: String) = URLDecoder.decode(url.substringAfter("&body="), "UTF-8")

    @Test fun `短内容整个放进链接`() {
        val link = ProblemReport.issueLink("a/b", "没声音\n第二行", info, "2026 ERROR 出错了")
        assertFalse(link.truncated)
        assertTrue(link.url.startsWith("https://github.com/a/b/issues/new?title="))
        assertTrue("没声音" in body(link.url) && "出错了" in body(link.url))
    }

    @Test fun `太长时只带摘要和最近的错误，链接不超过 6000`() {
        val log = (1..2000).joinToString("\n") {
            "2026-12-22 10:00:00.000 ${if (it % 2 == 0) "ERROR" else "INFO"} 第${it}条 取址失败"
        }
        for (description in listOf("黑屏", "很长的描述".repeat(400), "")) {
            val link = ProblemReport.issueLink("a/b", description, info, log)
            assertTrue(link.truncated)
            assertTrue(link.url.length.toString(), link.url.length <= ProblemReport.MAX_LINK)
            val text = body(link.url)
            assertTrue(info in text)
            assertTrue("完整日志已复制" in text)
            assertTrue("第2000条" in text)
            assertFalse("第1999条" in text)
        }
    }

    @Test fun `报告总长放得进 GitHub 正文`() {
        val report = ProblemReport.report(info, (1..20_000).joinToString("\n") { "第${it}条" })
        assertTrue(report.length <= ProblemReport.MAX_REPORT)
        assertTrue(report.startsWith(info) && report.endsWith("第20000条"))
    }
}
