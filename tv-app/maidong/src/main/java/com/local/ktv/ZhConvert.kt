package com.local.ktv

import android.content.Context

/**
 * 繁 -> 簡 單字對應。
 *
 * 資料來源: OpenCC `TSCharacters.txt`（Apache-2.0），已精簡為單字映射,
 * 打包在 `assets/zh_tw2s.txt`, 每行兩個字: 第一字為繁體, 第二字為簡體。
 *
 * 用途: 雲端曲庫(muse.db)是簡體, 本地檔名多為繁體, 讓兩邊都能互相命中。
 */
object ZhConvert {

    @Volatile
    private var table: Map<Char, Char>? = null

    private fun ensure(context: Context) {
        if (table != null) return
        synchronized(this) {
            if (table != null) return
            val map = HashMap<Char, Char>(4096)
            runCatching {
                context.applicationContext.assets.open("zh_tw2s.txt").bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.length >= 2) map[line[0]] = line[1]
                    }
                }
            }
            table = map
        }
    }

    /** 逐字轉簡體; 若無任何字被轉換則回傳原字串(省記憶體)。 */
    fun toSimplified(context: Context, text: String): String {
        if (text.isEmpty()) return text
        ensure(context)
        val map = table ?: return text
        val out = StringBuilder(text.length)
        var changed = false
        for (ch in text) {
            val simplified = map[ch]
            if (simplified != null) {
                out.append(simplified)
                changed = true
            } else {
                out.append(ch)
            }
        }
        return if (changed) out.toString() else text
    }

    /**
     * 寬鬆比對: 原文、簡體化後的原文, 任一包含「關鍵字」或「簡體化關鍵字」即命中。
     * 這樣輸入繁體可命中簡體曲庫, 輸入簡體也能命中繁體檔名。
     */
    fun containsLoose(context: Context, haystack: String?, needle: String, simplifiedNeedle: String): Boolean {
        val text = haystack ?: return false
        if (text.contains(needle, true)) return true
        if (simplifiedNeedle.isNotEmpty() && text.contains(simplifiedNeedle, true)) return true
        val simplifiedText = toSimplified(context, text)
        return simplifiedText !== text && simplifiedText.contains(simplifiedNeedle, true)
    }
}
