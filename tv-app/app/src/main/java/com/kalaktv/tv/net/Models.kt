package com.kalaktv.tv.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * 协议数据结构，字段与 docs/m2-protocol.md 第 1 节一一对应。
 * 解析一律宽松：缺字段给默认值，不抛异常（服务端字段增减不应让电视崩溃）。
 */

data class Media(val video: String?, val audio: String?, val lyrics: String?, val meta: String?)

data class Item(
    val qid: Long,
    val songId: Long,
    val title: String,
    val artist: String,
    val requestedBy: String,
    val state: String,          // queued / reserved / current
    val ready: Boolean,
    val progress: Double?,      // 0..1，预约中的处理进度
    val stage: String?,
    val hasLyrics: Boolean,
    val dualTrack: Boolean,
    val durationS: Double?,
    val media: Media?,
    val startedAt: Long?,
    // 第 7 节补口：以下字段与 Song 同义，电视不再为它们额外拉 meta.json / /api/songs/{id}
    val hasVideo: Boolean = true,
    val needsReview: Boolean = false,
    val sourceKind: String? = null,
    val sourceDisk: String? = null,
    val createdAt: Long? = null,
    val lyricsMode: String? = null,
    val lyricsOverlay: Boolean? = null,
    /** 最终该不该叠歌词（电视只看这个）；歌未备好时 null。 */
    val overlayEffective: Boolean? = null,
    /** 这首被重唱的次数（服务端每接受一次重唱加一，电视不在线也加）；老服务端没有这个字段时为 0。 */
    val restarts: Int = 0,
    /** meta.json 被服务端改写的次数（对调音轨等）；变大时电视重取 meta 换声道落位。老服务端没有为 0。 */
    val metaRev: Int = 0,
    /** 在线来源的站点：bilibili / youtube / 其它域名；本地、网盘为 null。 */
    val sourceSite: String? = null,
) {
    val sourceText: String? get() = sourceLabel(sourceKind, sourceDisk, sourceSite)
    companion object {
        fun parse(o: JSONObject): Item {
            val m = o.optJSONObject("media")
            return Item(
                qid = o.optLong("qid", -1),
                songId = o.optLong("song_id", -1),
                title = o.optStr("title") ?: "",
                artist = o.optStr("artist") ?: "",
                requestedBy = o.optStr("requested_by") ?: "",
                state = o.optStr("state") ?: "queued",
                ready = o.optBoolean("ready", false),
                progress = o.optDoubleOrNull("progress"),
                stage = o.optStr("stage"),
                hasLyrics = o.optBoolean("has_lyrics", false),
                dualTrack = o.optBoolean("dual_track", false),
                durationS = o.optDoubleOrNull("duration"),
                media = m?.let { Media(it.optStr("video"), it.optStr("audio"), it.optStr("lyrics"), it.optStr("meta")) },
                startedAt = if (o.has("started_at") && !o.isNull("started_at")) o.optLong("started_at") else null,
                hasVideo = o.optBoolean("has_video", m?.optStr("video") != null),
                needsReview = o.optBoolean("needs_review", false),
                sourceKind = o.optStr("source_kind"),
                sourceDisk = o.optStr("source_disk"),
                createdAt = o.optLongOrNull("created_at"),
                lyricsMode = o.optStr("lyrics_mode"),
                lyricsOverlay = o.optBoolOrNull("lyrics_overlay"),
                overlayEffective = o.optBoolOrNull("lyrics_overlay_effective"),
                restarts = o.optInt("restarts", 0),
                metaRev = o.optInt("meta_rev", 0),
                sourceSite = o.optStr("source_site"),
            )
        }
    }
}

data class Settings(
    val vocal: String = "accomp",
    // 房间设置 lyrics 已废弃（第 7 节 #2）：叠不叠只看 current.lyrics_overlay_effective，这里不再解析
    val paused: Boolean = false,
    val micVolume: Int = 80,
    val musicVolume: Int = 60,
    val reverb: String = "mid",
    val autoStart: Boolean = false,
) {
    val original: Boolean get() = vocal == "original"

    companion object {
        fun parse(o: JSONObject?): Settings {
            if (o == null) return Settings()
            val d = Settings()
            return Settings(
                vocal = o.optStr("vocal") ?: d.vocal,
                paused = o.optBoolean("paused", d.paused),
                micVolume = o.optInt("mic_volume", d.micVolume),
                musicVolume = o.optInt("music_volume", d.musicVolume),
                reverb = o.optStr("reverb") ?: d.reverb,
                autoStart = o.optBoolean("auto_start", d.autoStart),
            )
        }
    }
}

data class Mic(val id: String, val name: String)

data class Presence(val tv: Boolean = false, val phones: Int = 0, val mics: List<Mic> = emptyList()) {
    companion object {
        fun parse(o: JSONObject?): Presence {
            if (o == null) return Presence()
            val mics = o.optJSONArray("mics").objects().map { Mic(it.optStr("id") ?: "", it.optStr("name") ?: "") }
            return Presence(o.optBoolean("tv", false), o.optInt("phones", 0), mics)
        }
    }
}

/** 队列部分（QueueBody）。 */
data class QueueState(
    val queueRev: Long = -1,
    val shuffleUndo: Boolean = false,
    val current: Item? = null,
    val queue: List<Item> = emptyList(),
    val reserved: List<Item> = emptyList(),
) {
    /** 界面稿“接下来”= queue 后接 reserved。 */
    val upcoming: List<Item> get() = queue + reserved

    companion object {
        fun parse(o: JSONObject): QueueState = QueueState(
            queueRev = o.optLong("queue_rev", -1),
            shuffleUndo = o.optBoolean("shuffle_undo", false),
            current = o.optJSONObject("current")?.let(Item::parse),
            queue = o.optJSONArray("queue").objects().map(Item::parse),
            reserved = o.optJSONArray("reserved").objects().map(Item::parse),
        )
    }
}

/** 曲库搜索结果 Song。 */
data class Song(
    val id: Long,
    val title: String,
    val artist: String,
    val status: String,
    val ready: Boolean,
    val progress: Double?,
    val stage: String?,
    val hasLyrics: Boolean,
    val hasVideo: Boolean,
    val dualTrack: Boolean,
    val needsReview: Boolean,
    val durationS: Double?,
    val sourceKind: String? = null,
    val sourceDisk: String? = null,
    val createdAt: Long? = null,
    val lyricsMode: String? = null,
    val sourceSite: String? = null,
) {
    val sourceText: String? get() = sourceLabel(sourceKind, sourceDisk, sourceSite)

    companion object {
        fun parse(o: JSONObject) = Song(
            id = o.optLong("id", -1),
            title = o.optStr("title") ?: "",
            artist = o.optStr("artist") ?: "",
            status = o.optStr("status") ?: "",
            ready = o.optBoolean("ready", false),
            progress = o.optDoubleOrNull("progress"),
            stage = o.optStr("stage"),
            hasLyrics = o.optBoolean("has_lyrics", false),
            hasVideo = o.optBoolean("has_video", true),
            dualTrack = o.optBoolean("dual_track", false),
            needsReview = o.optBoolean("needs_review", false),
            durationS = o.optDoubleOrNull("duration"),
            sourceKind = o.optStr("source_kind"),
            sourceDisk = o.optStr("source_disk"),
            createdAt = o.optLongOrNull("created_at"),
            lyricsMode = o.optStr("lyrics_mode"),
            sourceSite = o.optStr("source_site"),
        )
    }
}

data class Chart(
    val id: String,
    val source: String,
    val name: String?,
    val count: Int,
    val updatedAt: Long?,
    val error: String?,
    val configured: Boolean,
) {
    companion object {
        fun parse(o: JSONObject) = Chart(
            id = o.optStr("id") ?: "",
            source = o.optStr("source") ?: "",
            name = o.optStr("name"),
            count = o.optInt("count", 0),
            updatedAt = if (o.isNull("updated_at")) null else o.optLong("updated_at"),
            error = o.optStr("error"),
            configured = o.optBoolean("configured", true),
        )
    }
}

data class ChartEntry(
    val rank: Int,
    val title: String,
    val artist: String,
    val localState: String,     // ready / processing / missing / failed
    val songId: Long?,
    val progress: Double?,
    val findQuery: String?,
    val pendingId: Long?,
    val pendingStatus: String?,
) {
    companion object {
        fun parse(o: JSONObject): ChartEntry {
            val l = o.optJSONObject("local")
            val f = o.optJSONObject("find")
            return ChartEntry(
                rank = o.optInt("rank", 0),
                title = o.optStr("title") ?: "",
                artist = o.optStr("artist") ?: "",
                localState = l?.optStr("state") ?: "missing",
                songId = l?.let { if (it.has("song_id") && !it.isNull("song_id")) it.optLong("song_id") else null },
                progress = l?.optDoubleOrNull("progress"),
                findQuery = f?.optStr("query"),
                pendingId = f?.let { if (it.isNull("pending_id")) null else it.optLong("pending_id") },
                pendingStatus = f?.optStr("pending_status"),
            )
        }
    }
}

data class LibraryStats(val ready: Int = 0, val processing: Int = 0, val pending: Int = 0, val failed: Int = 0, val total: Int = 0,
                        val newDays: Int = 7, val newCount: Int? = null) {
    companion object {
        fun parse(o: JSONObject) = LibraryStats(
            o.optInt("ready"), o.optInt("processing"), o.optInt("pending"), o.optInt("failed"), o.optInt("total"),
            o.optJSONObject("new")?.optInt("days", 7) ?: 7, o.optJSONObject("new")?.optInt("count"),
        )
    }
}

/** 歌星（GET /api/library/artists）。点进去用 [param] 调 search?artist=，不要用 name（“未知歌手”的 param 是空串）。 */
data class Artist(val name: String, val count: Int, val param: String, val unknown: Boolean) {
    companion object {
        fun parse(o: JSONObject): Artist {
            val name = o.optStr("name") ?: ""
            val unknown = o.optBoolean("unknown", false)
            // 老服务端没有 artist_param：已知歌手退回用 name（空串会变成“只搜无歌手的歌”）
            return Artist(name, o.optInt("count", 0), o.optStr("artist_param") ?: if (unknown) "" else name, unknown)
        }
    }
}

/** 网盘连接状态（GET /api/netdisk/status、POST /api/netdisk/test）。 */
data class NetdiskStatus(
    val enabled: Boolean, val configured: Boolean, val reachable: Boolean, val adminUrl: String?,
    val error: String?, val checkedAt: Long?, val checking: Boolean, val mounts: List<Mount>,
) {
    /** status：ok / login_expired / unreachable / disabled（其他值原样当“未知”）。 */
    data class Mount(val name: String, val kind: String, val status: String, val error: String?)

    companion object {
        fun parse(o: JSONObject) = NetdiskStatus(
            enabled = o.optBoolean("enabled", false),
            configured = o.optBoolean("configured", o.optBoolean("enabled", false)),   // 老服务端只有 enabled
            reachable = o.optBoolean("reachable", false),
            adminUrl = o.optStr("admin_url"),
            error = o.optStr("error"),
            checkedAt = o.optLongOrNull("checked_at"),
            checking = o.optBoolean("checking", false),
            mounts = o.optJSONArray("mounts").objects().map {
                Mount(it.optStr("name") ?: it.optStr("path") ?: "", it.optStr("kind") ?: "netdisk", it.optStr("status") ?: "", it.optStr("error"))
            },
        )
    }
}

/** 来源标：在线来源按 source_site（B站 / YouTube / 域名），网盘写盘名，其余按 source_kind。 */
fun sourceLabel(kind: String?, disk: String?, site: String? = null): String? = when {
    site == "bilibili" -> "B站"
    site == "youtube" -> "YouTube"
    !site.isNullOrBlank() -> site.removePrefix("www.")
    else -> sourceKindLabel(kind, disk)
}

private fun sourceKindLabel(kind: String?, disk: String?): String? = when (kind) {
    "netdisk" -> disk ?: "网盘"
    "inbox" -> "收件箱"
    "url" -> "在线链接"
    "chart" -> "榜单"
    else -> null
}

// ---- org.json 小工具 ----

/** optString 对 null 会返回字符串 "null"，这里统一成 Kotlin null。 */
fun JSONObject.optStr(k: String): String? = if (!has(k) || isNull(k)) null else optString(k)

fun JSONObject.optLongOrNull(k: String): Long? = if (!has(k) || isNull(k)) null else optLong(k)
fun JSONObject.optBoolOrNull(k: String): Boolean? = if (!has(k) || isNull(k)) null else optBoolean(k)

fun JSONObject.optDoubleOrNull(k: String): Double? {
    if (!has(k) || isNull(k)) return null
    val d = optDouble(k)
    return if (d.isNaN() || d.isInfinite()) null else d
}

fun JSONArray?.objects(): List<JSONObject> {
    if (this == null) return emptyList()
    val out = ArrayList<JSONObject>(length())
    for (i in 0 until length()) optJSONObject(i)?.let(out::add)
    return out
}
