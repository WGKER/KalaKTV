package com.local.ktv

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 本机故障日志。只写应用私有目录，不上传任何东西。
 *
 * 调用方不得写入歌名、歌手、搜索词（等同点歌记录）；歌曲只记编号，见 [songNo]。
 * 每行写入前先经 [ProblemReport] 脱敏：异常文本里常带完整地址、令牌或带歌名的路径。
 * 单线程异步写，写失败只丢日志，不影响业务。用户主动“报告问题”时再脱敏一遍后读出。
 */
object MiliLog {
    private const val TAG = "MiliLog"
    private const val MAX_BYTES = 512 * 1024
    private const val MEMORY_LINES = 200
    private const val MAX_LINE = 2_000

    @Volatile private var writer: ExecutorService? = null
    private var file: RollingLog? = null
    private val memory = ArrayDeque<String>()

    @Synchronized
    fun init(context: Context) {
        if (writer != null) return
        file = RollingLog(File(context.filesDir, "logs"), MAX_BYTES)
        // 队列满了丢最旧的一条，刷屏时不无限占内存。
        writer = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(500),
            { task -> Thread(task, "mili-log").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardOldestPolicy(),
        )
    }

    fun info(msg: String) = add("INFO", msg)
    fun notice(msg: String) = add("INFO", msg)
    fun warn(msg: String) = add("WARN", msg)
    fun error(msg: String) = add("ERROR", msg)

    /** 歌曲编号。本地歌曲的 id 是带歌名的文件路径，文件名也可能是《1989》这样的数字，只放行官方编号。 */
    fun songNo(value: String?): String = value?.takeIf(OfficialSong::isMusicNo) ?: "-"

    /** 去掉查询参数（含令牌、设备号），只留接口地址和歌曲编号。 */
    fun safeUrl(url: String): String {
        val no = Regex("[?&]musicno=([^&]*)").find(url)?.groupValues?.get(1)?.takeIf(OfficialSong::isMusicNo)
        return url.substringBefore('?').substringBefore('#') + (no?.let { " musicno=$it" } ?: "")
    }

    private fun add(level: String, msg: String) {
        val executor = writer ?: return
        val text = msg.replace(Regex("[\\r\\n]+"), " ").trim().take(MAX_LINE)
        if (text.isEmpty()) return
        val time = timestamp()
        runCatching { executor.execute { write("$time $level ${ProblemReport.sanitize(text)}") } }
    }

    /** 崩溃时同步等写完（最多 2 秒），保证下次启动还看得到。 */
    fun crash(thread: Thread, error: Throwable) {
        val executor = writer ?: return
        runCatching {
            val stack = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
            val line = "${timestamp()} ERROR CRASH thread=${thread.name}\n${stack.trim().take(16_000)}"
            executor.submit { write(ProblemReport.sanitize(line)) }.get(2, TimeUnit.SECONDS)
        }
    }

    /** 全部日志，旧的在前。会等排队中的写入完成，不要在主线程调用。 */
    fun readAll(): String {
        val executor = writer ?: return ""
        return runCatching {
            executor.submit<String> {
                file?.readAll().orEmpty().ifEmpty { memory.joinToString("\n") }
            }.get(3, TimeUnit.SECONDS)
        }.getOrDefault("")
    }

    /** 只在写线程执行。 */
    private fun write(line: String) {
        if (memory.size >= MEMORY_LINES) memory.removeFirst()
        memory.addLast(line)
        runCatching { file?.append(line) }.onFailure { Log.w(TAG, "write failed: ${it.message}") }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())
}

/** 两个文件轮换，总量不超过 [maxBytes]。非线程安全，由调用方串行访问。 */
internal class RollingLog(private val dir: File, maxBytes: Int) {
    private val half = maxBytes / 2
    private val current get() = File(dir, "log.txt")
    private val previous get() = File(dir, "log.old.txt")

    fun append(line: String) {
        dir.mkdirs()
        var bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        if (bytes.size > half) bytes = bytes.copyOf(half).also { it[half - 1] = '\n'.code.toByte() }
        if (current.length() + bytes.size > half) {
            previous.delete()
            if (!current.renameTo(previous)) current.delete()
        }
        current.appendBytes(bytes)
    }

    fun readAll(): String = listOf(previous, current).filter(File::isFile)
        .joinToString("") { it.readText(Charsets.UTF_8) }
}
