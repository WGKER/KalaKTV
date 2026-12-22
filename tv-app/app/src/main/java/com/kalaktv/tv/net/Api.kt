package com.kalaktv.tv.net

import android.os.Handler
import android.os.Looper
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** HTTP 调用结果。错误体按协议是 `{"detail":{"code","message"}}`，422 时 detail 是数组。 */
data class ApiResult(
    val ok: Boolean,
    val status: Int,
    val json: JSONObject?,
    val text: String?,
    val code: String?,
    val message: String?,
) {
    /** 给用户看的一句话。 */
    val userMessage: String get() = message ?: code ?: if (status <= 0) "连不上服务端" else "出错了（HTTP $status）"
}

/** 服务端 HTTP 接口。回调在主线程。 */
class Api(baseClient: OkHttpClient, private val config: ServerConfig) {
    private val http = baseClient.newBuilder().readTimeout(15, TimeUnit.SECONDS).build()
    private val io = Executors.newFixedThreadPool(3)
    /**
     * 播放用的取数（meta.json、歌词）单独的线程池：不跟页面请求、预取排队。每首一个任务，
     * 换歌时新任务不排在上一首卡住的请求后面（旧任务的结果按 loadGen 丢弃）。
     */
    private val playIo = Executors.newCachedThreadPool()
    /** 列表标记的 meta 预取：一条线程慢慢取，最多同时占一个连接。 */
    private val prefetchIo = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    val base: String? get() = config.baseUrl

    fun url(path: String): String? = base?.let { it.trimEnd('/') + path }

    fun get(path: String, query: Map<String, Any?> = emptyMap(), cb: (ApiResult) -> Unit) =
        call("GET", path, query, null, cb)

    fun post(path: String, body: JSONObject? = null, cb: (ApiResult) -> Unit) = call("POST", path, emptyMap(), body ?: JSONObject(), cb)
    fun put(path: String, body: JSONObject, cb: (ApiResult) -> Unit) = call("PUT", path, emptyMap(), body, cb)
    fun delete(path: String, cb: (ApiResult) -> Unit) = call("DELETE", path, emptyMap(), null, cb)

    /** 同步版本，只在后台线程用。 */
    fun callBlocking(method: String, path: String, query: Map<String, Any?>, body: JSONObject?, baseOverride: String? = null): ApiResult {
        val b = baseOverride ?: base ?: return ApiResult(false, 0, null, null, "no_server", "还没有设置服务端地址")
        val httpUrl = (b.trimEnd('/') + path).toHttpUrlOrNull()
            ?: return ApiResult(false, 0, null, null, "bad_url", "服务端地址不对：$b")
        val u = httpUrl.newBuilder().apply { query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v.toString()) } }.build()
        val req = Request.Builder().url(u).method(method, body?.toString()?.toRequestBody(jsonType)).build()
        return try {
            http.newCall(req).execute().use { r ->
                val text = r.body.string()
                val obj = runCatching { JSONObject(text) }.getOrNull()
                if (r.isSuccessful) ApiResult(true, r.code, obj, text, null, null)
                else {
                    val d = obj?.opt("detail")
                    val (code, msg) = when (d) {
                        is JSONObject -> d.optStr("code") to d.optStr("message")
                        // 第 7 节 #17：错误体统一为 {"detail": {"code", "message"}}；数组是参数校验失败（422）
                        is JSONArray -> "bad_request" to "请求格式不对"
                        else -> null to null
                    }
                    ApiResult(false, r.code, obj, text, code, msg)
                }
            }
        } catch (e: Exception) {
            ApiResult(false, 0, null, null, "network", "连不上服务端（${e.javaClass.simpleName}）")
        }
    }

    /** 取纯文本（歌词）。失败返回 null。 */
    fun textBlocking(path: String): String? {
        val u = url(path) ?: return null
        return try {
            http.newCall(Request.Builder().url(u).build()).execute().use { r -> if (r.isSuccessful) r.body.string() else null }
        } catch (e: Exception) { null }
    }

    private fun call(method: String, path: String, query: Map<String, Any?>, body: JSONObject?, cb: (ApiResult) -> Unit) {
        io.execute {
            val r = callBlocking(method, path, query, body)
            main.post { cb(r) }
        }
    }

    fun background(work: () -> Unit) = io.execute(work)
    fun backgroundPlay(work: () -> Unit) = playIo.execute(work)
    fun backgroundPrefetch(work: () -> Unit) = prefetchIo.execute(work)

    fun shutdown() { io.shutdownNow(); playIo.shutdownNow(); prefetchIo.shutdownNow() }

    // ---- 具体接口（m2-protocol 第 2 节、m1-server） ----

    private val room get() = "/api/rooms/${ServerConfig.ROOM}"

    fun stats(cb: (ApiResult) -> Unit) = get("/api/library/stats", cb = cb)
    /**
     * [artist]：null = 不按歌手过滤（不带这个参数）；"" = 歌手为空的歌（“未知歌手”）。
     * [days]：只要近 N 天入库的。
     */
    fun search(q: String, status: String = "ready", limit: Int = 50, offset: Int = 0,
               artist: String? = null, days: Int? = null, cb: (ApiResult) -> Unit) =
        get("/api/library/search", mapOf("q" to q, "status" to status, "limit" to limit, "offset" to offset,
            "artist" to artist, "days" to days), cb)
    fun artists(limit: Int = 1000, cb: (ApiResult) -> Unit) = get("/api/library/artists", mapOf("limit" to limit), cb)
    fun charts(cb: (ApiResult) -> Unit) = get("/api/charts", cb = cb)
    fun chart(id: String, cb: (ApiResult) -> Unit) = get("/api/charts/${enc(id)}", cb = cb)

    /** [startIfIdle]：点了就唱——房间一侧在同一把锁里判断“没在唱且队列空”，是就直接开唱（响应 started）。 */
    fun enqueue(songId: Long, startIfIdle: Boolean = false, cb: (ApiResult) -> Unit) = post("$room/queue", JSONObject()
        .put("song_id", songId).put("name", ServerConfig.TV_NAME).put("client_id", config.clientId)
        .apply { if (startIfIdle) put("start_if_idle", true) }, cb)
    fun remove(qid: Long, cb: (ApiResult) -> Unit) = delete("$room/queue/$qid", cb)
    fun pin(qid: Long, cb: (ApiResult) -> Unit) = post("$room/queue/$qid/pin", null, cb)
    fun shuffle(queueRev: Long, cb: (ApiResult) -> Unit) =
        post("$room/queue/shuffle", JSONObject().put("queue_rev", queueRev).put("name", ServerConfig.TV_NAME), cb)
    fun undoShuffle(cb: (ApiResult) -> Unit) = post("$room/queue/shuffle/undo", JSONObject().put("name", ServerConfig.TV_NAME), cb)

    fun setLyricsOverlay(songId: Long, overlay: Boolean?, cb: (ApiResult) -> Unit) =
        put("/api/songs/$songId/lyrics-overlay", JSONObject().put("overlay", overlay ?: JSONObject.NULL), cb)
    fun confirmTracks(songId: Long, cb: (ApiResult) -> Unit) = post("/api/songs/$songId/confirm-tracks", null, cb)
    fun swapTracks(songId: Long, cb: (ApiResult) -> Unit) = post("/api/songs/$songId/swap-tracks", null, cb)

    fun netdiskStatus(cb: (ApiResult) -> Unit) = get("/api/netdisk/status", cb = cb)
    fun netdiskTest(cb: (ApiResult) -> Unit) = post("/api/netdisk/test", null, cb)
    fun netdiskSettings(cb: (ApiResult) -> Unit) = get("/api/netdisk/settings", cb = cb)

    // ---- 麦动曲库（官方曲库，m2 之后） ----
    fun maidongStatus(cb: (ApiResult) -> Unit) = get("/api/maidong/status", cb = cb)
    fun maidongSingers(q: String? = null, type: String? = null, area: String? = null, offset: Int = 0, limit: Int = 50,
                       img: Int = 240, cb: (ApiResult) -> Unit) =
        get("/api/maidong/singers", mapOf("q" to q?.ifBlank { null }, "type" to type, "area" to area, "offset" to offset, "limit" to limit, "img" to img), cb)
    fun maidongSingerSongs(id: String, offset: Int = 0, limit: Int = 50, cb: (ApiResult) -> Unit) =
        get("/api/maidong/singers/${enc(id)}/songs", mapOf("offset" to offset, "limit" to limit), cb)
    fun maidongRank(cb: (ApiResult) -> Unit) = get("/api/maidong/rank", cb = cb)
    fun maidongRankSongs(pid: String, offset: Int = 0, limit: Int = 50, cb: (ApiResult) -> Unit) =
        get("/api/maidong/rank/${enc(pid)}/songs", mapOf("offset" to offset, "limit" to limit), cb)
    fun maidongSongs(q: String? = null, offset: Int = 0, limit: Int = 50, cb: (ApiResult) -> Unit) =
        get("/api/maidong/songs", mapOf("q" to q?.ifBlank { null }, "offset" to offset, "limit" to limit), cb)
    fun maidongOrder(musicno: String, cb: (ApiResult) -> Unit) = post("/api/maidong/order/${enc(musicno)}", null, cb)

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
