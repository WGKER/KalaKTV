package com.kalaktv.tv.play

/**
 * 歌词叠不叠（m2-protocol 第 7 节 #1、#2）：只有每首歌一层。
 *
 * - 叠不叠只看当前项的 `lyrics_overlay_effective`（服务端已按 lyrics_mode 与用户覆盖值算好）；
 *   为 null（老服务端没有这个字段，或歌还没备好）时按“有歌词就叠”；
 * - 这首没有可叠的 LRC：叠不出来，菜单里这一格置灰（稿 T4B 第三种）；
 * - 房间设置 `lyrics` 已废弃，不读也不写。
 */
object LyricsPolicy {
    enum class MenuState { ON, OFF, NONE }

    fun overlay(effective: Boolean?, itemHasLyrics: Boolean): Boolean = effective ?: itemHasLyrics

    fun menuState(overlay: Boolean, hasLrc: Boolean): MenuState = when {
        !hasLrc -> MenuState.NONE
        overlay -> MenuState.ON
        else -> MenuState.OFF
    }
}
