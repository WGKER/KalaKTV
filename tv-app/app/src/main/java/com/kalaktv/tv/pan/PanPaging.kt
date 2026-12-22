package com.kalaktv.tv.pan

import org.json.JSONArray
import org.json.JSONObject

/** 一页原始条目；[total] 是接口声明的总数，没给就是 0。 */
data class PanPage(val list: JSONArray?, val total: Long = 0L)

data class PanRows(val rows: List<JSONObject>, val truncated: Boolean)

/**
 * 翻页取全。先取全再过滤，否则一页全是非音视频文件时会显示成空目录。
 * 按 [idKey] 去重：接口若忽略页码、反复返回同一页，就此打住。
 */
fun fetchAllPages(pageSize: Int, maxPages: Int, idKey: String, fetch: (page: Int) -> PanPage): PanRows {
    val rows = ArrayList<JSONObject>()
    val seen = HashSet<String>()
    for (page in 1..maxPages) {
        val p = fetch(page)
        val list = p.list ?: return PanRows(rows, false)
        var added = 0
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val id = o.optString(idKey)
            if (id.isNotEmpty() && !seen.add(id)) continue
            rows.add(o)
            added++
        }
        val done = if (p.total > 0L) rows.size >= p.total else list.length() < pageSize
        if (done || added == 0) return PanRows(rows, false)
    }
    return PanRows(rows, true)
}
