package com.local.ktv

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SearchSessionTest {
    /** 任务先存着，由测试决定谁先回来。 */
    private val jobs = ArrayList<Pair<CatalogGroup, Runnable>>()
    private val asked = ArrayList<Pair<CatalogGroup, Int>>()
    private val failing = HashSet<CatalogGroup>()
    private var now = 0L
    private var changes = 0

    private fun song(source: CatalogGroup, title: String, singer: String = "甲") =
        SongVersion(Song().apply { id = "${source.key}:$title:$singer"; this.title = title; this.singer = singer }, source)

    private fun session(data: Map<CatalogGroup, List<SongVersion>>, query: String = "") = SearchSession(
        query, CatalogGroup.entries, { it },
        submit = { source, task -> jobs += source to task },
        fetch = { source, offset, size ->
            asked += source to offset
            if (source in failing) error("断了")
            val all = data[source].orEmpty()
            SourceBatch(all.drop(offset).take(size), size, offset + size < all.size)
        },
        clock = { now }, onChange = { changes++ },
    )

    private fun arrive(vararg sources: CatalogGroup) = sources.forEach { source ->
        jobs.first { it.first == source }.also(jobs::remove).second.run()
    }
    private fun arriveAll() { while (jobs.isNotEmpty()) jobs.removeAt(0).second.run() }

    @Test fun asksEverySourceAtOnceAndShowsWhoeverIsFirst() {
        val s = session(mapOf(CatalogGroup.LOCAL to listOf(song(CatalogGroup.LOCAL, "a"))))
        s.want(12)
        assertEquals(CatalogGroup.entries.toSet(), jobs.map { it.first }.toSet())
        arrive(CatalogGroup.LOCAL)
        val view = s.view(0, 6)
        assertEquals(1, view.rows.size)
        assertTrue(view.searching)
        assertEquals("正在找 官方、百度、夸克、NAS…", view.notice)
        assertFalse(view.complete)
    }

    @Test fun oneFailingSourceDoesNotAffectOthers() {
        failing += CatalogGroup.NAS
        val s = session(mapOf(CatalogGroup.OFFICIAL to listOf(song(CatalogGroup.OFFICIAL, "a"))))
        s.want(12)
        arriveAll()
        val view = s.view(0, 6)
        assertEquals(1, view.rows.size)
        assertEquals("NAS 没连上", view.notice)
        assertTrue(view.complete)
        s.want(100)
        assertTrue("失败的来源不会被反复重试", jobs.isEmpty())
    }

    @Test fun rejectedTaskCountsAsFailure() {
        val s = SearchSession("", listOf(CatalogGroup.NAS), { it }, { _, _ -> error("线程池已关") }, { _, _, _ -> error("不会执行") })
        s.want(6)
        assertEquals("NAS 没连上", s.view(0, 6).notice)
    }

    @Test fun pagingAcrossSourcesNeverRepeatsOrDrops() {
        // 官方 95 首，NAS 40 首，其中 20 首同名同歌手。
        val official = (0 until 95).map { song(CatalogGroup.OFFICIAL, "歌$it") }
        val nas = (75 until 115).map { song(CatalogGroup.NAS, "歌$it") }
        val s = session(mapOf(CatalogGroup.OFFICIAL to official, CatalogGroup.NAS to nas))
        val seen = ArrayList<String>()
        var page = 0
        while (true) {
            s.want((page + 2) * 6)
            arriveAll()
            val view = s.view(page * 6, page * 6 + 6)
            seen += view.rows.map { it.key }
            if (!view.hasNext) { assertTrue(view.complete); assertEquals(115, view.size); break }
            page++
        }
        assertEquals(115, seen.size)
        assertEquals(115, seen.toSet().size)
        assertEquals("往回翻，内容和当时看到的一样", seen.take(6), s.view(0, 6).rows.map { it.key })
    }

    @Test fun onlyFetchesMoreWhenNeeded() {
        val s = session(mapOf(CatalogGroup.OFFICIAL to (0 until 95).map { song(CatalogGroup.OFFICIAL, "歌$it") }))
        s.want(12)
        arriveAll()
        assertEquals(listOf(0), asked.filter { it.first == CatalogGroup.OFFICIAL }.map { it.second })
        s.want(36)
        arriveAll()
        assertEquals(listOf(0, 30), asked.filter { it.first == CatalogGroup.OFFICIAL }.map { it.second })
        assertEquals("已取完的来源不再问", 1, asked.count { it.first == CatalogGroup.LOCAL })
    }

    @Test fun batchWithOnlyDuplicatesKeepsFetching() {
        val same = (0 until 60).map { SongVersion(Song().apply { id = "o$it"; title = "同一首"; singer = "甲" }, CatalogGroup.OFFICIAL) }
        val s = session(mapOf(CatalogGroup.OFFICIAL to same + song(CatalogGroup.OFFICIAL, "另一首")))
        s.want(2)
        arriveAll()
        assertEquals(2, s.view(0, 6).rows.size)
    }

    @Test fun almostSimultaneousSourcesAreSortedTogether() {
        val s = session(mapOf(CatalogGroup.OFFICIAL to listOf(song(CatalogGroup.OFFICIAL, "热歌")), CatalogGroup.LOCAL to listOf(song(CatalogGroup.LOCAL, "本地歌"))))
        s.want(12)
        arrive(CatalogGroup.OFFICIAL); s.view(0, 6)
        now += SearchSession.SETTLE_MS - 1
        arrive(CatalogGroup.LOCAL)
        assertEquals("本地歌", s.view(0, 6).rows[0].default.song.title)
    }

    @Test fun lateSourceAppendsBelowSeenRows() {
        for (focused in listOf(false, true)) {
            jobs.clear(); now = 0
            val s = session(mapOf(CatalogGroup.OFFICIAL to listOf(song(CatalogGroup.OFFICIAL, "热歌")), CatalogGroup.LOCAL to listOf(song(CatalogGroup.LOCAL, "本地歌"))))
            s.want(12)
            arrive(CatalogGroup.OFFICIAL); s.view(0, 6)
            if (focused) s.hold() else now += SearchSession.SETTLE_MS
            arrive(CatalogGroup.LOCAL)
            assertEquals(listOf("热歌", "本地歌"), s.view(0, 6).rows.map { it.default.song.title })
        }
    }

    @Test fun closeCancelsRunningRequestsAndIgnoresLateResults() {
        val s = session(mapOf(CatalogGroup.LOCAL to listOf(song(CatalogGroup.LOCAL, "a"))))
        s.want(12)
        s.close()
        arriveAll()
        assertTrue("取消后不再真的去问", asked.isEmpty())
        assertEquals(0, changes)
        assertEquals(0, s.view(0, 6).rows.size)
    }

    @Test fun cancelReachesARequestAlreadyInFlight() {
        val started = CountDownLatch(1); val released = CountDownLatch(1)
        val s = SearchSession("", listOf(CatalogGroup.NAS), { it }, { _, task -> thread { task.run() } }, { _, _, _ ->
            SearchCancel.current.get()!!.onCancel(released::countDown)
            started.countDown()
            check(released.await(5, TimeUnit.SECONDS))
            SourceBatch(emptyList(), 0, false)
        })
        s.want(6)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        s.close()
        assertEquals("在途请求收到取消", 0L, released.count)
    }

    @Test fun pauseThenResumeContinuesFromTheSamePlace() {
        val s = session(mapOf(CatalogGroup.LOCAL to listOf(song(CatalogGroup.LOCAL, "a")), CatalogGroup.NAS to listOf(song(CatalogGroup.NAS, "b"))))
        s.want(12)
        arrive(CatalogGroup.LOCAL)
        s.pause()
        arriveAll()
        assertEquals("后台期间没有新请求", listOf(CatalogGroup.LOCAL), asked.map { it.first })
        s.resume()
        arriveAll()
        assertEquals(listOf("a", "b"), s.view(0, 6).rows.map { it.default.song.title })
        assertEquals("已回来的来源不重问", 1, asked.count { it.first == CatalogGroup.LOCAL })
    }

    @Test fun restartingOneSourceKeepsExistingRows() {
        val data = mutableMapOf(CatalogGroup.LOCAL to listOf(song(CatalogGroup.LOCAL, "a")))
        val s = session(data)
        s.want(12); arriveAll(); s.view(0, 6); s.hold()
        data[CatalogGroup.OFFICIAL] = listOf(song(CatalogGroup.OFFICIAL, "a"), song(CatalogGroup.OFFICIAL, "c"))
        s.restart(CatalogGroup.OFFICIAL)
        arriveAll()
        val rows = s.view(0, 6).rows
        assertEquals(listOf("a", "c"), rows.map { it.default.song.title })
        assertEquals(2, rows[0].versions.size)
    }

    @Test fun waitReturnsOnNewResultsOrWhenDone() {
        val s = session(mapOf(CatalogGroup.LOCAL to listOf(song(CatalogGroup.LOCAL, "a"))))
        s.want(12)
        val rev = s.view(0, 6).rev
        thread { Thread.sleep(50); arrive(CatalogGroup.LOCAL) }
        val t = System.nanoTime()
        s.awaitChange(rev, 5000)
        assertTrue(System.nanoTime() - t < 3_000_000_000L)
        assertEquals(1, s.view(0, 6).rows.size)
        arriveAll()
        s.awaitChange(s.view(0, 6).rev, 5000) // 全部找完，立即返回
    }
}
