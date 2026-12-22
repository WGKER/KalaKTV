package com.kalaktv.tv.pan

import com.github.promeg.pinyinhelper.Pinyin
import java.text.Normalizer
import java.util.Locale

/**
 * 网盘歌曲文件名解析：支持“歌手 - 歌名 (版本)”及带出品标记的“歌名 歌手 出品方”。
 * 例：`刀郎 - 花妖 (伴奏).mp3` → 歌手“刀郎”、歌名“花妖”、版本“伴奏”；`03 - 男人KTV.flac` → 歌名“男人KTV”，没有歌手。
 *
 * - 带空格的分隔符（` - `、` － `、` — `）优先；
 * - 不带空格的连字符（`-`、`－`、`—`）只在整个名字里恰好一个时才拆，见 [bareDash]（`周杰伦-七里香`、`Beyond-海阔天空` 拆，
 *   `A-Lin-给我一个理由`、`Spider-Man`、`G-Dragon演唱会` 不拆）；末尾的 `-伴奏` 之类先当版本说明拿掉；
 * - 开头序号只认“纯数字 + 分隔符或点 + 空格或汉字”（`03 - `、`01.刀郎`），`1-2-3 木头人`、`7-11` 不动；
 * - 括号里的内容去掉，第一个有意义的词当版本（原唱 / 伴奏 / MV / KTV…；画质、编码、纯数字不算）；
 *   写在歌名前面的括号（`[伴奏]周杰伦 - 晴天`、`周杰伦(伴奏) - 晴天`）只认常见的版本说明，`邓紫棋(G.E.M.)` 是歌手别名。
 */
object PanSongName {
    data class Parsed(val title: String, val artist: String, val version: String)

    /** 括号（半角 / 全角 / 方括号 / 书名号式方括号）里的内容。 */
    internal val BRACKETS = Regex("""\([^()]*\)|（[^（）]*）|\[[^\[\]]*]|【[^【】]*】|〔[^〔〕]*〕""")
    private const val HAN = "\u3400-\u9FFF\uF900-\uFAFF"
    private val LEADING_NO = Regex("""^\d{1,3}\s*[-－—–_.．、](?:\s+|(?=[$HAN]))""")
    private val SEP_SPACED = Regex("""\s+[-－—–]\s+""")
    private val SEP_BARE = Regex("""[-－—]""")
    private val HAS_HAN = Regex("""[$HAN]""")
    private val SPACES = Regex("""\s+""")
    // 只在有明确出品标记时从右拆分。普通空格、目录名都不能证明谁是歌手。
    private val KTV_CREDIT = Regex(
        """(?i)^(.+?) (S H E|\S+&\S+(?: [a-z]+)*|\S+) (?:扬声|弘音|SONY ?高仿|DIY|BMG|瑞影|启航|华研国际|美华|上华|SONY&BMG|EEG|环球|neway|小豆音乐|杰威尔内地版)(?: ?VCD)?$"""
    )
    private val TRACK_SUFFIX = Regex("""[-－]国语(?:[-－]消音版)?$""")
    private val NOTE_SUFFIX = Regex("""(?i)[-－—](伴奏|伴唱|原唱|消音|消音版|现场|现场版|演唱会|live|dj版|合唱版)$""")
    private val LATIN_NAME = Regex("""(?:[^A-Za-z]*[A-Za-z]){3}.*""")
    /** 画质、编码、码率之类，不算版本。 */
    private val NOT_VERSION = Regex(
        """(?i)\d{3,4}[pi]|[248]k|\d+k(bps)?|\d+|(f|u)?hd|sd|bd|hq|sq|hi-?res|flac|ape|wav|mp3|dts|ac3|aac|hevc|avc|[hx]\.?26[45]|超清|高清|标清|蓝光|无损|高音质"""
    )

    /** 一看就是在说明唱法、场合或语种的词。只用来判断歌名前面的括号，拿不准的不收。 */
    private val VERSION_NOTE = Regex(
        """(?i)伴奏|伴唱|原唱|原[声聲]|消音|人[声聲]|[纯純]音|器[乐樂]|演奏|[现現][场場]|演唱[会會]|音[乐樂][会會]|合唱|[对對]唱|[独獨]唱|清唱""" +
            """|[弹彈]唱|[联聯]唱|翻唱|重唱|[童男女][声聲]|[男女][调調]|混音|[电電]音|舞曲|慢[摇搖]|[加减減慢快倍]速|[降升变變][调調]|重[制製]""" +
            """|[粤粵国國英日韩韓台][语語]|普通[话話]|[闽閩]南|客家|[英日韩韓中]文|片段|[试試][听聽]|完整|加[长長]|剪[辑輯]|串[烧燒]|吉他|[钢鋼]琴""" +
            """|口琴|提琴|二胡|古[筝箏]|[萨薩]克斯|卡拉ok|版$""" +
            """|(?<![a-z])(?:live|dj|(?:re)?mix|inst|instrumental|karaoke|cover|demo|acoustic|unplugged|concert|remaster(?:ed)?|ver|version|edit|off ?vocal|solo|duet|medley|piano|guitar|mv|mtv|ktv)(?![a-z])""" +
            """|(?<!\d)(?:19|20)\d{2}(?!\d)""" +
            // 整个括号只写第几集、上下卷：“抢伞(下)-双仙拜月亭”是另一段，不是同一首。
            """|^其?[一二三四五六七八九十]{1,3}$|^第?[一二三四五六七八九十\d]{1,3}[集部卷段回折场場]$|^[上中下前后後续續][集部卷段篇]?$"""
    )
    private val NOTE_SPLIT = Regex("""[\s,，、/|+_&;；]+""")

    /**
     * 文件名或歌名里全部的版本说明，按出现顺序。歌名里和歌名后面的括号都算；
     * 歌名前面（开头或歌手名旁边）的只认 [VERSION_NOTE]，不然歌手别名会被当成版本。
     */
    fun versionWords(name: String): List<String> {
        val base = stripExt(name).trim()
        val masked = BRACKETS.replace(base) { " ".repeat(it.value.length) }
        val (titleStart, suffix) = titleStart(masked)
        return BRACKETS.findAll(base).map { it.range.first to it.value.substring(1, it.value.length - 1).trim() }
            .filter { (at, text) -> at >= titleStart || VERSION_NOTE.containsMatchIn(text) }
            .flatMap { (_, text) -> text.split(NOTE_SPLIT) }
            .map { it.trim('-', '－', '.', '·') }.filter { it.isNotEmpty() }
            .toList() + listOfNotNull(suffix)
    }

    /**
     * 唯一的一个不带空格的连字符，确定是歌手和歌名的分界时返回它的位置。
     * 两边都有汉字，或者紧挨着的一边是汉字、另一边是至少 3 个字母的外文名。
     */
    private fun bareDash(s: String): IntRange? = SEP_BARE.findAll(s).toList().singleOrNull()?.range?.takeIf {
        val left = s.substring(0, it.first).trimEnd()
        val right = s.substring(it.last + 1).trimStart()
        val hanLeft = HAS_HAN.containsMatchIn(left)
        val hanRight = HAS_HAN.containsMatchIn(right)
        when {
            hanLeft && hanRight -> true
            hanRight -> HAS_HAN.matches(right.take(1)) && LATIN_NAME.matches(left)
            hanLeft -> HAS_HAN.matches(left.takeLast(1)) && LATIN_NAME.matches(right)
            else -> false
        }
    }

    /** 拿掉末尾的语种、版本说明，返回剩下的名字和说明。拿掉后没有连字符了就不动，那一截可能就是歌名。 */
    private fun dropSuffix(s: String): Pair<String, String?> {
        val note = NOTE_SUFFIX.find(s)
        val track = (if (note == null) s else s.substring(0, note.range.first)).replace(TRACK_SUFFIX, "").trimEnd()
        return if (track != s && SEP_BARE.containsMatchIn(track)) track to note?.groupValues?.get(1) else s to null
    }

    /** 歌名从第几个字开始（没有歌手时为 0），以及末尾的“-伴奏”“-消音版”。规则与 [parse] 一致。 */
    private fun titleStart(masked: String): Pair<Int, String?> {
        val body = masked.trimStart()
        val from = masked.length - body.length + (LEADING_NO.find(body)?.value?.length ?: 0)
        SEP_SPACED.find(masked, from)?.let { return it.range.last + 1 to null }
        val rest = masked.substring(from).trimEnd()
        val (text, suffix) = dropSuffix(rest)
        val dash = bareDash(text)?.first
        return (if (dash == null) 0 else from + dash + 1) to suffix
    }

    fun parse(fileName: String): Parsed {
        val base = stripExt(fileName).trim()
        var s = BRACKETS.replace(base, " ").replace(SPACES, " ").trim()
        s = s.replace(LEADING_NO, "").trim()
        val version = versionOf(versionWords(fileName))
        val spaced = SEP_SPACED.find(s)
        if (spaced == null) {
            KTV_CREDIT.matchEntire(s)?.let {
                val (title, singer) = it.destructured
                val artist = artists(singer).joinToString(ARTIST_SEP)
                if (artist.isNotEmpty() && HAS_HAN.containsMatchIn(singer + title))
                    return Parsed(clean(title), artist, version)
            }
            s = dropSuffix(s).first
        }
        val at = spaced?.range ?: bareDash(s)
        if (at != null) {
            val artist = artists(s.substring(0, at.first)).joinToString(ARTIST_SEP)
            val title = clean(s.substring(at.last + 1))
            if (artist.isNotEmpty() && title.isNotEmpty()) return Parsed(title, artist, version)
        }
        val title = clean(s).ifEmpty { base.ifEmpty { fileName } }
        return Parsed(title, "", version)
    }

    /** 画质、编码、码率、纯数字这类词，不说明唱的是哪个版本。 */
    fun isQualityWord(word: String) = NOT_VERSION.matches(word)

    /** 括号内容里第一个有意义的词。 */
    fun versionOf(brackets: List<String>): String {
        for (b in brackets) {
            for (w in b.split(Regex("""[\s,，、/|+_]+"""))) {
                val t = w.trim().trim('-', '－', '.', '·')
                if (t.isNotEmpty() && !NOT_VERSION.matches(t)) return t
            }
        }
        return ""
    }

    /** 多个歌手之间的显示分隔。 */
    const val ARTIST_SEP = " / "
    private val ARTIST_SPLIT = Regex("""\s*(?:_|&|、|/|,|，)\s*""")

    /** `Ayo97 _ 周思涵` → [Ayo97, 周思涵]；`cici_` → [cici]。 */
    fun artists(s: String): List<String> = s.split(ARTIST_SPLIT).map { clean(it) }.filter { it.isNotEmpty() }

    private fun clean(s: String) = s.replace(SPACES, " ").trim().trim('-', '－', '—', '–', '_', '.').trim()

    /** 去扩展名（只去像扩展名的：1–5 位字母数字）。 */
    fun stripExt(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return name
        val ext = name.substring(dot + 1)
        return if (ext.length in 1..5 && ext.all { it.isLetterOrDigit() && it.code < 128 }) name.substring(0, dot) else name
    }
}

/**
 * 拼音首字母：字母数字保留（转小写，全角先转半角），汉字取最常用读音的首字母，其他字符丢掉。
 * 汉字读音来自 TinyPinyin（一字一个读音）；歌名里常见、但它给的不是常用读音的几个字在这里改正。
 */
object PinyinInitials {
    private val OVERRIDE = mapOf('长' to 'c', '给' to 'g', '弹' to 't')

    /** 全角转半角（NFKC），再拆掉重音等附加符号（`Cécile` → `Cecile`）。 */
    private val MARKS = Regex("""\p{Mn}+""")
    internal fun fold(s: String): String =
        MARKS.replace(Normalizer.normalize(Normalizer.normalize(s, Normalizer.Form.NFKC), Normalizer.Form.NFD), "")

    fun of(s: String): String {
        if (s.isEmpty()) return ""
        val n = fold(s)
        val sb = StringBuilder(n.length)
        for (c in n) {
            when {
                c in 'a'..'z' || c in '0'..'9' -> sb.append(c)
                c in 'A'..'Z' -> sb.append(c + 32)
                else -> {
                    val o = OVERRIDE[c]
                    if (o != null) { sb.append(o); continue }
                    if (Pinyin.isChinese(c)) {
                        val py = Pinyin.toPinyin(c)
                        val f = py.firstOrNull()?.lowercaseChar()
                        if (f != null && f in 'a'..'z') sb.append(f)
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * 按“词”取首字母：汉字一字一词，英文单词取首字母，数字串整段保留。`Take On Me` → `tom`，`男人KTV` → `nrk`。
     * 和 [of]（字母整词连写）一起用，英文歌两种输法都能搜到。
     */
    fun words(s: String): String {
        if (s.isEmpty()) return ""
        val n = fold(s)
        val sb = StringBuilder(n.length)
        var prev = ' '     // 上一个字符的类别：a 字母，0 数字，其他
        for (c in n) {
            val lc = if (c in 'A'..'Z') c + 32 else c
            when {
                lc in 'a'..'z' -> { if (prev != 'a') sb.append(lc); prev = 'a' }
                lc in '0'..'9' -> { sb.append(lc); prev = '0' }
                else -> {
                    prev = ' '
                    val o = OVERRIDE[c]
                    if (o != null) { sb.append(o); continue }
                    if (Pinyin.isChinese(c)) Pinyin.toPinyin(c).firstOrNull()?.lowercaseChar()?.takeIf { it in 'a'..'z' }?.let(sb::append)
                }
            }
        }
        return sb.toString()
    }
}

/** 搜索结果去重用的规范化：去括号内容、去空白、转小写。 */
object SongKey {
    internal val BRACKETS = Regex("""\([^()]*\)|（[^（）]*）|\[[^\[\]]*]|【[^【】]*】|〔[^〔〕]*〕""")
    private val SPACES = Regex("""\s+""")

    fun norm(s: String): String =
        BRACKETS.replace(Normalizer.normalize(s, Normalizer.Form.NFKC), "").replace(SPACES, "").lowercase(Locale.ROOT)

    fun of(title: String, artist: String): String = norm(title) + "\u0001" + norm(artist)
}
