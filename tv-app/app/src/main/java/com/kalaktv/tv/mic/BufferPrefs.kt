package com.kalaktv.tv.mic

import android.content.SharedPreferences

/** 键值存储的最小抽象，单测里用内存实现，运行时包一层 SharedPreferences。 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

class PrefsStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
}

/**
 * 按手机 id 保存的缓冲档位（协议 3.3）：最多 [maxIds] 个 id，超出删最久没用的。
 * “用”= 新连接套用（[get]）或被设置（[set]）。档位 0（自动）是默认值，不占位置。
 * 存储格式：`id=ms;id=ms;…`，从旧到新（顺序就是最近使用的先后）。id 只含 `[A-Za-z0-9_-]`，不会和分隔符冲突；
 * 读到不合法的条目直接丢掉。线程安全。
 */
class BufferPrefs(private val store: KeyValueStore, private val maxIds: Int = MAX_IDS) {
    companion object {
        const val MAX_IDS = 32
        private const val KEY = "mic_buffer_ms"
        private val ID_OK = Regex("[A-Za-z0-9_-]{1,64}")
    }

    private val map = LinkedHashMap<String, Int>()   // 迭代顺序 = 从最久没用到最近用过

    init {
        store.getString(KEY)?.split(';')?.forEach { e ->
            val i = e.indexOf('=')
            if (i <= 0) return@forEach
            val id = e.substring(0, i)
            val ms = e.substring(i + 1).toIntOrNull() ?: return@forEach
            if (ID_OK.matches(id) && ms != 0 && CtlProtocol.validBufferMs(ms)) { map.remove(id); map[id] = ms }
        }
        while (map.size > maxIds) map.remove(map.keys.first())
    }

    /** 这个 id 的档位（0 = 自动 / 没存过）。存过的 id 算“用了一次”，记为最近使用。 */
    @Synchronized fun get(id: String): Int {
        val ms = map.remove(id) ?: return 0
        map[id] = ms
        save()
        return ms
    }

    /** 只看不算“用”。 */
    @Synchronized fun peek(id: String): Int = map[id] ?: 0

    /** 设档位；值不合法返回 false 且不改。0 = 恢复自动（删掉这条）。 */
    @Synchronized fun set(id: String, ms: Int): Boolean {
        if (!ID_OK.matches(id) || !CtlProtocol.validBufferMs(ms)) return false
        map.remove(id)
        if (ms != 0) {
            map[id] = ms
            while (map.size > maxIds) map.remove(map.keys.first())
        }
        save()
        return true
    }

    @Synchronized fun ids(): List<String> = map.keys.toList()

    private fun save() { store.putString(KEY, map.entries.joinToString(";") { "${it.key}=${it.value}" }) }
}
