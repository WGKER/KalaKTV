package com.local.ktv

import android.content.Context
import com.kalaktv.tv.net.Api
import com.kalaktv.tv.net.Item
import com.kalaktv.tv.net.Media
import com.kalaktv.tv.net.ServerConfig
import com.kalaktv.tv.pan.*
import com.kalaktv.tv.play.TrackMode
import com.local.ktv.player.QuarkMediaSource
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 只存可重新解析的文件标识。临时直链和请求头不进入麦动队列、历史及遥控接口。 */
internal object CatalogSongs {
    fun disk(drive: String, file: PanEntry): Song? {
        if (file.isDir || file.id.isBlank() || !PanMediaFilter.isMedia(file.name)) return null
        val parsed = PanSongName.parse(file.name)
        return Song().apply {
            id = "$drive:${file.id}"
            // 伴奏、现场这类说明补回歌名，列表和已点里才分得开；MV、画质不补。
            val notes = SongNames.noteWords(file.name).joinToString(" ")
            title = parsed.title.ifBlank { file.name } + if (notes.isEmpty()) "" else " ($notes)"
            singer = parsed.artist
            category = drive
            sourceFile = file.name
            sourcePath = file.path
        }
    }

    fun isQuarkVideo(song: Song) = song.id?.startsWith("quark:") == true &&
        song.sourceFile?.let { !PanMediaFilter.isAudio(it) } == true

    fun useProgramStream(song: Song) = isQuarkVideo(song) &&
        song.sourceFile.orEmpty().substringAfterLast('.').lowercase() in setOf("mpg", "mpeg", "vob", "dat")

    fun accompanimentIndex(song: Song, reversed: Boolean) =
        if (isQuarkVideo(song) && !reversed) 1 else 0

    fun nas(o: JSONObject, server: String): Song? {
        val hit = com.kalaktv.tv.net.Song.parse(o)
        if (hit.id <= 0 || hit.status != "ready" || !o.optBoolean("ready", true) || hit.title.isBlank()) return null
        return Song().apply {
            id = "nas:${server.hashCode()}:${hit.id}"
            title = hit.title
            singer = hit.artist
            category = "NAS"
            if (hit.hasLyrics) lyricUrl = "/media/${hit.id}/lyrics.lrc"
            sourceFile = if (hit.hasVideo) "video.mp4" else "audio.m4a"
        }
    }

    fun item(song: Song, generation: Long, server: String?): Item {
        val nas = song.id!!.startsWith("nas:")
        val id = if (nas) song.id!!.substringAfterLast(':').toLong() else -1L
        if (nas) check(server != null && song.id == "nas:${server.hashCode()}:$id") { "NAS 已更换，请重新搜索" }
        val video = if (nas) song.sourceFile == "video.mp4" else !PanMediaFilter.isAudio(song.sourceFile!!)
        val base = "/media/$id"
        val media = if (nas) Media(
            video = if (video) "$base/video.mp4" else null,
            audio = "$base/audio.m4a", lyrics = song.lyricUrl?.takeIf { it.isNotBlank() }, meta = "$base/meta.json",
        ) else null
        return Item(
            qid = generation, songId = id, title = song.title.orEmpty(), artist = song.singer.orEmpty(),
            requestedBy = "", state = "current", ready = true, progress = null, stage = null,
            hasLyrics = media?.lyrics != null, dualTrack = video, durationS = null,
            media = media, startedAt = null, hasVideo = video,
        )
    }
}

internal enum class CatalogGroup(val key: String, val label: String) {
    OFFICIAL("official", "官方"), LOCAL("local", "本地"), BAIDU(PanShare.BAIDU, "百度"),
    QUARK(PanShare.QUARK, "夸克"), NAS("nas", "NAS"),
}

internal class CatalogSources(context: Context) {
    val config = ServerConfig(context.getSharedPreferences("catalog", 0))
    // 搜索线程发起的请求挂到当次搜索上，换了关键词就断开，不让慢来源占着线程。
    private val http = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS)
        .eventListener(object : EventListener() {
            override fun callStart(call: Call) { SearchCancel.current.get()?.onCancel(call::cancel) }
        }).build()
    val api = Api(http, config)
    private val panHttp = OkPanHttp(http)
    private val vault = KeystorePanVault(context)
    private val tag = config.clientId.takeLast(6)
    val drives = listOf(BaiduPanDrive(panHttp, vault, tag), QuarkPanDrive(panHttp, vault, tag))
    val index = PanSongIndex.shared(context.filesDir.resolve("pan-songs")) { id -> drives.find { it.id == id } }
    val workers = Executors.newFixedThreadPool(4)

    fun available(song: Song): Boolean {
        val id = song.id ?: return false
        if (id.startsWith("nas:")) return runCatching { CatalogSongs.item(song, 0, config.nasUrl) }.isSuccess
        val drive = drives.find { it.id == id.substringBefore(':') } ?: return false
        return drive.isLoggedIn() && index.allowsFile(drive.id, id.substringAfter(':'), song.sourcePath.orEmpty())
    }

    private val videoHttp = http.newBuilder().callTimeout(0, TimeUnit.SECONDS).build()

    fun resolve(song: Song, reversed: Boolean) = drives.first { it.id == song.id!!.substringBefore(':') }.resolveOwnPlay(
        PanEntry(song.id!!.substringAfter(':'), song.sourceFile!!, false, path = song.sourcePath.orEmpty()),
        if (PanMediaFilter.isAudio(song.sourceFile!!)) TrackMode.SINGLE else TrackMode.DUAL_TRACK,
        CatalogSongs.accompanimentIndex(song, reversed),
    )

    fun programSource(direct: com.kalaktv.tv.play.DirectMedia) = QuarkMediaSource(videoHttp, direct).open()

    fun close() {
        workers.shutdownNow()
        api.shutdown()
    }
}
