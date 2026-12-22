package com.local.ktv

/** 取消一次来源请求：网络调用、数据库查询把自己的取消动作挂上来。 */
internal class SearchCancel {
    private var hooks: MutableList<() -> Unit>? = ArrayList()
    val cancelled: Boolean @Synchronized get() = hooks == null

    fun onCancel(hook: () -> Unit) {
        val late = synchronized(this) { hooks?.add(hook) == null }
        if (late) hook()
    }

    fun cancel() {
        val run = synchronized(this) { hooks.also { hooks = null } } ?: return
        run.forEach { runCatching(it) }
    }

    /** 当前线程正在为哪次搜索干活。 */
    companion object { val current = ThreadLocal<SearchCancel?>() }
}

/** 一个来源返回的一批。[count] 是这批占来源多少个位置（过滤掉的也算），[note] 是要告诉用户的状况。 */
internal class SourceBatch(
    val versions: List<SongVersion>, val count: Int, val hasMore: Boolean, val note: String = "",
)

/**
 * 一次搜索：同时问所有来源，谁先回来先并进 [MergedList]。电视快搜和每部手机各持有一个。
 * 只有前面看得到的行不够时才向来源要下一批，所以不知道去重后的总数，只知道后面还有没有。
 */
internal class SearchSession(
    val query: String,
    sources: List<CatalogGroup>,
    simplify: (String) -> String,
    private val submit: (CatalogGroup, Runnable) -> Unit,
    private val fetch: (CatalogGroup, Int, Int) -> SourceBatch,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onChange: (SearchSession) -> Unit = {},
) {
    private class Source(val id: CatalogGroup) {
        var offset = 0
        var started = false
        var done = false
        var failed = false
        var note = ""
        var running: SearchCancel? = null
        val open get() = !done && !failed
    }

    class View(
        val rows: List<MergedSong>, val from: Int, val size: Int,
        /** 还有来源在找，或者还有没取完的。 */
        val complete: Boolean, val searching: Boolean, val notice: String, val rev: Int,
    ) {
        val hasNext get() = size > from + rows.size
    }

    private val list = MergedList(query, simplify)
    private val sources = sources.map(::Source)
    private var wanted = 0
    private var shown = 0
    private var firstShownAt = -1L
    private var held = false
    private var paused = false
    private var closed = false
    private var rev = 0

    /** 保证前 [count] 行够用，不够就向还有剩余的来源要下一批。 */
    fun want(count: Int) {
        synchronized(this) { wanted = maxOf(wanted, count) }
        pump()
    }

    /** 焦点进了列表，或翻了页：已经显示的行从此不再挪动。 */
    @Synchronized fun hold() { held = true }

    @Synchronized fun view(from: Int, to: Int): View {
        val rows = list.rows(from, to)
        if (rows.isNotEmpty()) {
            if (firstShownAt < 0) firstShownAt = clock()
            shown = maxOf(shown, from + rows.size)
            if (from > 0) held = true
        }
        return View(rows, from, list.size, sources.none { it.open }, sources.any { it.running != null }, notice(), rev)
    }

    /** 一行小字：正在找谁、谁没连上。没什么可说时为空。 */
    private fun notice(): String {
        val pending = sources.filter { it.running != null }.joinToString("、") { it.id.label }
        val failed = sources.filter { it.failed }.joinToString("、") { it.id.label }
        return listOf(
            if (pending.isEmpty()) "" else "正在找 $pending…",
            if (failed.isEmpty()) "" else "$failed 没连上",
            sources.map { it.note }.filter { it.isNotEmpty() }.joinToString(" · "),
        ).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** 等到比 [known] 新的结果、全部找完或超时。给手机的长轮询用。 */
    fun awaitChange(known: Int, timeoutMs: Long) {
        val end = System.nanoTime() / 1_000_000 + timeoutMs
        synchronized(this) {
            while (rev == known && !closed && sources.any { it.running != null }) {
                val left = end - System.nanoTime() / 1_000_000
                if (left <= 0) return
                (this as Object).wait(left)
            }
        }
    }

    /** 某个来源刚就绪（官方曲库、本地扫描完成）：只重新问它，已有的行和焦点不动。 */
    fun restart(source: CatalogGroup) {
        val old = synchronized(this) {
            val s = sources.firstOrNull { it.id == source } ?: return
            s.offset = 0; s.started = false; s.done = false; s.failed = false; s.note = ""
            s.running.also { s.running = null }
        }
        old?.cancel()
        pump()
    }

    /** 退到后台：停掉在途请求，回来接着要没要到的那一批。 */
    fun pause() = stop { paused = true }
    fun resume() { synchronized(this) { paused = false }; pump() }
    fun close() = stop { closed = true }

    private fun stop(mark: () -> Unit) {
        val running = synchronized(this) {
            mark()
            (this as Object).notifyAll()
            sources.mapNotNull { s -> s.running.also { s.running = null } }
        }
        running.forEach(SearchCancel::cancel)
    }

    private fun pump() {
        val jobs = synchronized(this) {
            if (paused || closed) return
            sources.filter { it.running == null && it.open && (!it.started || list.size < wanted) }
                .map { it to SearchCancel().also { cancel -> it.running = cancel } }
        }
        jobs.forEach { (source, cancel) ->
            runCatching { submit(source.id) { run(source, cancel) } }.onFailure { finish(source, cancel, null, emptyList()) }
        }
    }

    private fun run(source: Source, cancel: SearchCancel) {
        if (cancel.cancelled) return
        SearchCancel.current.set(cancel)
        // 在锁外读 offset 是安全的：同一来源同一时刻只有一个任务，重启会换掉 cancel。
        val offset = synchronized(this) { source.offset }
        val batch = try { runCatching { fetch(source.id, offset, chunk(source.id)) }.getOrNull() }
            finally { SearchCancel.current.remove() }
        finish(source, cancel, batch, if (batch == null || cancel.cancelled) emptyList() else list.prepare(batch.versions, offset))
    }

    private fun finish(source: Source, cancel: SearchCancel, batch: SourceBatch?, items: List<MergedList.Prepared>) {
        synchronized(this) {
            if (closed || source.running !== cancel) return
            source.running = null
            source.started = true
            if (batch == null) source.failed = true
            else {
                source.offset += batch.count
                source.done = !batch.hasMore || batch.count == 0
                source.note = batch.note
                val still = held || firstShownAt >= 0 && clock() - firstShownAt >= SETTLE_MS
                list.add(items, if (still) shown else 0)
            }
            rev++
            (this as Object).notifyAll()
        }
        onChange(this)
        pump()
    }

    companion object {
        /** 第一批显示后的这段时间里，几乎同时回来的来源还能一起排序；再往后看过的行就不动了。 */
        const val SETTLE_MS = 400L

        /** 网盘一次搜索固定返回 50 条候选，按 50 取可以少发一次同样的请求。 */
        private fun chunk(source: CatalogGroup) = if (source == CatalogGroup.BAIDU || source == CatalogGroup.QUARK) 50 else 30
    }
}
