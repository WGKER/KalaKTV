package com.local.ktv

import com.kalaktv.tv.pan.PanSong
import com.kalaktv.tv.pan.PanSongName
import com.kalaktv.tv.pan.PinyinInitials
import java.io.File
import java.text.Normalizer
import java.util.Locale

/**
 * 判断两个来源里的歌是不是同一首。电视和手机共用，规则只写在这里。
 *
 * - 歌名、歌手都归一后相同才算：忽略大小写、全半角、空格、普通标点、简繁；多位歌手不计顺序。
 *   数字中间的符号和 #、%、& 这类有意义的符号不忽略。拿不准就不合并，多一行好过点错歌。
 * - 歌手未知的不和任何歌合并，只能各占一行。
 * - 括号里的版本说明（现场、伴奏、DJ、合唱、粤语、年份…）不同就不是同一首，各占一行，
 *   这样按确定键点默认版本不会点到另一个唱法。只说明画质、文件格式的词（MV、KTV、1080P…）不算。
 */
internal object SongNames {
    private val UNKNOWN_ARTISTS = setOf("", "未知", "未知歌手", "未知艺术家", "佚名", "本地歌曲", "网络曲库", "unknown", "unknownartist")
    private val FORMAT_WORD = Regex("(?:官方|正式|原版|高清|超清|标清|蓝光|无损|双音轨|双声道|立体声|hd|4k|mv|mtv|ktv|official|music|video|版)+")
    private val QUALITY_NUMBERS = setOf("128", "192", "320", "480", "576", "720", "1080", "1440", "2160", "4320")
    private val ARTIST_EXTRA = Regex("(?i)\\s+(?:feat|ft)\\.?\\s+|[;；×]")

    /** 去掉就会变成另一首歌的符号：C#、100%、A&B、B♭、价钱符号。 */
    private const val MEANINGFUL = "#%&@*"

    /**
     * 只留字母、数字和有意义的符号，拿不准的保留（不合并）。按码点走，扩展区的生僻字不能丢，否则不同的字会变成一样。
     * 夹在两个数字中间的符号都留下：3.14、7:00、1/2 不是 314、700、12。
     */
    fun norm(text: String, simplify: (String) -> String): String {
        val s = simplify(Normalizer.normalize(text, Normalizer.Form.NFKC)).lowercase(Locale.ROOT)
            .replace('\u2044', '/').replace('♯', '#')
        val out = StringBuilder(s.length)
        /** 上一个保留字符之后略过的内容。 */
        val skipped = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            val keep = Character.isLetterOrDigit(cp) || cp < 128 && cp.toChar() in MEANINGFUL || when (Character.getType(cp).toByte()) {
                Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.MATH_SYMBOL,
                Character.CURRENCY_SYMBOL, Character.OTHER_SYMBOL -> true
                else -> false
            }
            if (!keep) { skipped.appendCodePoint(cp); continue }
            if (Character.isDigit(cp) && skipped.isNotEmpty()) {
                if (out.isNotEmpty() && Character.isDigit(out.codePointBefore(out.length)))
                    out.append(skipped.toString().filterNot(Char::isWhitespace).ifEmpty { " " })
                // 开头的负号
                else if (out.isEmpty() && skipped.last() == '-') out.append('-')
            }
            skipped.setLength(0)
            out.appendCodePoint(cp)
        }
        return if (out.isEmpty()) s.trim() else out.toString()
    }

    /** 去掉括号后的歌名；整个歌名都在括号里时用原名。 */
    fun base(title: String): String = PanSongName.BRACKETS.replace(title, " ").trim().ifEmpty { title }

    /** 版本说明的原文，用来显示。哪些括号算数由 [PanSongName.versionWords] 定，和标题解析同一套规则。 */
    fun noteWords(raw: String): List<String> = PanSongName.versionWords(raw)
        // “(1)”“(2)”可能是上下集，不能当成同一首；画质和码率的数字不算。
        .filter { word -> word.all(Char::isDigit) && word !in QUALITY_NUMBERS || !PanSongName.isQualityWord(word) }
        .filterNot { FORMAT_WORD.matches(norm(it) { text -> text }) }

    fun notes(raw: String, simplify: (String) -> String): Set<String> = noteWords(raw).mapTo(sortedSetOf()) { word ->
        val note = norm(word, simplify).let { if (it.length > 1) it.removeSuffix("版") else it }
        if (note == "现场") "live" else note
    }

    /** 归一后的歌手；空集表示未知。 */
    fun artists(singer: String, simplify: (String) -> String): Set<String> =
        PanSongName.artists(ARTIST_EXTRA.replace(singer, "、"))
            .mapTo(sortedSetOf()) { norm(base(it), simplify) }
            .apply { removeAll(UNKNOWN_ARTISTS) }

    /** 带版本说明的原名：网盘和本机文件看文件名，其余看歌名。 */
    fun rawTitle(song: Song): String = song.sourceFile?.takeIf { song.id?.startsWith("nas:") != true }
        ?: song.path?.takeIf { it.isNotEmpty() && it == song.id }?.let { File(it).name }
        ?: song.title.orEmpty()
}

/**
 * 用空格隔开的几个词，每个都要在歌名或歌手里找得到，不管先后：“晴天 周杰伦”“周杰伦 晴天”“QT ZJL”。
 * 只有一个词时不启用（[active] 为假）。
 */
internal class SearchWords(query: String, private val simplify: (String) -> String) {
    /** 用户输入的原样，给数据库和网盘查询用。 */
    val raw: List<String> = split(query)
    private val words = raw.map { SongNames.norm(it, simplify) }.filter(String::isNotEmpty)
    val active get() = words.size > 1

    fun match(song: Song) = match(song.title.orEmpty(), song.singer.orEmpty(), song.pinyinFull.orEmpty())

    fun match(title: String, singer: String, pinyinFull: String = ""): Boolean {
        if (!active) return false
        val fields = ArrayList<List<String>>()
        fields += forms(SongNames.norm(title, simplify)) + forms(SongNames.norm(SongNames.base(title), simplify)) +
            PinyinInitials.words(title) + pinyinFull.lowercase(Locale.ROOT)
        SongNames.artists(singer, simplify).mapTo(fields, ::forms)
        PanSongName.artists(singer).mapTo(fields) { listOf(PinyinInitials.words(it)) }
        return words.all { word -> fields.any { hit(word, it) } }
    }

    private val lower = raw.map { simplify(it).lowercase(Locale.ROOT) }

    /** 目录索引最多两万首，每首都要过一遍：首字母用索引里算好的，简繁只转一次。 */
    fun matchIndexed(song: PanSong): Boolean {
        if (!active) return false
        val text = simplify("${song.title}\n${song.artist}").lowercase(Locale.ROOT)
        val initials = listOf(song.titleInitials, song.titleWords) + song.artistAlts
        return lower.all { word ->
            word.length > 1 && word in text || word.length == 1 && word[0].code >= 128 && word in text ||
                initials.any { if (word.length > 1) word in it else it.startsWith(word) }
        }
    }

    private fun forms(text: String) = listOf(text, PinyinInitials.of(text))

    /** 只有一个字母时必须在开头，否则什么都能对上。 */
    private fun hit(word: String, forms: List<String>) = forms.any {
        if (word.length == 1 && word[0].code < 128) it.startsWith(word) else it.contains(word)
    }

    companion object {
        private const val MAX = 6
        /** “周杰伦 - 晴天”中间的横线不算一个词。 */
        fun split(query: String): List<String> = query.split(Regex("[\\s\\u3000]+"))
            .filter { word -> word.any(Char::isLetterOrDigit) }.distinct().take(MAX)
    }
}

/** 某个来源里的一个可点版本。 */
internal class SongVersion(val song: Song, val source: CatalogGroup) {
    val id: String = KtvStore.stableId(song)
}

/** 合并后的一行，不可变，可以跨线程交给界面。[versions] 第一个是默认版本。 */
internal class MergedSong(val key: String, val versions: List<SongVersion>) {
    val default get() = versions[0]
    /** 界面用它判断这一行要不要重画。 */
    val signature = key + versions.joinToString("|", "|") { it.source.key + it.id }

    /** 选版本时的一句说明。同一来源有好几个时补上文件名或语种，否则分不出来。 */
    fun detail(version: SongVersion): String {
        val same = versions.filter { it.source == version.source }
        val file = version.song.sourceFile
        val what = when (version.source) {
            CatalogGroup.LOCAL -> version.song.path?.takeIf { it == version.song.id }?.let(::File)?.let { local ->
                val name = PanSongName.stripExt(local.name)
                // 两个目录里放了同名文件，带上目录名才分得出。
                if (same.count { it.song.path?.endsWith("/" + local.name) == true } > 1) "${local.parentFile?.name}/$name" else name
            } ?: "已下载"
            CatalogGroup.NAS -> "已就绪"
            CatalogGroup.OFFICIAL -> official(version, same).let { diff ->
                // 弹窗一行放不下太多字：说得清区别时省掉“曲库”，区别有两样以上再省掉“要下载”。
                if (diff.isEmpty()) "曲库 · 要下载" else (if (diff.size > 1) diff else diff + "要下载").joinToString(" · ")
            }
            else -> file?.let(PanSongName::stripExt).orEmpty()
        }
        val more = if (same.size < 2 || version.source != CatalogGroup.NAS) ""
            else listOfNotNull(version.song.language?.takeIf(String::isNotEmpty), "第 ${same.indexOf(version) + 1} 个")
                .joinToString(" · ", " · ")
        return when {
            version !== default -> what + more
            same.size > 1 || version.source == CatalogGroup.OFFICIAL -> "默认 · $what$more"
            else -> "默认"
        }
    }
}

/**
 * 官方曲库里同一首歌的几条记录，能让人看懂的区别只有三样：语种、歌名后面的 (HD)、热度。
 * 其余字段要么全空，要么是没有说明的编码（mv_type），写出来也没人懂。
 */
private val HD = Regex("(?i)[(（]\\s*HD\\s*[)）]")
private fun Song.isHd() = HD.containsMatchIn(title.orEmpty())
/** 语种和 (HD) 都一样，就是分不出区别的重复条目。 */
private fun sameOfficial(a: Song, b: Song) = a.isHd() == b.isHd() && a.language.orEmpty() == b.language.orEmpty()

private fun official(version: SongVersion, same: List<SongVersion>): List<String> {
    if (same.size < 2) return emptyList()
    val song = version.song
    val top = same.maxOf { it.song.hotScore }
    val hottest = song.hotScore == top && same.count { it.song.hotScore == top } == 1
    val language = song.language?.takeIf { it.isNotEmpty() && same.any { other -> other.song.language != it } }
    val quality = (if (song.isHd()) "HD" else "普通画质".takeIf { !hottest })?.takeIf { same.any { it.song.isHd() != song.isHd() } }
    // 三样都写时一行放不下，热度写短一点。
    return listOfNotNull(language, quality, (if (language != null && quality != null) "最热" else "热度最高").takeIf { hottest })
}

/**
 * 边到边合并的结果列表。
 *
 * 顺序：歌名完全匹配 → 歌名开头匹配 → 歌手匹配 → 歌名正好是其中一个词、其余的词也对得上
 * → 含有整串 → 分成几个词都对得上 → 其他；同一档里本地在前，其余来源按各自的名次轮流排
 * （官方的名次就是热度）。已经给人看过的前 N 行不再挪动，后到的歌只排在它们后面；
 * 后到的同一首并进原来那行，不新增行。
 */
internal class MergedList(query: String, private val simplify: (String) -> String) {
    private val normQuery = if (query.isBlank()) "" else SongNames.norm(query, simplify)
    private val words = SearchWords(query, simplify)
    private val wordKeys = if (words.active) words.raw.map { SongNames.norm(it, simplify) } else emptyList()
    private val latin = normQuery.isNotEmpty() && normQuery.all { it.code < 128 }

    class Prepared(val version: SongVersion, val key: String, val match: Int, val rank: Int)

    private class Row(val key: String, val match: Int, val seq: Int) {
        val versions = ArrayList<SongVersion>(1)
        var rank = Int.MAX_VALUE
        var snapshot: MergedSong? = null
        fun view() = snapshot ?: MergedSong(key, versions.toList()).also { snapshot = it }
        val local get() = tier(versions[0].source) == 0
    }

    private val rows = ArrayList<Row>()
    private val byKey = HashMap<String, Row>()
    private val byId = HashMap<String, Row>()
    val size get() = rows.size

    /** 归一和拼音都在这里算，不碰列表，可以放在锁外。[offset] 是这一批在来源里的起始名次。 */
    fun prepare(batch: List<SongVersion>, offset: Int): List<Prepared> = batch.mapIndexed { i, version ->
        val song = version.song
        val raw = SongNames.rawTitle(song)
        val title = SongNames.norm(SongNames.base(song.title.orEmpty()), simplify)
        val notes = SongNames.notes(raw, simplify)
        val artists = SongNames.artists(song.singer.orEmpty(), simplify)
        val key = if (artists.isEmpty()) "id:${version.id}"
            else listOf(title, artists.joinToString(","), notes.joinToString(",")).joinToString("\u0001")
        Prepared(version, key, match(song, title, artists, notes.isEmpty()), offset + i)
    }

    private fun match(song: Song, title: String, artists: Set<String>, plain: Boolean): Int {
        if (normQuery.isEmpty()) return 0
        fun latinForms(text: String) = listOf(text, PinyinInitials.of(text), PinyinInitials.words(text))
        fun forms(text: String) = if (latin) latinForms(text) else listOf(text)
        val names = forms(title) + if (latin) listOf(song.pinyinFull.orEmpty().lowercase(Locale.ROOT)) else emptyList()
        return when {
            normQuery in names -> if (plain) 0 else 1
            names.any { it.startsWith(normQuery) } -> 2
            artists.any { artist -> forms(artist).any { it.startsWith(normQuery) } } -> 3
            // “雨爱 杨丞琳”要的是杨丞琳的《雨爱》，排在歌名叫“雨爱（Cover：杨丞琳）”的前面。
            plain && wordKeys.any { it in names || it.all { c -> c.code < 128 } && it in latinForms(title) } && words.match(song) -> 4
            wordKeys.isEmpty() || names.any { normQuery in it } || artists.any { normQuery in it } -> 5
            words.match(song) -> 6
            else -> 7
        }
    }

    /** 并入一批；前 [frozen] 行原地不动。返回有没有变化。 */
    fun add(batch: List<Prepared>, frozen: Int): Boolean {
        var changed = false
        for (item in batch) {
            val version = item.version
            // 同一个文件、同一首官方歌可能从两个来源都返回（下载过的歌），只算一个版本，留更近的来源。
            val known = byId[version.id]
            val row = known ?: byKey.getOrPut(item.key) { Row(item.key, item.match, rows.size).also(rows::add) }
            if (known != null) {
                val at = row.versions.indexOfFirst { it.id == version.id }
                if (tier(version.source) >= tier(row.versions[at].source)) continue
                row.versions.removeAt(at)
            }
            // 官方分不出区别的重复条目只留热度最高的。
            if (version.source == CatalogGroup.OFFICIAL) {
                val twin = row.versions.indexOfFirst { it.source == CatalogGroup.OFFICIAL && sameOfficial(it.song, version.song) }
                if (twin >= 0) {
                    if (row.versions[twin].song.hotScore >= version.song.hotScore) continue
                    byId.remove(row.versions.removeAt(twin).id)
                }
            }
            // 同一优先级先到的在前，默认版本不来回变。
            val at = row.versions.indexOfFirst { tier(it.source) > tier(version.source) }
            row.versions.add(if (at < 0) row.versions.size else at, version)
            row.rank = minOf(row.rank, item.rank)
            row.snapshot = null
            byId[version.id] = row
            changed = true
        }
        if (changed && frozen < rows.size) rows.subList(frozen.coerceAtLeast(0), rows.size).sortWith(ORDER)
        return changed
    }

    fun rows(from: Int, to: Int): List<MergedSong> =
        rows.subList(from.coerceIn(0, rows.size), to.coerceIn(from.coerceIn(0, rows.size), rows.size)).map { it.view() }

    companion object {
        /** 默认版本的优先级：本地 → NAS → 百度 / 夸克 → 官方（要下载）。 */
        fun tier(source: CatalogGroup) = when (source) {
            CatalogGroup.LOCAL -> 0
            CatalogGroup.NAS -> 1
            CatalogGroup.BAIDU, CatalogGroup.QUARK -> 2
            CatalogGroup.OFFICIAL -> 3
        }

        private val ORDER = compareBy<Row>({ it.match }, { !it.local }, { it.rank }, { tier(it.versions[0].source) }, { it.seq })
    }
}
