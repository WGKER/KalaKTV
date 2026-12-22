package com.local.ktv

import com.kalaktv.tv.pan.PanEntry
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MergedSearchTest {
    private val table = File("src/main/assets/zh_tw2s.txt").readLines().filter { it.length >= 2 }.associate { it[0] to it[1] }
    private val simplify = { text: String -> text.map { table[it] ?: it }.joinToString("") }

    private fun official(id: String, title: String, singer: String?) =
        SongVersion(Song().apply { this.id = id; dbId = id; this.title = title; this.singer = singer }, CatalogGroup.OFFICIAL)
    private fun nas(id: Int, title: String, singer: String) =
        SongVersion(Song().apply { this.id = "nas:1:$id"; this.title = title; this.singer = singer; sourceFile = "video.mp4" }, CatalogGroup.NAS)
    private fun local(name: String) = SongVersion(Song.local("/sdcard/KTV/$name", name), CatalogGroup.LOCAL)
    private fun disk(name: String, group: CatalogGroup = CatalogGroup.QUARK) =
        SongVersion(CatalogSongs.disk(group.key, PanEntry("f-$name", name, false))!!, group)

    private fun list(query: String = "", vararg batches: List<SongVersion>) =
        MergedList(query, simplify).apply { batches.forEach { add(prepare(it, 0), 0) } }
    private fun MergedList.all() = rows(0, size)
    private fun merge(vararg songs: SongVersion) = list("", *songs.map { listOf(it) }.toTypedArray()).all()

    // ---- 是不是同一首 ----

    @Test fun sameSongFromAllSourcesIsOneRowWithLocalFirst() {
        val row = merge(official("1", "茉莉花", "民歌"), disk("民歌 - 茉莉花.mkv"), nas(1, "茉莉花", "民歌"), local("民歌 - 茉莉花.mkv")).single()
        assertEquals(listOf(CatalogGroup.LOCAL, CatalogGroup.NAS, CatalogGroup.QUARK, CatalogGroup.OFFICIAL), row.versions.map { it.source })
        assertEquals("默认", row.detail(row.default))
        assertEquals("曲库 · 要下载", row.detail(row.versions.last()))
    }

    @Test fun ignoresCaseWidthSpacesPunctuationAndTraditional() {
        assertEquals(1, merge(official("1", "Ｈello World", "S.H.E"), nas(1, "hello  world!", "s h e")).size)
        assertEquals(1, merge(official("1", "送别", "邓丽君"), local("鄧麗君 - 送別.mkv")).size)
    }

    @Test fun sameTitleDifferentSingersStaySeparate() {
        assertEquals(2, merge(official("1", "摇篮曲", "舒伯特"), nas(1, "摇篮曲", "勃拉姆斯")).size)
    }

    @Test fun singerOrderAndSeparatorsDoNotMatter() {
        assertEquals(1, merge(official("1", "歌", "甲、乙"), nas(1, "歌", "乙 / 甲"), local("甲 & 乙 - 歌.mkv"), nas(2, "歌", "乙 feat. 甲")).size)
        assertEquals("少一位歌手不是同一首", 2, merge(official("1", "歌", "甲、乙"), nas(1, "歌", "甲")).size)
    }

    @Test fun unknownSingerNeverMerges() {
        val rows = merge(official("1", "小星星", "儿歌"), local("小星星.mkv"), disk("小星星.mkv"), official("2", "小星星", null), official("3", "小星星", "未知歌手"))
        assertEquals(5, rows.size)
        assertTrue(rows.all { it.versions.size == 1 })
    }

    @Test fun differentPerformancesStaySeparate() {
        val rows = merge(official("1", "送别", "李叔同"), official("2", "送别(现场版)", "李叔同"), local("李叔同 - 送别 (伴奏).mkv"),
            disk("李叔同 - 送别（DJ版）.mp4"), disk("李叔同 - 送别 [童声 合唱].mp4"), nas(3, "送别 (Remix)", "李叔同"),
            disk("李叔同 - 送别 (粤语).mp4"), disk("李叔同 - 送别 Live.mp4"), disk("李叔同 - 送别 (Live 2004).mp4"), disk("李叔同 - 送别 (Live 2012).mp4"))
        assertEquals(10, rows.size)
        // 看得出差别：网盘文件的版本说明要出现在歌名里
        assertTrue(rows.any { it.default.song.title == "送别 (DJ版)" })
    }

    @Test fun sameVersionNoteMergesAcrossSpellings() {
        val row = merge(official("2", "送别(现场版)", "李叔同"), disk("李叔同 - 送别 (Live).mp4"), local("李叔同 - 送别【現場】.mkv")).single()
        assertEquals(3, row.versions.size)
    }

    @Test fun formatWordsAreNotVersions() {
        val row = merge(official("1", "送别", "李叔同"), disk("李叔同 - 送别 (MV) [1080P].mp4"), disk("李叔同 - 送别 (KTV版).mpg"), disk("李叔同 - 送别 (高清MV).mkv")).single()
        assertEquals(4, row.versions.size)
        assertEquals("送别", merge(disk("李叔同 - 送别 (MV) [1080P].mp4")).single().default.song.title)
        assertEquals("李叔同 - 送别 (KTV版)", row.detail(row.versions[1]))
    }

    @Test fun bracketsAfterSingerAreNotAVersion() {
        assertEquals(1, merge(official("1", "泡沫", "甲"), local("甲(A.B.C.) - 泡沫.mkv"), disk("甲(A.B.C.)-泡沫.mkv")).size)
    }

    @Test fun versionNoteBeforeTheTitleIsStillAVersion() {
        for (name in listOf("[伴奏]勃拉姆斯 - 摇篮曲", "(伴奏) 勃拉姆斯-摇篮曲", "【DJ版】勃拉姆斯 - 摇篮曲", "勃拉姆斯(伴奏) - 摇篮曲",
            "勃拉姆斯（純音樂） - 摇篮曲", "[Live 2004] 勃拉姆斯 - 摇篮曲", "03 - 勃拉姆斯(现场版)-摇篮曲", "勃拉姆斯-摇篮曲-国语-消音版")) {
            for (other in listOf(local("$name.mkv"), disk("$name.mkv"))) {
                val rows = merge(official("1", "摇篮曲", "勃拉姆斯"), other)
                assertEquals(name, 2, rows.size)
                val song = rows.single { it.default.source != CatalogGroup.OFFICIAL }.default.song
                assertEquals(name, "勃拉姆斯", song.singer)
                assertNotEquals("$name 要看得出差别", "摇篮曲", song.title)
            }
        }
        assertEquals("写在前面和后面是同一个版本", 1, merge(local("[伴奏]甲 - 歌.mkv"), disk("甲 - 歌 (伴奏).mkv"), disk("甲(伴奏) - 歌.mkv")).size)
    }

    @Test fun singerAliasIsNotAVersion() {
        for (name in listOf("邓紫棋(G.E.M.) - 泡沫", "邓紫棋(G.E.M.)-泡沫", "03 - 邓紫棋(G.E.M.) - 泡沫", "邓紫棋【GEM】 - 泡沫 [1080P]", "[4K]邓紫棋 - 泡沫", "【KTV】邓紫棋 - 泡沫")) {
            val row = merge(official("1", "泡沫", "邓紫棋"), local("$name.mkv"), disk("$name.mkv")).singleOrNull()
            assertNotNull(name, row)
            assertEquals(name, "泡沫", row!!.versions.first { it.source == CatalogGroup.QUARK }.song.title)
        }
        assertEquals("泡沫", Song.local("/x/a", "邓紫棋(G.E.M.) - 泡沫.mkv").title)
    }

    @Test fun meaningfulDigitsAndSymbolsKeepSongsApart() {
        for ((a, b) in listOf("Bad (Part 1)" to "Bad (Part 2)", "爱 (1)" to "爱 (2)", "歌(2)" to "歌", "3.14" to "314", "1.5" to "15",
            "7:00" to "700", "7：00" to "700", "1/2" to "12", "½" to "12", "C#" to "C", "100%" to "100", "1 2" to "12", "A&B" to "AB", "-1" to "1", "B♭" to "B")) {
            assertEquals("$a / $b", 2, merge(official("1", a, "甲"), official("2", b, "甲")).size)
        }
        assertEquals(2, merge(local("甲 - 歌(2).mkv"), local("甲 - 歌.mkv")).size)
        assertEquals("爱 (1)", disk("甲 - 爱 (1).mkv").song.title)
    }

    @Test fun ordinaryPunctuationStillMerges() {
        for ((a, b) in listOf("Hello, World!" to "hello world", "爱，不爱" to "爱不爱", "7：00" to "7:00", "1 - 2 - 3" to "1-2-3", "３.14" to "3.14",
            "Don't Cry" to "dont cry", "Ｃ＃" to "c#", "100 %" to "100%", "爱…" to "爱", "《送别》" to "送别", "No.1" to "No 1", "½" to "1/2")) {
            assertEquals("$a / $b", 1, merge(official("1", a, "甲"), official("2", b, "甲")).size)
        }
    }

    @Test fun rareCharactersAndSymbolsAreKeptApart() {
        assertEquals("扩展区汉字不能当成空白丢掉", 2, merge(official("1", "𠮷歌", "甲"), official("2", "𡈽歌", "甲")).size)
        assertEquals(2, merge(official("1", "?", "甲"), official("2", "!", "甲")).size)
        assertEquals(2, merge(official("1", "はと", "甲"), official("2", "ばと", "甲")).size)
    }

    // ---- 版本 ----

    @Test fun downloadedOfficialSongCountsOnceAsLocal() {
        val asOfficial = official("7", "送别", "李叔同")
        val asLocal = SongVersion(Song().apply { id = "7"; title = "送别"; singer = "李叔同"; path = "/x/7.ts" }, CatalogGroup.LOCAL)
        for (order in listOf(listOf(asOfficial, asLocal), listOf(asLocal, asOfficial))) {
            val row = merge(*order.toTypedArray()).single()
            assertEquals(listOf(CatalogGroup.LOCAL), row.versions.map { it.source })
            assertEquals("默认", row.detail(row.default))
        }
    }

    @Test fun equalPriorityKeepsFirstArrivalAsDefault() {
        val row = merge(disk("甲 - 歌.mp4", CatalogGroup.QUARK), disk("甲 - 歌.mkv", CatalogGroup.BAIDU)).single()
        assertEquals(CatalogGroup.QUARK, row.default.source)
    }

    @Test fun duplicatesInOneSourceCanBeToldApart() {
        val row = merge(official("1", "歌", "甲").also { it.song.language = "国语" }, official("2", "歌", "甲").also { it.song.language = "粤语" }).single()
        assertEquals(listOf("默认 · 国语 · 要下载", "粤语 · 要下载"), row.versions.map(row::detail))
        val a = SongVersion(Song.local("/a/import/甲 - 歌.mkv", "甲 - 歌.mkv"), CatalogGroup.LOCAL)
        val b = SongVersion(Song.local("/a/songs/甲 - 歌.mkv", "甲 - 歌.mkv"), CatalogGroup.LOCAL)
        val files = merge(a, b).single()
        assertEquals(listOf("默认 · import/甲 - 歌", "songs/甲 - 歌"), files.versions.map(files::detail))
    }

    private fun hot(id: String, title: String, lang: String, hot: Int) =
        official(id, title, "甲").also { it.song.language = lang; it.song.hotScore = hot }

    @Test fun officialVersionsSayWhatIsDifferentAndDropPlainDuplicates() {
        val row = merge(hot("1", "歌", "国语", 50), hot("2", "歌(HD)", "国语", 900), hot("3", "歌（hd）", "国语", 7), hot("4", "歌", "国语", 60)).single()
        assertEquals("一模一样的只留热度最高的", setOf("2", "4"), row.versions.map { it.id }.toSet())
        assertEquals(setOf("HD · 热度最高", "普通画质 · 要下载"),
            row.versions.map { row.detail(it).removePrefix("默认 · ") }.toSet())
        assertEquals("只剩一个就不用区分", listOf("默认 · 曲库 · 要下载"),
            merge(hot("1", "歌", "国语", 9), hot("2", "歌", "国语", 8)).single().let { one -> one.versions.map(one::detail) })
        assertEquals("放得下弹窗的一行", listOf("默认 · 粤语 · HD · 最热", "国语 · 普通画质"),
            merge(hot("1", "歌(HD)", "粤语", 9), hot("2", "歌", "国语", 8)).single().let { two -> two.versions.map(two::detail) })
        assertEquals(listOf("默认 · 粤语 · 热度最高", "国语 · 要下载"),
            merge(hot("1", "歌(HD)", "粤语", 9), hot("2", "歌(HD)", "国语", 8)).single().let { two -> two.versions.map(two::detail) })
    }

    @Test fun episodesBeforeTheDashStayApart() {
        fun rows(vararg titles: String) = merge(*titles.mapIndexed { i, t -> hot("$i", t, "粤语", 9 - i) }.toTypedArray()).size
        assertEquals(2, rows("抢伞(上)-双仙拜月亭(粤剧)", "抢伞(下)-双仙拜月亭(粤剧)"))
        assertEquals(3, rows("柳亭饯别(一)-林冲", "柳亭饯别(二)-林冲", "柳亭饯别(七)-林冲"))
        assertEquals(3, rows("某剧（上卷）-甲", "某剧（中卷）-甲", "某剧（下卷）-甲"))
        assertEquals(2, rows("某曲(其一)-甲", "某曲(其二)-甲"))
        assertEquals("同一集的重复条目还是只留一条", 1, rows("抢伞(上)-双仙拜月亭", "抢伞(上)-双仙拜月亭"))
    }

    @Test fun droppedDuplicateThatIsDownloadedStillShowsAsLocal() {
        val downloaded = SongVersion(Song().apply { id = "2"; dbId = "2"; title = "歌"; singer = "甲"; path = "/x/2.ts" }, CatalogGroup.LOCAL)
        for (order in listOf(listOf(hot("1", "歌", "国语", 9), hot("2", "歌", "国语", 8), downloaded), listOf(downloaded, hot("2", "歌", "国语", 8), hot("1", "歌", "国语", 9)))) {
            val row = merge(*order.toTypedArray()).single()
            assertEquals(listOf("2", "1"), row.versions.map { it.id })
            assertEquals(CatalogGroup.LOCAL, row.default.source)
        }
    }

    // ---- 歌名和歌手一起搜 ----

    private fun hits(query: String, title: String, singer: String, pinyinFull: String = "") = SearchWords(query, simplify).match(title, singer, pinyinFull)

    @Test fun everyWordMustHitTitleOrSinger() {
        for (q in listOf("晴天 周杰伦", "周杰伦 晴天", "周杰倫　晴天", "QT ZJL", "zjl qt", "晴天 zjl", "周杰伦 - 晴天", "晴 周杰伦"))
            assertTrue(q, hits(q, "晴天(HD)", "周杰伦"))
        assertFalse(hits("晴天 周杰伦", "晴天", "刘瑞琦"))
        assertFalse(hits("晴天 周杰伦", "七里香", "周杰伦"))
        assertFalse("只有一个词时不启用", hits("晴天", "晴天", "周杰伦"))
        assertTrue(hits("费玉清 千里之外 周杰伦", "千里之外", "周杰伦、费玉清"))
        assertTrue(hits("adele hello", "Hello", "Adele"))
        assertTrue(hits("hello qingtian", "晴天 Hello", "甲", "QINGTIANHELLO"))
        assertFalse("一个字母只看开头", hits("a b", "Cab", "丙"))
    }

    @Test fun indexedSongsUseTheSameRule() {
        fun song(title: String, artist: String) = com.kalaktv.tv.pan.PanSong("quark", "1", "x.mpg", "/", "", 1, title, artist,
            com.kalaktv.tv.pan.PinyinInitials.of(title), com.kalaktv.tv.pan.PinyinInitials.of(artist), "/")
        for (q in listOf("晴天 周杰伦", "周杰倫 晴天", "QT ZJL")) {
            assertTrue(q, SearchWords(q, simplify).matchIndexed(song("晴天", "周杰伦")))
            assertFalse(q, SearchWords(q, simplify).matchIndexed(song("晴天", "孙燕姿")))
        }
    }

    @Test fun wholeQueryRanksAboveSeparateWords() {
        val rows = list("Take On Me", listOf(official("1", "Me", "Take On"), official("2", "Take You Home On Me", "丙"), official("3", "Take On Me", "a-ha"),
            official("4", "Take On Me Again", "乙"))).all().map { it.default.song.title }
        assertEquals(listOf("Take On Me", "Take On Me Again", "Me", "Take You Home On Me"), rows)
        val mixed = list("晴天 周杰伦", listOf(official("1", "晴天娃娃", "周杰伦"), official("2", "晴天", "周杰伦"), official("3", "晴天周杰伦", "丁"))).all()
        assertEquals(listOf("晴天周杰伦", "晴天", "晴天娃娃"), mixed.map { it.default.song.title })
        val cover = list("雨爱 杨丞琳", listOf(official("1", "雨爱（Cover：杨丞琳）(HD)", "佚名"), official("2", "雨爱(HD)", "杨丞琳"))).all()
        assertEquals("杨丞琳", cover.first().default.song.singer)
        assertEquals("晴天", list("QT ZJL", listOf(official("1", "晴天娃娃", "周杰伦"), official("2", "晴天", "周杰伦"))).all().first().default.song.title)
    }

    // ---- 顺序 ----

    @Test fun exactThenPrefixThenSingerThenRest() {
        val titles = list("送别", listOf(official("1", "再送别一次", "甲"), official("2", "送别友人", "乙"), official("3", "山歌", "送别乐队"),
            official("4", "送别(伴奏)", "丙"), official("5", "送别", "丁"))).all().map { it.default.song.title }
        assertEquals(listOf("送别", "送别(伴奏)", "送别友人", "山歌", "再送别一次"), titles)
    }

    @Test fun initialsAndFullPinyinCountAsTitleMatch() {
        val songs = listOf(official("1", "松柏长青", "甲"), official("2", "送别", "乙"))
        assertEquals("送别", list("SB", songs).all().first().default.song.title)
        songs[1].song.pinyinFull = "SONGBIE"
        assertEquals("送别", list("songbie", songs).all().first().default.song.title)
    }

    @Test fun localFirstThenSourcesTakeTurnsInTheirOwnOrder() {
        val rows = list("", listOf(official("1", "热一", "甲"), official("2", "热二", "甲")), listOf(nas(1, "存一", "乙"), nas(2, "存二", "乙")),
            listOf(local("丙 - 本地.mkv"))).all()
        assertEquals(listOf("本地", "存一", "热一", "存二", "热二"), rows.map { it.default.song.title })
    }

    @Test fun exactOnlineBeatsPartialLocal() {
        assertEquals("送别", list("送别", listOf(local("甲 - 送别友人.mkv")), listOf(official("1", "送别", "乙"))).all().first().default.song.title)
    }

    // ---- 后到的来源 ----

    @Test fun lateSourceNeverMovesSeenRows() {
        val list = MergedList("送别", simplify)
        list.add(list.prepare(listOf(official("1", "送别友人", "甲"), official("2", "再送别", "乙"), official("3", "送别歌", "丙")), 0), 0)
        val before = list.all().map { it.key }
        list.add(list.prepare(listOf(local("丁 - 送别.mkv"), local("乙 - 再送别.mkv")), 0), 2)
        assertEquals("看过的两行不动", before.take(2), list.all().take(2).map { it.key })
        assertEquals("最匹配的排到没看过的最前面", "送别", list.all()[2].default.song.title)
        val merged = list.all().single { it.default.song.title == "再送别" }
        assertEquals("并进原来那行，默认改成本地", CatalogGroup.LOCAL, merged.default.source)
        assertEquals(2, merged.versions.size)
        assertEquals(4, list.size)
    }

    @Test fun rowKeyStaysWhenDefaultChanges() {
        val list = MergedList("", simplify)
        list.add(list.prepare(listOf(official("1", "送别", "李叔同")), 0), 0)
        val old = list.all().single()
        list.add(list.prepare(listOf(local("李叔同 - 送别.mkv")), 0), 1)
        assertEquals(old.key, list.all().single().key)
        assertNotEquals("内容变了，界面要重画", old.signature, list.all().single().signature)
        assertFalse("重复的一批不算变化", list.add(list.prepare(listOf(local("李叔同 - 送别.mkv")), 0), 1))
    }
}
