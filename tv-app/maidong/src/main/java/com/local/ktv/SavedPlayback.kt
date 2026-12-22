package com.local.ktv

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject

/**
 * 退到后台时落盘的播放现场。内存小的电视常把后台进程杀掉，重新打开时靠它接着放。
 *
 * 只用一次：回到前台、重新打开或主动退出后就清掉。电视重启过或隔了太久都当成新的一场，
 * 照旧从已点列表开头放。用开机后经过的时间计时，不受电视时钟不准的影响。
 */
internal class SavedPlayback(val song: Song, val positionMs: Int, val playing: Boolean, val random: Boolean) {
    companion object {
        private const val MAX_AGE_MS = 12 * 3600_000L

        /** 参数里的时间都是开机后经过的毫秒数，boot 是开机次数。 */
        internal fun fresh(savedBoot: Int, savedAt: Long, boot: Int, now: Long): Boolean =
            savedBoot == boot && now - savedAt in 0..MAX_AGE_MS

        private fun prefs(context: Context) = context.getSharedPreferences("saved_playback", Context.MODE_PRIVATE)
        private fun bootCount(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

        fun save(context: Context, state: SavedPlayback) = prefs(context).edit()
            .putString("song", state.song.toJson().toString())
            .putInt("position", state.positionMs)
            .putBoolean("playing", state.playing)
            .putBoolean("random", state.random)
            .putInt("boot", bootCount(context))
            .putLong("at", SystemClock.elapsedRealtime())
            .apply()

        fun clear(context: Context) = prefs(context).edit().clear().apply()

        /** 取出并清掉；没有或已经过期返回 null。 */
        fun take(context: Context): SavedPlayback? {
            val prefs = prefs(context)
            val json = prefs.getString("song", null) ?: return null
            val valid = fresh(prefs.getInt("boot", -1), prefs.getLong("at", 0), bootCount(context), SystemClock.elapsedRealtime())
            val state = if (!valid) null else runCatching {
                SavedPlayback(Song.fromJson(JSONObject(json)), prefs.getInt("position", 0).coerceAtLeast(0),
                    prefs.getBoolean("playing", true), prefs.getBoolean("random", false))
            }.getOrNull()
            clear(context)
            return state
        }
    }
}
