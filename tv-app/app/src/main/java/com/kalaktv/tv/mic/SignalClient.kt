package com.kalaktv.tv.mic

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 指数退避（0.5 s 起，翻倍，封顶 10 s；连上后归零）。纯 Kotlin，可单测。 */
class Backoff(private val initialMs: Long = 500L, private val maxMs: Long = 10_000L) {
    private var cur = initialMs
    fun next(): Long { val w = cur; cur = (cur * 2).coerceAtMost(maxMs); return w }
    fun reset() { cur = initialMs }
}

/**
 * 麦克风信令 WebSocket `/ws/signal?room=default&role=tv`（m2 协议第 4 节，M3 协议第 4 节第 5 条）。
 *
 * - 心跳：服务端的信令通道不发应用层心跳，也不回应应用层 ping（非 offer/answer/ice 一律丢弃），
 *   所以用 WebSocket 协议层 ping：[PING_INTERVAL_MS] 发一次，下一个周期还没收到 pong 就判死（OkHttp 的实现），
 *   从最后一次正常到判死最长约 2 个周期 = 40 s。
 * - 断线按 [Backoff] 重连；4000（被另一台电视顶替）和 4400（参数非法）不重连，回调 [Listener.onStopped]。
 * - 回调都在主线程；[Listener.onMessage] 收到已解析的 JSON 对象。
 */
class SignalClient(
    baseClient: OkHttpClient,
    private val listener: Listener,
) {
    interface Listener {
        fun onMessage(msg: JSONObject)
        /** 信令连上了（含重连）。 */
        fun onOpen() {}
        /** 信令断了、正在退避重连。 */
        fun onRetry(reason: String, inMs: Long) {}
        /** 不再重连：4000 被顶替（replaced=true）或 4400 / 其它不可恢复。 */
        fun onStopped(code: Int, replaced: Boolean) {}
    }

    companion object {
        private const val TAG = "KalaMicSig"
        const val PING_INTERVAL_MS = 20_000L

        /** `ws(s)://host/ws/signal?room=default&role=tv&id=<电视 id>`。 */
        fun urlFor(base: String, tvId: String, room: String = "default"): String {
            val ws = if (base.startsWith("https://")) "wss://" + base.removePrefix("https://") else "ws://" + base.removePrefix("http://")
            return ws.trimEnd('/') + "/ws/signal?room=$room&role=tv&id=$tvId"
        }
    }

    private val http = baseClient.newBuilder()
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
        .build()
    private val main = Handler(Looper.getMainLooper())
    private val backoff = Backoff()
    private var ws: WebSocket? = null
    private var url: String? = null
    private var gen = 0

    val running: Boolean get() = url != null

    fun start(wsUrl: String) {
        stop()
        url = wsUrl
        backoff.reset()
        connect()
    }

    fun stop() {
        gen++
        main.removeCallbacksAndMessages(null)
        ws?.close(1000, "bye")
        ws = null
        url = null
    }

    /** 发一条信令消息；没连上返回 false。 */
    fun send(o: JSONObject): Boolean = ws?.send(o.toString()) ?: false

    private fun connect() {
        val u = url ?: return
        val my = ++gen
        ws = http.newWebSocket(Request.Builder().url(u).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post { if (my == gen) { backoff.reset(); listener.onOpen() } }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val o = runCatching { JSONObject(text) }.getOrNull() ?: return
                main.post { if (my == gen) listener.onMessage(o) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                main.post { if (my == gen) closed(code, reason) }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { if (my == gen) closed(code, reason) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post { if (my == gen) closed(-1, t.message ?: t.javaClass.simpleName) }
            }
        })
    }

    private fun closed(code: Int, reason: String) {
        gen++                                  // 作废这条连接上其余的回调
        ws = null
        Log.i(TAG, "信令关闭 code=$code reason=$reason")
        if (code == 4000 || code == 4400) {
            url = null
            listener.onStopped(code, code == 4000)
            return
        }
        val wait = backoff.next()
        listener.onRetry(reason.ifBlank { "连接断开" }, wait)
        val my = gen
        main.postDelayed({ if (my == gen && url != null) connect() }, wait)
    }
}
