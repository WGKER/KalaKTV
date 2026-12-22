package com.local.ktv

import java.net.URLDecoder

/**
 * 官方曲库的编号规则，取址、下载和自动删除都以这里为准。
 *
 * 2026-12 的 muse.db 里 71 万首歌的文件名全部是“7 位数字.ts”（少数是 ls、mp3、mp4、kls），
 * 其中约 150 首数字后面带下划线和 4 位字母数字，例如 `4119602_GpFr.ts`。取址用的编号就是去掉扩展名的部分。
 */
internal object OfficialSong {
    /** 编号多放两位，给曲库增长留余地。 */
    private val MUSIC_NO = Regex("""\d{7,9}(?:_[0-9A-Za-z]{4})?""")
    /** 自动删除只认现有格式，宁可漏删，不能误删。 */
    private val FILE_NAME = Regex("""\d{7}(?:_[0-9A-Za-z]{4})?\.(?:ts|ls|kls|mp3|mp4)""")
    private val QUERY_NO = Regex("""[?&]musicno=([^&#]*)""", RegexOption.IGNORE_CASE)

    fun isMusicNo(value: String?): Boolean = value != null && MUSIC_NO.matches(value)

    fun isFileName(name: String): Boolean = FILE_NAME.matches(name)

    /** 官方曲库里的歌返回编号，本地、网盘、NAS 和自定义曲库的歌返回 null。 */
    fun musicNo(song: Song): String? {
        if (song.isStream || song.remote || song.dbId.isNullOrBlank()) return null
        return song.filename?.substringBeforeLast('.')?.takeIf(::isMusicNo)
    }

    /** 能下载的只有官方曲库的歌，和自定义曲库里自带下载地址的歌。 */
    fun canDownload(song: Song): Boolean = musicNo(song) != null ||
        song.remote && !song.isStream && (song.downloadUrl?.startsWith("http", ignoreCase = true) == true)

    /** 网络出口的最后一道：带 musicno 的请求，编号必须是官方格式。 */
    fun allowsRequest(url: String): Boolean = QUERY_NO.findAll(url).all { match ->
        isMusicNo(runCatching { URLDecoder.decode(match.groupValues[1], "UTF-8") }.getOrNull())
    }
}
