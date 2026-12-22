package com.kalaktv.tv.pan

import java.math.BigInteger

/**
 * 文件名自然排序：阿拉伯数字（含全角）按数值比较，中文数字（零〇一二两三四五六七八九十百）也按数值比较。
 * 例：第二册 < 第十册 < 第十一册；01篇 < 2篇 < 10篇。数值相同（如“第2册”和“第二册”）再按原文兜底，保证全序。
 */
object NaturalOrder : Comparator<String> {
    internal sealed interface Tok {
        data class Num(val v: BigInteger) : Tok
        data class Text(val s: String) : Tok
    }

    private val CN_DIGIT = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)

    private fun isArabic(c: Char) = Character.isDigit(c)
    private fun isCn(c: Char) = c in CN_DIGIT || c == '十' || c == '百'

    /** 一段中文数字的值。含十 / 百按位值算（一百零五、二十、十二）；否则逐位拼接（一二三 = 123）。 */
    internal fun cnValue(run: String): BigInteger {
        if (run.none { it == '十' || it == '百' }) {
            return BigInteger(run.map { CN_DIGIT.getValue(it) }.joinToString(""))
        }
        var total = 0
        var cur = 0
        for (c in run) {
            when (c) {
                '十' -> { total += (if (cur == 0) 1 else cur) * 10; cur = 0 }
                '百' -> { total += (if (cur == 0) 1 else cur) * 100; cur = 0 }
                else -> cur = CN_DIGIT.getValue(c)
            }
        }
        return BigInteger.valueOf((total + cur).toLong())
    }

    private fun tokenize(s: String): List<Tok> {
        val out = ArrayList<Tok>()
        var i = 0
        val text = StringBuilder()
        fun flush() { if (text.isNotEmpty()) { out += Tok.Text(text.toString().lowercase()); text.setLength(0) } }
        while (i < s.length) {
            val c = s[i]
            if (isArabic(c)) {
                var j = i
                val sb = StringBuilder()
                while (j < s.length && isArabic(s[j])) { sb.append(Character.digit(s[j], 10)); j++ }
                flush(); out += Tok.Num(BigInteger(sb.toString())); i = j
            } else if (isCn(c) && i > 0 && s[i - 1] == '第') {
                // 中文数字只在“第”后面才当数：第一册、第十二集；“一眼万年”“百度云”“十本好书”里的字不是序号
                var j = i
                while (j < s.length && isCn(s[j])) j++
                flush(); out += Tok.Num(cnValue(s.substring(i, j))); i = j
            } else { text.append(c); i++ }
        }
        flush()
        return out
    }

    /** 预先切好的排序键：同一字符串反复参与比较时（索引排序）只切一次。 */
    class Key internal constructor(val raw: String, internal val toks: List<Tok>) : Comparable<Key> {
        override fun compareTo(other: Key): Int = compareToks(this, other)
    }

    fun key(s: String): Key = Key(s, tokenize(s))

    private fun compareToks(a: Key, b: Key): Int {
        val ta = a.toks
        val tb = b.toks
        for (i in 0 until minOf(ta.size, tb.size)) {
            val x = ta[i]
            val y = tb[i]
            val c = when {
                x is Tok.Num && y is Tok.Num -> x.v.compareTo(y.v)
                x is Tok.Text && y is Tok.Text -> x.s.compareTo(y.s)
                x is Tok.Num -> -1      // 数字排在文字前
                else -> 1
            }
            if (c != 0) return c
        }
        if (ta.size != tb.size) return ta.size - tb.size
        return a.raw.compareTo(b.raw)
    }

    override fun compare(a: String, b: String): Int = compareToks(key(a), key(b))
}

/** 网盘列表的显示顺序：目录在前、文件在后，各自按文件名自然排序。 */
object PanSort {
    fun entries(items: List<PanEntry>): List<PanEntry> =
        items.sortedWith(compareBy<PanEntry> { !it.isDir }.thenComparator { a, b -> NaturalOrder.compare(a.name, b.name) })
}
