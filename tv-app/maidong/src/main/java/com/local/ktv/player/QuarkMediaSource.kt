package com.local.ktv.player

import com.kalaktv.tv.play.DirectMedia
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tv.danmaku.ijk.media.player.misc.IMediaDataSource
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private const val DIAG = "DvdDiag"
private val altSeq = AtomicInteger()

private fun diag(s: String) { if (!DVD_DIAG) return; try { android.util.Log.i(DIAG, s) } catch (_: Throwable) {} }

/**
 * IJK 自带 MPEG-PS 解码器，但没有 HTTPS 协议。原画直链和请求头只交给 OkHttp。
 * 主播放器持有网络连接，预备音轨共享最近读取的字节。切歌可从 UI 线程取消阻塞的读。
 */
internal class QuarkMediaSource(
    private val http: OkHttpClient, private val media: DirectMedia,
    private val maxBlocks: Int = CACHE_BLOCKS,
) : IMediaDataSource {
    private val request = Request.Builder().url(media.uri).apply {
        media.headers.forEach { (name, value) -> header(name, value) }
        header("Accept-Encoding", "identity")
    }.build()
    // 诊断标签：主读取器 M，alternate 的私有读取器 A1、A2…
    @Volatile private var tag = "M"
    @Volatile private var closed = false
    @Volatile private var call: Call? = null
    @Volatile private var response: Response? = null
    @Volatile private var position = 0L
    private var length = -1L

    private fun connect(offset: Long) {
        val prevPos = position
        response?.close()
        response = null
        val next = http.newCall(request.newBuilder().header("Range", "bytes=$offset-").build())
        call = next
        if (closed) throw IOException("closed")
        val t0 = System.nanoTime()
        val result = try {
            next.execute()
        } catch (e: Throwable) {
            diag("NET $tag connect off=$offset prevPos=$prevPos headersMs=${(System.nanoTime() - t0) / 1_000_000} error=${e.javaClass.simpleName}")
            throw e
        }
        diag("NET $tag connect off=$offset prevPos=$prevPos headersMs=${(System.nanoTime() - t0) / 1_000_000} code=${result.code} proto=${result.protocol}")
        val range = result.header("Content-Range").orEmpty()
        val total = when {
            result.code == 206 && range.startsWith("bytes $offset-") -> range.substringAfterLast('/').toLongOrNull()
            result.code == 200 && offset == 0L -> result.body.contentLength()
            else -> null
        }
        if (closed || total == null || total <= offset || (length >= 0 && length != total)) {
            result.close()
            throw IOException("invalid media range")
        }
        length = total
        position = offset
        response = result
    }

    // 在曲库工作线程探测长度，无法按字节读取时保留原播放器。
    fun open(): QuarkMediaSource {
        connect(0)
        return this
    }

    override fun getSize() = length

    var dvdPair = false
        private set

    // 复用起播缓冲做探测，两条私有音轨的首包可能落在不同块中。
    fun prime(): QuarkMediaSource {
        val prefix = ByteArray(minOf(length, 2L * 1024 * 1024).toInt())
        var n = 0
        val start = System.nanoTime()
        while (n < prefix.size) {
            val count = readAt(n.toLong(), prefix, n, prefix.size - n)
            if (count <= 0) break
            n += count
            if (n >= 1048576 && System.nanoTime() - start > 3_000_000_000L) break
        }
        dvdPair = DvdPairProbe.hasPair(prefix, n)
        return this
    }

    // 顺序读共用一个游标和 12 MiB 缓存。副轨独立跳读不改变主轨的 HTTP 游标。
    // 必须按读入的先后淘汰，不能按最近访问：副轨跟在主轨后面几 MB，它读过的旧块会变成“最近访问”而留下，
    // 它马上要读的块反而最久没人碰，先被淘汰，副轨每几秒就要自己重连一次。
    private val blocks = LinkedHashMap<Long, ByteArray>(maxBlocks)
    /** 文件开头 1 MiB 和末尾几块一直留着：副轨随时要重新读文件头，MPEG-PS 每次定位都要先看末尾的时间戳。 */
    private val kept = HashMap<Long, ByteArray>()

    /** 主播放器最近读到哪里。不能用网络连接的位置：起播、重唱时它先读缓存，连接还停在文件末尾或原来的地方。 */
    @Volatile private var cursor = 0L

    /** [cursor] 前后连续缓存着的一段（不含开头 [HEAD]）。 */
    private fun window(): LongRange = synchronized(blocks) {
        fun has(base: Long) = blocks.containsKey(base) || kept.containsKey(base)
        val at = maxOf(cursor - cursor % blockSize, HEAD)
        var from = at
        var to = at
        while (to < length && has(to)) to += blockSize
        while (from > HEAD && has(from - blockSize)) from -= blockSize
        from..minOf(to, maxOf(length, HEAD))
    }

    /** 主轨落到新位置后又连续读够了 1 MiB，副轨才有东西可跟。 */
    internal val windowReady get() = window().let { it.last - it.first >= WINDOW_MIN } || length <= HEAD + WINDOW_MIN

    private val blockSize = 65536

    /**
     * 给副播放器看的文件：开头 [HEAD] 字节，后面直接接上主轨现在缓存着的那一段，中间的部分藏起来，
     * 大小也只报到主轨读到的地方（往后照样能接着读）。
     *
     * MPEG-PS 没有索引，FFmpeg 定位靠在整个文件里二分查找，每试一个位置就要重新连接一次；
     * 网盘上一次一两秒，要试好几次。只给它看缓存着的这一段，定位就全在内存里完成。
     * 主轨换了位置（拖动、重唱）后，这个视图就过时了，要重新取一个。
     */
    fun alternate(): IMediaDataSource = object : IMediaDataSource {
        private val seen = window()
        private val skip = seen.first - HEAD
        private val visible = if (seen.last > HEAD) seen.last - skip else length
        private val own = QuarkMediaSource(http, media, OWN_BLOCKS).also { it.length = length; it.tag = "A${altSeq.incrementAndGet()}" }
        private var hitMain = 0
        private var viaMain = 0
        private var viaOwn = 0
        private var lockWaitTotalMs = 0.0
        private var lockWaitMaxMs = 0.0
        private var lastAltLogNs = 0L
        private fun altStat(kind: Int, waitNs: Long) {
            synchronized(this) {
                when (kind) { 0 -> hitMain++; 1 -> viaMain++; else -> viaOwn++ }
                val w = waitNs / 1e6
                lockWaitTotalMs += w
                if (w > lockWaitMaxMs) lockWaitMaxMs = w
                val now = System.nanoTime()
                if (now - lastAltLogNs >= 1_000_000_000L) {
                    lastAltLogNs = now
                    diag("NET $tag alt hitMain=$hitMain viaMain=$viaMain viaOwn=$viaOwn lockWaitMsTotal=${"%.1f".format(lockWaitTotalMs)} lockWaitMsMax=${"%.1f".format(lockWaitMaxMs)}")
                }
            }
        }
        override fun close() = own.close()
        override fun getSize() = visible
        override fun readAt(offset: Long, buffer: ByteArray, start: Int, size: Int): Int =
            if (offset < HEAD) readReal(offset, buffer, start, minOf(size.toLong(), HEAD - offset).toInt())
            else readReal(offset + skip, buffer, start, size)

        private fun readReal(offset: Long, buffer: ByteArray, start: Int, size: Int): Int {
            if (closed || own.closed || offset < 0 || offset >= length) return -1
            cached(offset, buffer, start, size)?.let { altStat(0, 0); return it }
            val base = offset - offset % blockSize
            var waitNs = 0L
            // 主轨马上就会读到这里：沿主轨的连接往前读，读到的主轨也要用，不另开连接。
            while (true) {
                // 主轨正在等网络时不去排队等锁：副播放器随时可能被界面线程释放，要能马上退出来。
                if (filling) {
                    if (closed || own.closed) return -1
                    Thread.sleep(10)
                    cached(offset, buffer, start, size)?.let { altStat(1, 0); return it }
                    continue
                }
                val w0 = System.nanoTime()
                val more = synchronized(this@QuarkMediaSource) {
                    waitNs += System.nanoTime() - w0
                    cached(offset, buffer, start, size)?.let { altStat(1, waitNs); return it }
                    val at = position
                    !own.closed && base - at in 0..AHEAD &&
                        this@QuarkMediaSource.readAtLocked(at, ByteArray(1), 0, 1, w0) > 0 && position > at
                }
                if (!more) break
            }
            if (closed || own.closed) return -1
            altStat(2, waitNs)
            // 走 own 的块缓存：上层每个 64KiB 块会从 base-268 回退重读，不缓存则每块都重连。
            return own.readAt(offset, buffer, start, size)
        }
    }

    private fun cached(offset: Long, buffer: ByteArray, start: Int, size: Int): Int? = synchronized(blocks) {
        val index = (offset % blockSize).toInt()
        val bytes = blocks[offset - index] ?: kept[offset - index] ?: return@synchronized null
        val count = minOf(size, bytes.size - index)
        bytes.copyInto(buffer, start, index, index + count)
        count
    }

    // 诊断用外层：不加锁，只记录进入同步前的起点；原逻辑原样在 readAtLocked。
    override fun readAt(offset: Long, buffer: ByteArray, start: Int, size: Int): Int {
        cursor = offset
        return readAtLocked(offset, buffer, start, size, System.nanoTime())
    }

    /** 正在从网络取一块。 */
    @Volatile private var filling = false
    private var blkCount = 0
    private var blkSumMs = 0.0
    private var blkMaxMs = 0.0
    private var blkSumWaitMs = 0.0

    @Synchronized
    private fun readAtLocked(offset: Long, buffer: ByteArray, start: Int, size: Int, enterNs: Long): Int {
        val lockWaitMs = (System.nanoTime() - enterNs) / 1e6
        if (closed || offset < 0 || offset >= length) return -1
        if (size == 0) return 0
        cached(offset, buffer, start, size)?.let { return it }
        val base = offset - offset % blockSize
        val need = minOf(blockSize.toLong(), length - base).toInt()
        val recycled = synchronized(blocks) {
            if (blocks.size >= maxBlocks) blocks.remove(blocks.keys.first()) else null
        }
        val bytes = recycled?.takeIf { it.size == need } ?: ByteArray(need)
        val blockT0 = System.nanoTime()
        var filled = 0
        filling = true
        try {
            while (filled < need) {
                val n = readRemote(base + filled, bytes, filled, need - filled)
                if (n <= 0) return -1
                filled += n
            }
        } finally { filling = false }
        synchronized(blocks) { (if (base < HEAD || base >= length - TAIL) kept else blocks)[base] = bytes }
        val blockMs = (System.nanoTime() - blockT0) / 1e6
        blkCount++
        blkSumMs += blockMs
        blkSumWaitMs += lockWaitMs
        if (blockMs > blkMaxMs) blkMaxMs = blockMs
        if (blkCount <= 40) {
            diag("NET $tag block base=$base ms=${"%.1f".format(blockMs)} lockWaitMs=${"%.1f".format(lockWaitMs)}")
        } else if (blkCount % 16 == 0) {
            diag("NET $tag blocks16 n=$blkCount sumMs=${"%.1f".format(blkSumMs)} maxMs=${"%.1f".format(blkMaxMs)} lockWaitSumMs=${"%.1f".format(blkSumWaitMs)}")
            blkSumMs = 0.0; blkMaxMs = 0.0; blkSumWaitMs = 0.0
        }
        return cached(offset, buffer, start, size) ?: -1
    }

    private fun readRemote(offset: Long, buffer: ByteArray, start: Int, size: Int): Int {
        if (closed || offset < 0 || offset >= length) return -1
        if (size == 0) return 0
        repeat(2) {
            try {
                if (position != offset || response == null) connect(offset)
                val count = response!!.body.byteStream().read(buffer, start, size)
                if (count > 0) {
                    position += count
                    return count
                }
            } catch (_: IOException) {
                // 连接中断时从同一字节续读一次，禁止把错误页交给解码器。
            }
            response?.close()
            response = null
            if (closed) return -1
        }
        return -1
    }

    override fun close() {
        if (closed) return
        closed = true
        call?.cancel()
        val remaining = response ?: return
        // 等正在读的线程退出来再关：两个线程同时碰一个连接，OkHttp 会抛 IllegalStateException，慢网下切歌就闪退。
        http.dispatcher.executorService.execute { synchronized(this) { runCatching { remaining.close() } } }
    }

    private companion object {
        const val CACHE_BLOCKS = 192
        const val OWN_BLOCKS = 16
        const val AHEAD = 2L shl 20
        const val HEAD = 1L shl 20
        const val TAIL = 512L * 1024
        const val WINDOW_MIN = 1L shl 20
    }
}
