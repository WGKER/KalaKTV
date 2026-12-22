package com.kalaktv.tv.pan

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

/** 一个歌曲目录：[dirId] 是网盘里的目录标识（夸克 fid，百度路径），[path] 是给人看的路径（“/KTV/国语”）。 */
data class PanSongDir(val driveId: String, val dirId: String, val path: String) {
    val key: String get() = "$driveId:$dirId"

    /** 同一网盘里，本目录是不是 [other] 的祖先（不含相等）。 */
    fun isAncestorOf(other: PanSongDir): Boolean {
        if (driveId != other.driveId) return false
        val a = PanSongIndex.normPath(path)
        val b = PanSongIndex.normPath(other.path)
        if (a == b) return false
        return a == "/" || b.startsWith("$a/")
    }

    fun samePlace(other: PanSongDir): Boolean =
        driveId == other.driveId && (dirId == other.dirId || PanSongIndex.normPath(path) == PanSongIndex.normPath(other.path))
}

/**
 * 索引里的一首歌。[dirPath] 是文件所在目录的显示路径；[entryPath] 是重建 [PanEntry] 时要的 path
 * （夸克是父目录 fid，百度是完整路径），[root] 是它属于哪个歌曲目录（[PanSongDir.key]）。
 * [version] 是括号里的版本词（原唱 / 伴奏 / MV…，没有为空）。
 * 首字母有两种：[titleInitials] 字母整词连写（`takeonme`），[titleWords] 按词取首字母（`tom`），和前者相同时为空。
 * 多个歌手（显示为“A / B”）时 [artistInitials] / [artistWords] 是各歌手的首字母用“|”连起来，任一歌手前缀命中都算。
 * 排序键在构造时（扫描 / 加载的后台线程上）就切好，查询时不再切。
 */
data class PanSong(
    val driveId: String,
    val fileId: String,
    val name: String,
    val dirPath: String,
    val entryPath: String,
    val size: Long,
    val title: String,
    val artist: String,
    val titleInitials: String,
    val artistInitials: String,
    val root: String,
    val version: String = "",
    val titleWords: String = "",
    val artistWords: String = "",
) {
    val displayPath: String get() = PanSongIndex.join(dirPath, name)
    fun toEntry(): PanEntry = PanEntry(id = fileId, name = name, isDir = false, size = size, path = entryPath)

    internal val titleKey: NaturalOrder.Key = NaturalOrder.key(title)
    internal val artistKey: NaturalOrder.Key = NaturalOrder.key(artist)
    /** 各歌手的两种首字母（去重、去空）。 */
    internal val artistAlts: List<String> = (artistInitials.split('|') + artistWords.split('|')).filter { it.isNotEmpty() }.distinct()

    companion object {
        fun of(driveId: String, entry: PanEntry, dirPath: String, root: String): PanSong {
            val p = PanSongName.parse(entry.name)
            val ti = PinyinInitials.of(p.title)
            val names = if (p.artist.isEmpty()) emptyList() else p.artist.split(PanSongName.ARTIST_SEP)
            val ai = names.joinToString("|") { PinyinInitials.of(it) }
            val aw = names.joinToString("|") { PinyinInitials.words(it) }
            return PanSong(
                driveId, entry.id, entry.name, dirPath, entry.path, entry.size, p.title, p.artist, ti, ai, root,
                p.version, PinyinInitials.words(p.title).takeIf { it != ti }.orEmpty(), aw.takeIf { it != ai }.orEmpty(),
            )
        }

        /** 歌名 → 歌手 → 路径（同名同歌手的不同版本按文件名排）。 */
        internal val ORDER = Comparator<PanSong> { a, b ->
            var c = a.titleKey.compareTo(b.titleKey)
            if (c == 0) c = a.artistKey.compareTo(b.artistKey)
            if (c == 0) c = a.dirPath.compareTo(b.dirPath)
            if (c == 0) c = a.name.compareTo(b.name)
            c
        }
    }
}

/**
 * 网盘歌曲本机索引（单机模式下搜索页的“网盘”段）：
 * 用户指定歌曲目录，后台递归扫描，只记媒体文件；查询按拼音首字母，全在本机，不调网盘搜索接口。
 *
 * - 目录配置存 [dir]/dirs.json，索引存 [dir]/index.json，重启后直接加载。
 * - 扫描同一时间只跑一次；跑的时候又被叫一次，跑完再补一遍。
 * - 扫描按歌曲目录逐个替换：一个目录扫完才换掉它的旧条目；扫的过程中新扫到的条目立刻并进搜索结果，
 *   这个目录失败（网络、登录过期、超上限）时旧条目保留（并上这次已扫到的）。没登录的网盘整个跳过，旧条目保留。
 *
 * [exec] 是后台执行器（测试里传同步执行）；[now] 是时钟。
 */
class PanSongIndex(
    private val dir: File,
    drive: (String) -> PanDrive?,
    private val exec: (Runnable) -> Unit = defaultExecutor(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class AddResult { ADDED, DUPLICATE, CONTAINED }
    data class Added(val result: AddResult, val by: PanSongDir? = null, val absorbed: List<PanSongDir> = emptyList())

    data class Progress(val scanned: Int, val current: String?)
    data class Stats(val lastScanAt: Long, val total: Int, val noArtist: Int, val truncated: Boolean)

    /** 网盘查找：进程级单例在 Activity 重建（新 Ktv）时换成新的 [PanManager]。 */
    @Volatile var drive: (String) -> PanDrive? = drive

    private val lock = Any()
    private var dirs: List<PanSongDir> = emptyList()
    /** 已提交的条目，按歌曲目录分桶。 */
    private val committed = LinkedHashMap<String, List<PanSong>>()
    /** 正在扫的歌曲目录和这次新扫到、旧桶里还没有的条目（已经可搜）。 */
    private var partialRoot: String? = null
    private val partialNew = ArrayList<PanSong>()
    private var partialOldIds: Set<String> = emptySet()

    @Volatile var loaded = false
        private set
    @Volatile private var running = false
    private var again = false
    @Volatile private var scanned = 0
    @Volatile private var current: String? = null
    @Volatile private var lastScanAt = 0L
    @Volatile private var truncated = false
    @Volatile private var sawTruncated = false
    /** 最近一次扫描是否一个目录都没成功（开机网络没好之类）：调度方据此短间隔重试。 */
    @Volatile var lastScanFailed = false
        private set

    init {
        dirs = readDirs()
        exec(Runnable { loadIndex() })
    }

    // ---- 目录配置 ----

    fun dirs(): List<PanSongDir> = synchronized(lock) { dirs }

    /**
     * 加一个歌曲目录。已在列表里 → [AddResult.DUPLICATE]；是某个已选目录的后代 → [AddResult.CONTAINED]（不加）；
     * 是已选目录的祖先 → 去掉那些后代，它们的旧条目并进新目录，等重扫。不自动开始扫描（调用方决定）。
     */
    fun addDir(d: PanSongDir): Added = synchronized(lock) {
        dirs.firstOrNull { it.samePlace(d) }?.let { return Added(AddResult.DUPLICATE, it) }
        dirs.firstOrNull { it.isAncestorOf(d) }?.let { return Added(AddResult.CONTAINED, it) }
        val absorbed = dirs.filter { d.isAncestorOf(it) }
        dirs = dirs.filterNot { it in absorbed } + d
        val moved = absorbed.flatMap { a -> committed.remove(a.key).orEmpty() }.map { it.copy(root = d.key) }
        if (moved.isNotEmpty()) committed[d.key] = moved
        if (partialRoot != null && absorbed.any { it.key == partialRoot }) dropPartial()
        writeDirs()
        if (absorbed.isNotEmpty()) exec(Runnable { saveIndex() })     // 后代的条目改挂到新目录名下，马上落盘
        Added(AddResult.ADDED, absorbed = absorbed)
    }

    /** 移除一个歌曲目录，它的条目直接从索引里删掉。 */
    fun removeDir(d: PanSongDir) {
        synchronized(lock) {
            dirs = dirs.filterNot { it.key == d.key }
            committed.remove(d.key)
            if (partialRoot == d.key) dropPartial()
            writeDirs()
        }
        exec(Runnable { saveIndex() })
    }

    fun isSelected(driveId: String, path: String): Boolean = synchronized(lock) {
        dirs.any { it.driveId == driveId && normPath(it.path) == normPath(path) }
    }

    /** 每个歌曲目录现在可搜的歌数（含扫描中已扫到的）。 */
    fun count(d: PanSongDir): Int = synchronized(lock) {
        committed[d.key].orEmpty().size + (if (partialRoot == d.key) partialNew.size else 0)
    }

    // ---- 状态 ----

    val scanning: Boolean get() = running
    fun progress(): Progress = Progress(scanned, current)
    fun stats(): Stats = synchronized(lock) {
        val all = allLocked()
        Stats(lastScanAt, all.size, all.count { it.artist.isEmpty() }, truncated)
    }

    // 旧搜索页仍可能持有已移除目录里的歌曲。点歌前按当前索引核对文件。
    fun allowsFile(driveId: String, fileId: String, path: String): Boolean = synchronized(lock) {
        if (dirs.isEmpty()) return true
        forEachLocked { if (it.driveId == driveId && it.fileId == fileId && it.entryPath == path) return true }
        false
    }

    // ---- 查询 ----

    /**
     * [q] 为小写字母数字串。命中：歌名首字母以 q 开头 > 歌名首字母包含 q > 歌手首字母以 q 开头；同级按歌名自然序。
     * 首字母两种形式（字母连写 / 按词）任一命中都算。没登录的网盘的条目不出（还留在索引里，重新登录就回来）。
     * 返回前 [limit] 条和总数；只排前 [limit] 条（有界堆选出，不全量排序），排序键是预先切好的。
     */
    fun search(
        q: String, limit: Int = Int.MAX_VALUE, driveId: String? = null,
        singerOnly: Boolean = false, browse: Boolean = false, artistFilter: ((String) -> Boolean)? = null,
        /** 歌名和歌手放在一起判断，用来支持“歌名 歌手”这样的几个词。 */
        matchesSong: ((PanSong) -> Boolean)? = null,
        matchesText: ((String) -> Boolean)? = null,
    ): Pair<List<PanSong>, Int> {
        val key = q.lowercase(Locale.ROOT)
        if ((!browse && key.isEmpty()) || limit <= 0) return emptyList<PanSong>() to 0
        val on = HashMap<String, Boolean>()
        fun loggedIn(id: String) = on.getOrPut(id) { runCatching { drive(id)?.isLoggedIn() == true }.getOrDefault(false) }
        val t0 = ArrayList<PanSong>(); val t1 = ArrayList<PanSong>(); val t2 = ArrayList<PanSong>()
        synchronized(lock) {
            forEachLocked { s ->
                if (driveId != null && s.driveId != driveId) return@forEachLocked
                if (artistFilter != null && !artistFilter(s.artist)) return@forEachLocked
                val tier = when {
                    key.isEmpty() -> t0
                    singerOnly -> if (s.artistAlts.any { it.startsWith(key) } || matchesText?.invoke(s.artist) == true) t2 else null
                    s.titleInitials.startsWith(key) || (s.titleWords.isNotEmpty() && s.titleWords.startsWith(key)) -> t0
                    s.titleInitials.contains(key) || (s.titleWords.isNotEmpty() && s.titleWords.contains(key)) -> t1
                    matchesText?.invoke(s.title) == true -> t1
                    s.artistAlts.any { it.startsWith(key) } || matchesText?.invoke(s.artist) == true -> t2
                    matchesSong?.invoke(s) == true -> t2
                    else -> null
                }
                if (tier != null && loggedIn(s.driveId)) tier += s
            }
        }
        val total = t0.size + t1.size + t2.size
        val out = ArrayList<PanSong>(minOf(total, limit))
        for (tier in listOf(t0, t1, t2)) {
            val need = limit - out.size
            if (need <= 0) break
            out.addAll(smallest(tier, need))
        }
        return out to total
    }

    /** [list] 里按 [PanSong.ORDER] 最小的 [k] 条（有序）。k 远小于 n 时用有界大顶堆，O(n log k)。 */
    private fun smallest(list: MutableList<PanSong>, k: Int): List<PanSong> {
        if (list.size <= k || k >= 256) {
            list.sortWith(PanSong.ORDER)
            return if (list.size <= k) list else list.subList(0, k)
        }
        val heap = java.util.PriorityQueue(k + 1, PanSong.ORDER.reversed())
        for (s in list) {
            if (heap.size < k) heap.add(s)
            else if (PanSong.ORDER.compare(s, heap.peek()) < 0) { heap.poll(); heap.add(s) }
        }
        return heap.toMutableList().apply { sortWith(PanSong.ORDER) }
    }

    /** 已提交的 + 正在扫、目录还在的部分结果。 */
    private inline fun forEachLocked(f: (PanSong) -> Unit) {
        for (v in committed.values) for (s in v) f(s)
        val pr = partialRoot
        if (pr != null && dirs.any { it.key == pr }) for (s in partialNew) f(s)
    }

    private fun allLocked(): List<PanSong> {
        val out = ArrayList<PanSong>()
        forEachLocked { out += it }
        return out
    }

    // ---- 扫描 ----

    /** 开始扫描（后台）。正在扫时只记一笔，扫完再来一遍。没有目录时什么也不做。 */
    fun scan() {
        synchronized(lock) {
            if (dirs.isEmpty()) return
            if (running) { again = true; return }
            running = true
        }
        exec(Runnable {
            try {
                while (true) {
                    synchronized(lock) { again = false }
                    runScan()
                    synchronized(lock) { if (!again) { running = false; current = null; return@Runnable } }
                }
            } catch (t: Throwable) {
                // 不往线程池抛（抛出去只会换个线程，状态还卡在“扫描中”）：记日志、复位
                runCatching { android.util.Log.e("PanSongIndex", "扫描出错", t) }
                synchronized(lock) { running = false; current = null; dropPartial() }
            }
        })
    }

    private fun runScan() {
        if (!loaded) loadIndex()
        scanned = 0
        sawTruncated = false
        var budget = MAX_FILES
        var hitLimit = false
        var attempted = false
        var anyOk = false
        for (root in dirs()) {
            val d = drive(root.driveId) ?: continue
            if (!runCatching { d.isLoggedIn() }.getOrDefault(false)) continue      // 没登录：保留旧条目
            if (budget <= 0) { hitLimit = true; break }
            // 检查“还在不在”和挂上 partialRoot 在同一个锁块里，免得中间被移除
            val still = synchronized(lock) {
                if (dirs.none { it.key == root.key }) false else {
                    partialRoot = root.key
                    partialNew.clear()
                    partialOldIds = committed[root.key].orEmpty().mapTo(HashSet()) { it.fileId }
                    true
                }
            }
            if (!still) continue
            attempted = true
            val found = ArrayList<PanSong>()
            val ok = scanRoot(d, root, found, budget)
            budget -= found.size
            if (ok) anyOk = true
            if (!ok && budget <= 0) hitLimit = true
            synchronized(lock) {
                if (dirs.any { it.key == root.key } && partialRoot == root.key) {
                    committed[root.key] = if (ok) found else {
                        val old = committed[root.key].orEmpty()
                        val ids = old.mapTo(HashSet()) { it.fileId }
                        old + found.filter { it.fileId !in ids }
                    }
                }
                dropPartial()
            }
            saveIndex()
        }
        if (!attempted) return      // 一个目录都没扫（网盘都没登录）：不算扫过
        // 全部失败（开机网络没好）：不记扫描时间，调度方 10 分钟后重试；有一个成功就算扫过
        lastScanFailed = !anyOk
        if (!anyOk) return
        synchronized(lock) {
            lastScanAt = now()
            truncated = hitLimit || sawTruncated
        }
        saveIndex()
    }

    /** 按层（先浅后深）扫一个歌曲目录；全部扫完返回 true，有一层失败或到了上限返回 false。 */
    private fun scanRoot(d: PanDrive, root: PanSongDir, found: MutableList<PanSong>, budget: Int): Boolean {
        val queue = ArrayDeque<Triple<String, String, Int>>()
        queue.add(Triple(root.dirId, normPath(root.path), 0))
        var ok = true
        while (queue.isNotEmpty()) {
            val (id, path, depth) = queue.removeFirst()
            current = "${driveLabel(root.driveId)} $path"
            val listing = try { d.listDir(id) } catch (e: Exception) { ok = false; continue }
            if (listing.truncated) sawTruncated = true      // 单个目录太大、只取到前面一部分：照常提交，记一笔
            val batch = ArrayList<PanSong>()
            for (e in listing) {
                if (e.isDir) {
                    // 超过深度上限的不再往下（每次都一样，不算失败）
                    if (depth < MAX_DEPTH) queue.add(Triple(if (d.id == PanShare.BAIDU) e.path.ifEmpty { join(path, e.name) } else e.id, join(path, e.name), depth + 1))
                } else if (PanMediaFilter.isMedia(e.name)) {
                    if (found.size + batch.size >= budget) { ok = false; break }
                    batch += PanSong.of(root.driveId, e, path, root.key)
                }
            }
            found.addAll(batch)
            scanned += batch.size
            synchronized(lock) {
                if (partialRoot == root.key) batch.filterTo(partialNew) { it.fileId !in partialOldIds }
            }
            if (found.size >= budget) return false
        }
        return ok
    }

    private fun dropPartial() {
        partialRoot = null
        partialNew.clear()
        partialOldIds = emptySet()
    }

    // ---- 持久化 ----

    private val dirsFile get() = File(dir, "dirs.json")
    private val indexFile get() = File(dir, "index.json")

    private fun readDirs(): List<PanSongDir> = runCatching {
        val f = dirsFile
        if (!f.isFile) return emptyList()
        val a = JSONArray(f.readText())
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            PanSongDir(o.optString("drive"), o.optString("id"), o.optString("path"))
        }
    }.getOrDefault(emptyList())

    private fun writeDirs() {
        val a = JSONArray()
        dirs.forEach { a.put(JSONObject().put("drive", it.driveId).put("id", it.dirId).put("path", it.path)) }
        writeAtomic(dirsFile, a.toString())
    }

    private fun loadIndex() {
        if (loaded) return
        runCatching {
            val f = indexFile
            if (f.isFile) {
                val o = JSONObject(f.readText())
                val buckets = LinkedHashMap<String, List<PanSong>>()
                val arr = o.optJSONArray("songs") ?: JSONArray()
                val fmt = o.optInt("fmt", 1)
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val song = if (fmt >= FORMAT) PanSong(
                        s.optString("d"), s.optString("i"), s.optString("n"), s.optString("p"), s.optString("e"),
                        s.optLong("s"), s.optString("t"), s.optString("a"), s.optString("ti"), s.optString("ai"), s.optString("r"),
                        s.optString("v"), s.optString("tw"), s.optString("aw"),
                    ) else PanSong.of(      // 旧格式（解析规则变过）：按文件名重新解析
                        s.optString("d"), PanEntry(s.optString("i"), s.optString("n"), false, s.optLong("s"), s.optString("e")),
                        s.optString("p"), s.optString("r"),
                    )
                    buckets[song.root] = (buckets[song.root] ?: ArrayList()).also { (it as ArrayList).add(song) }
                }
                synchronized(lock) {
                    val keys = dirs.mapTo(HashSet()) { it.key }
                    for ((k, v) in buckets) if (k in keys && k !in committed) committed[k] = v
                    lastScanAt = o.optLong("at")
                    truncated = o.optBoolean("truncated")
                }
                if (fmt < FORMAT) saveIndex()
            }
        }
        loaded = true
    }

    private fun saveIndex() {
        val o = JSONObject()
        val arr = JSONArray()
        // 锁里只拷引用，拼 JSON 放到锁外（搜索在主线程上拿同一把锁）
        val all = synchronized(lock) {
            o.put("fmt", FORMAT).put("at", lastScanAt).put("truncated", truncated)
            committed.values.flatten()
        }
        run {
            for (s in all) arr.put(
                JSONObject().put("d", s.driveId).put("i", s.fileId).put("n", s.name).put("p", s.dirPath).put("e", s.entryPath)
                    .put("s", s.size).put("t", s.title).put("a", s.artist).put("ti", s.titleInitials).put("ai", s.artistInitials).put("r", s.root)
                    .put("v", s.version).put("tw", s.titleWords).put("aw", s.artistWords)
            )
        }
        o.put("songs", arr)
        writeAtomic(indexFile, o.toString())
    }

    private fun writeAtomic(f: File, text: String) {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val tmp = File(dir, "${f.name}.${java.util.UUID.randomUUID()}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
        }
    }

    companion object {
        /** 索引文件格式：解析规则（文件名、首字母）变了就加一，加载旧格式时按文件名重算。 */
        const val FORMAT = 3
        const val MAX_DEPTH = 8
        const val MAX_FILES = 20000
        const val DAY_MS = 24L * 60 * 60 * 1000
        /** 首扫（或整次扫描）全部失败后的重试间隔。 */
        const val RETRY_MS = 10L * 60 * 1000

        @Volatile private var shared: PanSongIndex? = null

        /**
         * 进程级单例：Activity 重建会新建 Ktv，但同一进程里只能有一个扫描线程写这份 index.json。
         * 再次取时换上新的网盘查找函数。
         */
        fun shared(dir: File, drive: (String) -> PanDrive?): PanSongIndex = synchronized(this) {
            val cur = shared
            if (cur != null && cur.dir == dir) cur.also { it.drive = drive }
            else PanSongIndex(dir, drive).also { shared = it }
        }

        fun driveLabel(driveId: String) = if (driveId == PanShare.BAIDU) "百度" else "夸克"
        fun driveName(driveId: String) = if (driveId == PanShare.BAIDU) "百度网盘" else "夸克网盘"

        fun normPath(p: String): String {
            val t = p.trim().trimEnd('/')
            return if (t.isEmpty()) "/" else if (t.startsWith("/")) t else "/$t"
        }

        fun join(parent: String, name: String): String = if (normPath(parent) == "/") "/$name" else "${normPath(parent)}/$name"

        private fun defaultExecutor(): (Runnable) -> Unit {
            val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "pan-song-index").apply { isDaemon = true } }
            return { ex.execute(it) }
        }

        /** “今天 21:30” / “昨天 21:30” / “12月3日 21:30” / “2025年12月3日”。 */
        fun whenText(at: Long, now: Long): String {
            val c = Calendar.getInstance().apply { timeInMillis = at }
            val n = Calendar.getInstance().apply { timeInMillis = now }
            val hm = String.format(Locale.ROOT, "%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
            val y = Calendar.getInstance().apply { timeInMillis = now; add(Calendar.DAY_OF_YEAR, -1) }
            fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
            return when {
                same(c, n) -> "今天 $hm"
                same(c, y) -> "昨天 $hm"
                c.get(Calendar.YEAR) == n.get(Calendar.YEAR) -> "${c.get(Calendar.MONTH) + 1}月${c.get(Calendar.DAY_OF_MONTH)}日 $hm"
                else -> "${c.get(Calendar.YEAR)}年${c.get(Calendar.MONTH) + 1}月${c.get(Calendar.DAY_OF_MONTH)}日"
            }
        }

        /** 1284 → “1,284”。 */
        fun num(n: Int): String = String.format(Locale.ROOT, "%,d", n)
    }
}
