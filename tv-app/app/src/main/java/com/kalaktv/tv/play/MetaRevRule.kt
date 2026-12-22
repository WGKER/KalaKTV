package com.kalaktv.tv.play

/** 第 7.2 节 #38：同一首的 meta_rev 比已追到的大才重取 meta.json；换歌、相等、变小（重连旧快照）都不取。 */
object MetaRevRule {
    fun next(curQid: Long, rev: Int, playingQid: Long?, want: Int): Int? =
        if (curQid == playingQid && rev > want) rev else null
}
