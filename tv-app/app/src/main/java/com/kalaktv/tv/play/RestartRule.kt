package com.kalaktv.tv.play

import org.json.JSONObject

/**
 * 重唱计数 `restarts`（m2-protocol “重唱计数”与第 7.1 节 #31）的电视端规则，抽出来便于单测。
 *
 * - 本遍播放记下开始时 current.restarts；
 * - `queue`/`snapshot` 里同一 qid 的 restarts 比本地大 → 从头重播，丢弃待补发的 ended / play_error；
 * - `command{restart}` 带 restarts 时只在比本地大时重唱（queue 广播可能先到、已经重唱过）；不带时（老服务端）按又重唱了一次；
 * - 上报 ended / play_error 带上本遍的 restarts；服务端回 stale_restart 时不提示。
 */
object RestartRule {
    /** 状态更新后要不要本地重唱：返回新的计数，null = 不用。 */
    fun fromState(curQid: Long?, curRestarts: Int, playingQid: Long?, local: Int): Int? =
        if (curQid != null && curQid == playingQid && curRestarts > local) curRestarts else null

    /** 收到 restart 命令：返回新的计数，null = 已经重唱过这一次，忽略。 */
    fun fromCommand(msg: JSONObject, local: Int): Int? {
        if (!msg.has("restarts") || msg.isNull("restarts")) return local + 1
        val n = msg.optInt("restarts", local + 1)
        return if (n > local) n else null
    }

    fun report(type: String, qid: Long, restarts: Int, message: String? = null): JSONObject =
        JSONObject().put("type", type).put("qid", qid).put("restarts", restarts).also { if (message != null) it.put("message", message) }

    fun isStale(err: JSONObject): Boolean = err.optString("type") == "error" && err.optString("code") == "stale_restart"
}
