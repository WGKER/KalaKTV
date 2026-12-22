package com.kalaktv.tv.play

/**
 * 逐行 LRC：`[mm:ss.xx]文本`，一行可带多个时间戳；元数据行（[ti:]、[offset:] 等）丢弃。
 * 服务端已统一成逐行 LRC 并应用过 offset（m1-server 转换规则），这里只做解析和按时间查行。
 */
class Lrc(val lines: List<Line>) {
    data class Line(val timeMs: Long, val text: String)

    /** 当前时间所在行的下标；还没到第一行返回 -1。 */
    fun indexAt(posMs: Long): Int {
        if (lines.isEmpty() || posMs < lines[0].timeMs) return -1
        var lo = 0
        var hi = lines.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (lines[mid].timeMs <= posMs) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun line(i: Int): String? = lines.getOrNull(i)?.text

    val isEmpty: Boolean get() = lines.isEmpty()

    companion object {
        // 放宽：标签内外允许空格，小数 1–6 位（只取到毫秒）
        private val TAG = Regex("""\[\s*(\d{1,3})\s*:\s*(\d{1,2})(?:\s*[.:]\s*(\d{1,6}))?\s*]""")

        fun parse(text: String?): Lrc {
            if (text.isNullOrBlank()) return Lrc(emptyList())
            val out = ArrayList<Line>()
            for (raw in text.removePrefix("﻿").lineSequence()) {
                val line = raw.trimEnd('\r')
                var pos = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)    // 行首空格
                val times = ArrayList<Long>()
                while (true) {
                    val m = TAG.matchAt(line, pos) ?: break
                    val min = m.groupValues[1].toLong()
                    val sec = m.groupValues[2].toLong()
                    val frac = m.groupValues[3]
                    val ms = when (frac.length) { 0 -> 0L; 1 -> frac.toLong() * 100; 2 -> frac.toLong() * 10; else -> frac.take(3).toLong() }
                    times += min * 60_000 + sec * 1000 + ms
                    pos = m.range.last + 1
                    while (pos < line.length && line[pos].isWhitespace() && TAG.matchAt(line, pos) == null) {
                        // 标签之间的空格：后面还有标签就跳过去，否则空格算正文开头（下面会 trim）
                        val next = line.indexOfFirst(pos) { !it.isWhitespace() }
                        if (next < 0 || TAG.matchAt(line, next) == null) break
                        pos = next
                    }
                }
                if (times.isEmpty()) continue
                val body = line.substring(pos).trim()
                times.forEach { out += Line(it, body) }
            }
            out.sortBy { it.timeMs }
            return Lrc(out)
        }
    }
}

private inline fun String.indexOfFirst(from: Int, pred: (Char) -> Boolean): Int {
    for (i in from until length) if (pred(this[i])) return i
    return -1
}
