package com.kalaktv.tv.local

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 零外部依赖的轻量 HTTP/1.1 + RFC 6455 WebSocket 服务端，运行在电视本机。
 * 用于无 NAS / 混合模式下承载手机点歌页、房间队列 HTTP/WS 与麦克风信令。
 */
class LocalHttpServer(
    private val httpHandler: (HttpRequest) -> HttpResponse,
    private val wsHandler: (WsConn, HttpRequest) -> WsListener?,
    private val options: Options = Options(),
) {
    /** 时限与上限；测试里调小。 */
    data class Options(
        /** 同时在处理的连接数（含 WebSocket）。 */
        val maxConnections: Int = 64,
        /** 整个请求（请求行、头、正文）读完的时限。 */
        val requestTimeoutMs: Long = 15_000,
        /** 单次写卡住超过这么久就断开。 */
        val writeTimeoutMs: Long = 10_000,
        /** 服务端心跳 {"type":"hb"} 间隔（m2-protocol 3.1）。 */
        val heartbeatMs: Long = 15_000,
        /** 控制通道这么久没收到任何消息就以 4003 断开。 */
        val idleTimeoutMs: Long = 45_000,
        val serverSocketFactory: () -> ServerSocket = { ServerSocket() },
        val log: (String) -> Unit = { android.util.Log.w("KalaLocalHttp", it) },
    )

    data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun bodyText(): String = String(body, StandardCharsets.UTF_8)
        fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]
    }

    data class HttpResponse(
        val status: Int = 200,
        val contentType: String = "application/json; charset=utf-8",
        val body: ByteArray = ByteArray(0),
        val headers: Map<String, String> = emptyMap(),
        /** 非空时正文改为流式发送这个文件（大文件不进内存），[body] 忽略。 */
        val file: java.io.File? = null,
    ) {
        companion object {
            fun json(text: String, status: Int = 200) =
                HttpResponse(status, "application/json; charset=utf-8", text.toByteArray(StandardCharsets.UTF_8))

            fun error(status: Int, code: String, message: String, extra: JSONObject? = null): HttpResponse {
                val detail = JSONObject().put("code", code).put("message", message)
                extra?.let { e -> e.keys().forEach { detail.put(it, e.get(it)) } }
                return json(JSONObject().put("detail", detail).toString(), status)
            }

            fun bytes(data: ByteArray, contentType: String, extraHeaders: Map<String, String> = emptyMap()) =
                HttpResponse(200, contentType, data, extraHeaders)

            fun file(f: java.io.File, contentType: String, extraHeaders: Map<String, String> = emptyMap()) =
                HttpResponse(200, contentType, ByteArray(0), extraHeaders, f)

            fun redirect(location: String) =
                HttpResponse(302, "text/plain; charset=utf-8", ByteArray(0), mapOf("Location" to location))
        }
    }

    interface WsListener {
        /**
         * true：这条连接 [Options.idleTimeoutMs] 内没收到任何消息就以 4003 关闭。
         * false：不要求发消息，但连协议层 pong 都没有（半开连接）超过同样时间就断开。
         */
        val idleTimeout: Boolean get() = false
        fun onOpen(conn: WsConn) {}
        fun onText(conn: WsConn, text: String) {}
        fun onClose(conn: WsConn, code: Int, reason: String) {}
    }

    private class Frame(val opcode: Int, val payload: ByteArray)

    /**
     * 一条 WebSocket 连接。发送只进出站队列、由自己的写线程落到 socket 上，任何调用者（包括电视主线程、
     * 持有房间锁的广播）都不会阻塞在网络上；积压超限、写卡住、关闭握手超时都由看门狗直接断开。
     */
    class WsConn internal constructor(private val socket: Socket, private val out: OutputStream) {
        private val queue = LinkedBlockingDeque<Frame>()
        private val queuedBytes = AtomicLong()
        private val closing = AtomicBoolean(false)
        private val writer = Thread(::writeLoop, "kala-local-ws-write").apply { isDaemon = true }

        /** 当前这次写开始的时间，0 = 没在写。 */
        @Volatile internal var writingSince = 0L
        @Volatile internal var closeDeadline = 0L
        @Volatile internal var lastReceived = now()
        /** 最近一次收到任何帧（含 pong）。 */
        @Volatile internal var lastFrame = now()
        @Volatile internal var lastHeartbeat = now()
        @Volatile internal var idleTimeout = false
        @Volatile internal var closeCode = 1000
        @Volatile internal var closeReason = ""

        val isOpen: Boolean get() = !closing.get() && !socket.isClosed

        internal fun start() = writer.start()

        fun send(text: String): Boolean {
            if (!isOpen) return false
            if (queue.size >= MAX_QUEUE || queuedBytes.get() >= MAX_QUEUE_BYTES) {
                close(CLOSE_SLOW, "slow consumer")
                return false
            }
            enqueue(Frame(0x1, text.toByteArray(StandardCharsets.UTF_8)))
            return true
        }

        fun sendPong(payload: ByteArray) {
            if (isOpen && queue.size < MAX_QUEUE) enqueue(Frame(0xA, payload))
        }

        internal fun sendPing() {
            if (isOpen && queue.size < MAX_QUEUE) enqueue(Frame(0x9, ByteArray(0)))
        }

        /** 丢掉积压、排一个关闭帧；不做 I/O，立即返回。 */
        fun close(code: Int = 1000, reason: String = "") {
            if (!closing.compareAndSet(false, true)) return
            closeCode = code
            closeReason = reason
            closeDeadline = now() + CLOSE_GRACE_MS
            val r = reason.toByteArray(StandardCharsets.UTF_8).let { if (it.size > 123) it.copyOf(123) else it }
            val payload = byteArrayOf((code ushr 8).toByte(), code.toByte()) + r
            queue.clear()
            queuedBytes.set(0)
            enqueue(Frame(0x8, payload))
        }

        /** 直接断开（写卡住、对端不回关闭帧、服务停止）。 */
        internal fun abort() {
            closing.set(true)
            runCatching { socket.close() }
            writer.interrupt()
        }

        internal fun awaitWriter(timeoutMs: Long) {
            runCatching { writer.join(timeoutMs.coerceAtLeast(1)) }
        }

        private fun enqueue(frame: Frame) {
            queuedBytes.addAndGet(frame.payload.size.toLong())
            queue.add(frame)
        }

        private fun writeLoop() {
            try {
                while (true) {
                    val f = queue.take()
                    queuedBytes.addAndGet(-f.payload.size.toLong())
                    writingSince = now()
                    writeFrame(f)
                    writingSince = 0
                    if (f.opcode == 0x8) return
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
                abort()
            }
        }

        private fun writeFrame(f: Frame) {
            out.write(0x80 or f.opcode)
            val len = f.payload.size
            when {
                len <= 125 -> out.write(len)
                len <= 65535 -> {
                    out.write(126)
                    out.write(len ushr 8)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(127)
                    for (shift in 56 downTo 0 step 8) out.write(((len.toLong() ushr shift) and 0xFF).toInt())
                }
            }
            out.write(f.payload)
            out.flush()
        }
    }

    /** 一条正在处理的 TCP 连接。 */
    private class Peer(val socket: Socket) {
        /** 到这个时间还没做完当前阶段就断开，0 = 不限。 */
        @Volatile var deadline = 0L
        @Volatile var ws: WsConn? = null
    }

    private class BadRequest(val status: Int, val code: String, override val message: String) : Exception(message)

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    private var pool: ExecutorService? = null
    private var watchdog: ScheduledExecutorService? = null
    private val peers: MutableSet<Peer> = ConcurrentHashMap.newKeySet()

    val port: Int get() = serverSocket?.localPort ?: -1
    val isRunning: Boolean get() = running && serverSocket?.isClosed == false

    @Synchronized
    fun start(preferredPort: Int = DEFAULT_PORT): Int {
        if (isRunning) return port
        stop()      // 上一轮如果是因为 accept 出错停下的，先收掉残留连接
        fun bind(p: Int): ServerSocket = options.serverSocketFactory().apply {
            try {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", p))
            } catch (e: Exception) {
                runCatching { close() }
                throw e
            }
        }
        val ss = try {
            bind(preferredPort)
        } catch (e: Exception) {
            val fallback = bind(0)
            options.log("端口 $preferredPort 绑定失败（${e.message}），改用随机端口 ${fallback.localPort}")
            fallback
        }
        serverSocket = ss
        running = true
        val exec = Executors.newCachedThreadPool { r ->
            Thread(r, "kala-local-http").apply { isDaemon = true }
        }
        pool = exec
        val timer = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "kala-local-watchdog").apply { isDaemon = true }
        }
        watchdog = timer
        val tick = (minOf(options.heartbeatMs, options.requestTimeoutMs, options.writeTimeoutMs, options.idleTimeoutMs) / 4)
            .coerceIn(20, 1000)
        timer.scheduleWithFixedDelay(::sweep, tick, tick, TimeUnit.MILLISECONDS)
        exec.execute { acceptLoop(ss, exec) }
        return ss.localPort
    }

    /** 关监听并断开所有连接（WebSocket 先发 1001，客户端会自动重连）。 */
    @Synchronized
    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        val sockets = ArrayList(peers)      // 不用 toList()：它先取 size 再迭代，连接正好退出时会抛异常
        val webSockets = sockets.mapNotNull { it.ws }
        webSockets.forEach { it.close(1001, "server stopping") }
        val deadline = now() + STOP_FLUSH_MS
        webSockets.forEach { it.awaitWriter(deadline - now()) }
        webSockets.forEach { it.abort() }
        sockets.forEach { runCatching { it.socket.close() } }
        peers.clear()
        watchdog?.shutdownNow()
        watchdog = null
        pool?.shutdownNow()
        pool = null
    }

    private fun acceptLoop(ss: ServerSocket, exec: ExecutorService) {
        var failures = 0
        var fatal: Exception? = null
        while (running && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (e: Exception) {
                if (!running) return
                fatal = e
                // 监听 socket 还在（例如一时描述符用光）就退避后接着收
                if (ss.isClosed || ++failures >= MAX_ACCEPT_FAILURES) break
                options.log("accept 出错，稍后重试：${e.message}")
                try {
                    Thread.sleep((failures * 50L).coerceAtMost(1000))
                } catch (_: InterruptedException) {
                    return
                }
                continue
            }
            failures = 0
            if (peers.size >= options.maxConnections) {
                refuse(client)
                continue
            }
            val peer = Peer(client)
            peers.add(peer)
            try {
                exec.execute { handleClient(peer) }
            } catch (e: Throwable) {
                options.log("无法处理新连接：${e.message}")
                peers.remove(peer)
                runCatching { client.close() }
            }
        }
        if (running && serverSocket === ss) {
            running = false
            runCatching { ss.close() }
            options.log("本机服务停止监听：${fatal?.message ?: "监听 socket 已关闭"}")
        }
    }

    private fun refuse(socket: Socket) {
        options.log("连接数已达上限 ${options.maxConnections}，拒绝 ${socket.inetAddress}")
        runCatching { writeResponse(socket.getOutputStream(), HttpResponse.error(503, "busy", "连接太多，稍后再试")) }
        runCatching { socket.close() }
    }

    /** 看门狗：超时断开、心跳、空闲踢出。 */
    private fun sweep() {
        val t = now()
        for (peer in peers) {
            runCatching {
                val ws = peer.ws
                if (ws == null) {
                    if (peer.deadline in 1 until t) peer.socket.close()
                    return@runCatching
                }
                val writing = ws.writingSince
                if (writing != 0L && t - writing > options.writeTimeoutMs || ws.closeDeadline in 1 until t) {
                    ws.abort()
                } else if (ws.idleTimeout && t - ws.lastReceived > options.idleTimeoutMs) {
                    ws.close(CLOSE_IDLE, "idle timeout")
                } else if (!ws.idleTimeout && t - ws.lastFrame > options.idleTimeoutMs) {
                    ws.close(1001, "ping timeout")
                } else if (t - ws.lastHeartbeat >= options.heartbeatMs) {
                    ws.lastHeartbeat = t
                    ws.send(HEARTBEAT)
                    ws.sendPing()
                }
            }.onFailure { options.log("看门狗出错：${it.message}") }
        }
    }

    private fun handleClient(peer: Peer) {
        val socket = peer.socket
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = options.requestTimeoutMs.toInt()
            peer.deadline = now() + options.requestTimeoutMs
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val req = try {
                readRequest(input) ?: return
            } catch (e: BadRequest) {
                writeResponse(output, HttpResponse.error(e.status, e.code, e.message))
                drain(socket, input)
                return
            }
            peer.deadline = 0

            val upgrade = req.header("upgrade")?.lowercase(Locale.ROOT)
            val wsKey = req.header("sec-websocket-key")
            if (upgrade == "websocket" && !wsKey.isNullOrBlank()) {
                serveWebSocket(peer, req, wsKey.trim(), input, output)
                return
            }

            val resp = if (req.method == "OPTIONS") {
                HttpResponse(204, "text/plain", ByteArray(0))
            } else {
                try {
                    httpHandler(req)
                } catch (e: Exception) {
                    HttpResponse.error(500, "internal_error", e.message ?: e.javaClass.simpleName)
                }
            }
            // 响应可能是代理来的整段媒体、播放器读读停停，时限放得很宽，只为回收彻底不读的连接
            peer.deadline = now() + RESPONSE_TIMEOUT_MS
            writeResponse(output, resp)
        } catch (_: Exception) {
            // client disconnected or malformed request
        } finally {
            peers.remove(peer)
            runCatching { socket.close() }
        }
    }

    /** 出错响应发完后读掉对端还在发的内容，直接 close 会发 RST、对端可能读不到响应。 */
    private fun drain(socket: Socket, input: InputStream) {
        runCatching {
            socket.shutdownOutput()
            socket.soTimeout = 300
            val buf = ByteArray(8192)
            val end = now() + 1000
            var total = 0
            while (now() < end && total < MAX_BODY_BYTES) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
            }
        }
    }

    private fun serveWebSocket(peer: Peer, req: HttpRequest, key: String, input: InputStream, output: OutputStream) {
        val conn = WsConn(peer.socket, output)
        val listener = wsHandler(conn, req)
        if (listener == null) {
            writeResponse(output, HttpResponse.error(404, "not_found", "WebSocket endpoint not found"))
            return
        }
        val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: ${computeWsAccept(key)}\r\n\r\n"
        output.write(handshake.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
        peer.socket.soTimeout = 0
        conn.idleTimeout = listener.idleTimeout
        conn.start()
        peer.ws = conn
        try {
            if (!running) return
            listener.onOpen(conn)
            readWsLoop(input, conn, listener)
        } finally {
            conn.close()
            conn.awaitWriter(CLOSE_GRACE_MS)
            conn.abort()
            listener.onClose(conn, conn.closeCode, conn.closeReason)
        }
    }

    private fun readRequest(input: BufferedInputStream): HttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var state = 0
        while (state != 4) {
            val b = input.read()
            if (b == -1) return null
            headerBuf.write(b)
            if (headerBuf.size() > MAX_HEADER_BYTES) throw BadRequest(431, "header_too_large", "请求头太长")
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
        }

        val headerStr = headerBuf.toString(StandardCharsets.ISO_8859_1.name())
        val lines = headerStr.split("\r\n")
        val parts = lines[0].split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase(Locale.ROOT)
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
        val query = parseQuery(queryStr)

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                val v = line.substring(colon + 1).trim()
                headers[k] = v
            }
        }

        val declared = headers["content-length"]
        if ("transfer-encoding" in headers || declared == null && (method == "POST" || method == "PUT")) {
            throw BadRequest(411, "length_required", "请求缺少 Content-Length")
        }
        val contentLen = if (declared == null) 0L else declared.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw BadRequest(400, "bad_request", "Content-Length 无效")
        if (contentLen > MAX_BODY_BYTES) throw BadRequest(413, "body_too_large", "请求体太大")
        val body = if (contentLen > 0) readExact(input, contentLen.toInt()) else ByteArray(0)
        return HttpRequest(method, path, query, headers, body)
    }

    /**
     * 读到连接结束或出错为止。单条消息超过 [MAX_WS_MESSAGE_BYTES]（分片累计）静默丢弃、不断连；
     * 超过 [MAX_WS_DISCARD_BYTES] 以 1009 断开（m2-protocol 第 0 节）。
     */
    private fun readWsLoop(input: InputStream, conn: WsConn, listener: WsListener) {
        val message = ByteArrayOutputStream()
        var messageOpcode = 0       // 0 = 不在一条分片消息中间
        var messageLen = 0L
        try {
            while (true) {
                val b0 = input.read()
                val b1 = input.read()
                if (b0 == -1 || b1 == -1) return
                conn.lastFrame = now()
                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                val extended = if (len == 126L) 2 else if (len == 127L) 8 else 0
                if (extended > 0) {
                    len = 0
                    for (b in readExact(input, extended)) len = (len shl 8) or (b.toLong() and 0xFF)
                }
                val control = opcode >= 0x8
                if (control && (len > 125 || !fin)) return conn.close(1002, "bad control frame")
                if (len < 0 || len > MAX_WS_DISCARD_BYTES) return conn.close(1009, "frame too large")
                val maskKey = if (masked) readExact(input, 4) else null

                if (!control) {
                    if (opcode != 0x0) {
                        messageOpcode = opcode
                        messageLen = 0
                        message.reset()
                    } else if (messageOpcode == 0) {
                        return conn.close(1002, "unexpected continuation")
                    }
                    messageLen += len
                    if (messageLen > MAX_WS_DISCARD_BYTES) return conn.close(1009, "message too large")
                    if (messageLen > MAX_WS_MESSAGE_BYTES) {
                        message.reset()
                        skipExact(input, len)
                        if (fin) {
                            messageOpcode = 0
                            conn.lastReceived = now()
                        }
                        continue
                    }
                }

                val payload = readExact(input, len.toInt())
                if (maskKey != null) {
                    for (i in payload.indices) payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                }

                when (opcode) {
                    0x8 -> {
                        val code = if (payload.size >= 2) ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF) else 1000
                        val reason = if (payload.size > 2) String(payload, 2, payload.size - 2, StandardCharsets.UTF_8) else ""
                        return conn.close(if (code in 1000..1003 || code in 1007..1011 || code in 3000..4999) code else 1000, reason)
                    }
                    0x9 -> conn.sendPong(payload)
                    0x0, 0x1, 0x2 -> {
                        message.write(payload)
                        if (fin) {
                            val isText = messageOpcode == 0x1
                            val text = if (isText) message.toString(StandardCharsets.UTF_8.name()) else ""
                            messageOpcode = 0
                            message.reset()
                            conn.lastReceived = now()
                            // 已经决定关闭的连接，后到的消息不再处理
                            if (isText && conn.isOpen) {
                                runCatching { listener.onText(conn, text) }
                                    .onFailure { options.log("处理 WebSocket 消息出错：${it.message}") }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            conn.close(1001, "read error")
        }
    }

    private fun writeResponse(output: OutputStream, resp: HttpResponse) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(resp.status).append(' ').append(reasonPhrase(resp.status)).append("\r\n")
        sb.append("Content-Type: ").append(resp.contentType).append("\r\n")
        val file = resp.file
        val stream = file?.let { runCatching { java.io.FileInputStream(it) }.getOrNull() }
        if (file != null && stream == null) {   // 文件在路由判断之后被删：按 404 回
            writeResponse(output, HttpResponse.error(404, "not_found", "文件不存在"))
            return
        }
        val length = if (stream != null) stream.channel.size() else resp.body.size.toLong()
        sb.append("Content-Length: ").append(length).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in resp.headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        try {
            output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        } catch (e: Exception) {
            stream?.close()
            throw e
        }
        if (stream != null) {
            stream.use { input ->
                val buf = ByteArray(64 * 1024)
                var left = length
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    output.write(buf, 0, n)
                    left -= n
                }
            }
        } else if (resp.body.isNotEmpty()) output.write(resp.body)
        output.flush()
    }

    companion object {
        const val DEFAULT_PORT = 8090
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024
        private const val MAX_WS_MESSAGE_BYTES = 64 * 1024
        private const val MAX_WS_DISCARD_BYTES = 16L * 1024 * 1024
        private const val MAX_QUEUE = 256
        private const val MAX_QUEUE_BYTES = 4L * 1024 * 1024
        private const val CLOSE_GRACE_MS = 2000L
        private const val STOP_FLUSH_MS = 500L
        private const val RESPONSE_TIMEOUT_MS = 10 * 60_000L
        private const val MAX_ACCEPT_FAILURES = 50
        private const val HEARTBEAT = """{"type":"hb"}"""
        const val CLOSE_REPLACED = 4000
        const val CLOSE_ROOM_FULL = 4001
        const val CLOSE_SLOW = 4002
        const val CLOSE_IDLE = 4003
        const val CLOSE_BAD_REQUEST = 4400

        private fun now(): Long = System.nanoTime() / 1_000_000

        private fun skipExact(input: InputStream, n: Long) {
            val buf = ByteArray(8192)
            var left = n
            while (left > 0) {
                val r = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (r == -1) throw EOFException()
                left -= r
            }
        }
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        fun computeWsAccept(key: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray(StandardCharsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }

        fun parseQuery(raw: String): Map<String, String> {
            if (raw.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in raw.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq) else pair
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                val dk = runCatching { URLDecoder.decode(k, "UTF-8") }.getOrDefault(k)
                val dv = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                out[dk] = dv
            }
            return out
        }

        /**
         * 从本机 IPv4 地址里挑手机能连的那个：排除回环、0.0.0.0、169.254 自分配（DHCP 失败时的地址，手机连不上）；
         * RFC 1918 私网优先（172 只认 172.16–31），其次其他地址兜底；都没有返回 null。
         */
        fun pickLanIp(ips: List<String>): String? {
            fun oct(ip: String) = ip.split('.').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 4 && it.all { o -> o in 0..255 } }
            val usable = ips.filter { ip ->
                val o = oct(ip) ?: return@filter false
                o[0] != 127 && o[0] != 0 && !(o[0] == 169 && o[1] == 254)
            }
            return usable.firstOrNull { ip ->
                val o = oct(ip)!!
                o[0] == 10 || (o[0] == 192 && o[1] == 168) || (o[0] == 172 && o[1] in 16..31)
            } ?: usable.firstOrNull()
        }

        fun localLanIp(): String? {
            return try {
                val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
                val ips = ArrayList<String>()
                while (ifs.hasMoreElements()) {
                    val nif = ifs.nextElement()
                    if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val a = addrs.nextElement()
                        if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) a.hostAddress?.let { ips += it }
                    }
                }
                pickLanIp(ips)
            } catch (_: Exception) {
                null
            }
        }

        private fun readExact(input: InputStream, n: Int): ByteArray {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r == -1) throw EOFException()
                off += r
            }
            return buf
        }

        private fun reasonPhrase(code: Int): String = when (code) {
            200 -> "OK"
            201 -> "Created"
            204 -> "No Content"
            302 -> "Found"
            400 -> "Bad Request"
            404 -> "Not Found"
            409 -> "Conflict"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            422 -> "Unprocessable Entity"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            else -> "Status"
        }
    }
}
