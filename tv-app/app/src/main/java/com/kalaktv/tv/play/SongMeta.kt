package com.kalaktv.tv.play

import com.kalaktv.tv.audio.MixRouting
import com.kalaktv.tv.audio.VocalKind
import com.kalaktv.tv.net.optStr
import org.json.JSONObject

/**
 * `/media/{id}/meta.json` 里电视要用的部分（m1-server“三类字幕”、package 阶段）。
 * 声道落位来自 audio.instrumental_channels / vocal_channels，不写死布局。
 */
data class SongMeta(
    val title: String,
    val artist: String,
    val hasVideo: Boolean,
    val hasLyrics: Boolean,
    val lyricsMode: String?,          // burned / lrc / none / null（老库）
    val lyricsOverlay: Boolean?,      // 用户覆盖值
    val overlayEffective: Boolean,    // 服务端算好的“该不该叠”
    val dualTrack: Boolean,
    val needsReview: Boolean,
    val trackLayout: String,          // streams / lr_split / single
    val layout: String,
    val channels: Int,
    val routing: MixRouting?,
    val routingError: String?,
    val sourceKind: String?,
    val sourceUrl: String?,
    val sourceDisk: String? = null,
) {
    val sourceText: String? get() = sourceDisk ?: sourceLabel(sourceKind, sourceUrl)

    /** 歌曲条目上的字幕类别标记（界面稿 .chip）。 */
    val lyricsChip: LyricsChip get() = chipFor(lyricsMode, hasLyrics, dualTrack, hasVideo)

    companion object {
        fun parse(o: JSONObject): SongMeta {
            val a = o.optJSONObject("audio")
            var routing: MixRouting? = null
            var err: String? = null
            if (a == null) err = "meta.json 缺少 audio"
            else {
                val inst = a.optJSONArray("instrumental_channels")
                val voc = a.optJSONArray("vocal_channels")
                if (inst == null || voc == null || inst.length() < 2 || voc.length() < 2) err = "meta.json 缺少声道落位"
                else routing = MixRouting(
                    listOf(inst.optInt(0, -1), inst.optInt(1, -1)),
                    listOf(voc.optInt(0, -1), voc.optInt(1, -1)),
                    VocalKind.parse(a.optStr("vocal_kind")),
                )
            }
            val src = o.optJSONObject("source")
            return SongMeta(
                title = o.optStr("title") ?: "",
                artist = o.optStr("artist") ?: "",
                hasVideo = o.optBoolean("has_video", true),
                hasLyrics = o.optBoolean("has_lyrics", false),
                lyricsMode = o.optStr("lyrics_mode"),
                lyricsOverlay = if (!o.has("lyrics_overlay") || o.isNull("lyrics_overlay")) null else o.optBoolean("lyrics_overlay"),
                overlayEffective = o.optBoolean("lyrics_overlay_effective", false),
                dualTrack = o.optBoolean("dual_track", false),
                needsReview = o.optBoolean("needs_review", false),
                trackLayout = o.optStr("track_layout") ?: "single",
                layout = a?.optStr("layout") ?: "?",
                channels = a?.optInt("channels", -1) ?: -1,
                routing = routing,
                routingError = err,
                sourceKind = src?.optStr("kind"),
                sourceUrl = src?.optStr("url"),
            )
        }

        fun chipFor(mode: String?, hasLyrics: Boolean, dualTrack: Boolean, hasVideo: Boolean): LyricsChip = when (mode) {
            "burned" -> LyricsChip.MV
            "lrc" -> LyricsChip.LRC
            "none" -> LyricsChip.NONE
            // 没有 lyrics_mode 的情形（搜索结果 Song 不带这个字段）：按 m1 的判定规则近似
            else -> when {
                dualTrack && hasVideo -> LyricsChip.MV
                hasLyrics -> LyricsChip.LRC
                else -> LyricsChip.NONE
            }
        }

        /** 来源的简短说明（“B站”“收件箱”…）。meta 里只有 kind/url，没有网盘名（见报告的协议缺口）。 */
        fun sourceLabel(kind: String?, url: String?): String? {
            val u = url?.lowercase().orEmpty()
            return when {
                "bilibili" in u || "b23.tv" in u -> "B站"
                "youtube" in u || "youtu.be" in u -> "YouTube"
                kind == "netdisk" -> "网盘"
                kind == "inbox" -> "收件箱"
                kind == "url" -> "链接"
                kind == "chart" -> "榜单"
                else -> null
            }
        }
    }
}

enum class LyricsChip(val label: String) { LRC("有歌词"), MV("MV字幕"), NONE("无歌词") }
