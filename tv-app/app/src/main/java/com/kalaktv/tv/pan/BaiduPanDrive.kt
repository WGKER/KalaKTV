package com.kalaktv.tv.pan

import com.kalaktv.tv.play.DirectMedia
import com.kalaktv.tv.play.TrackMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import java.util.regex.Pattern

/**
 * 百度网盘直连实现（协议移植自 ElderTV BaiduDrive.java，补齐 KTV 自盘目录浏览与搜索）。
 */
class BaiduPanDrive(
    private val http: PanHttp,
    internal val vault: PanVault,
    deviceTag: String,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) : PanDrive {

    override val id: String = PanShare.BAIDU
    override val name: String = "百度网盘"

    private val cookieKey = "baidu.cookie"
    private val shelf = PanShelf(vault, id)
    private val dirPath = "/KalaKTV-$deviceTag"
    private val shares = HashMap<String, ShareCtx>()

    private val login = PanLoginState { PanCookies.parse(vault.read(cookieKey)).containsKey("BDUSS") }
    private val transfers = PanTransfers(id, shelf, PanPending(vault, id), ::queryTask, ::deleteFiles, clock, sleep)

    private data class ShareCtx(val randsk: String, var uk: String = "", var shareid: String = "")

    override fun isLoggedIn(): Boolean = login.get()

    override fun logout() {
        expire()
        shelf.clear()
    }

    private fun expire() {
        vault.delete(cookieKey)
        login.set(false)
        synchronized(shares) { shares.clear() }
    }

    private fun headers(referer: String = "$API/", extraCookie: String? = null): MutableMap<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = UA
        h["Referer"] = referer
        val base = vault.read(cookieKey).orEmpty()
        val combined = when {
            base.isEmpty() -> extraCookie.orEmpty()
            extraCookie.isNullOrEmpty() -> base
            else -> "$base; $extraCookie"
        }
        if (combined.isNotEmpty()) h["Cookie"] = combined
        return h
    }

    // ---- 扫码登录 ----

    override fun startQr(): QrSession {
        val gid = UUID.randomUUID().toString().uppercase()
        val now = clock()
        val tt = now.toString()
        val t1 = (now / 1000).toString()
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = UA
        h["Referer"] = "$API/"
        val url = "https://passport.baidu.com/v2/api/getqrcode?lp=pc&qrloginfrom=pc&gid=$gid&apiver=v3&tt=$tt&tpl=netdisk&logPage=${enc("traceId:pc_loginv5_$t1,logPage:loginv5")}&_=$tt"
        val qr = http.exec("GET", url, h, null, null)
        val jar = LinkedHashMap<String, String>()
        PanCookies.merge(jar, qr.headers("Set-Cookie"))
        if (jar.isNotEmpty()) h["Cookie"] = PanCookies.join(jar)
        val o = JSONObject(qr.body)
        val img = o.optString("imgurl", "")
        val sign = o.optString("sign", "")
        if (img.isEmpty() || sign.isEmpty()) throw IOException("baidu qr missing errno=${o.optString("errno")}")
        val png = http.bytes("https://$img", h)
        val s = QrSession(UUID.randomUUID().toString(), id, null, png, now)
        s.state["gid"] = gid
        s.state["sign"] = sign
        s.state["tt"] = tt
        s.state["t1"] = t1
        s.state["cookie"] = PanCookies.join(jar)
        return s
    }

    override fun pollQr(session: QrSession): QrStatus {
        if (clock() - session.createdAt > QR_TTL_MS) return QrStatus.EXPIRED
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = UA
        h["Referer"] = "$API/"
        val seed = session.state["cookie"].orEmpty()
        if (seed.isNotEmpty()) h["Cookie"] = seed
        val tt = session.state["tt"].orEmpty()
        val url = "https://passport.baidu.com/channel/unicast?channel_id=${session.state["sign"]}&gid=${session.state["gid"]}&tpl=netdisk&_sdkFrom=1&apiver=v3&tt=$tt&_=$tt"
        val r = try {
            http.exec("GET", url, h, null, null)
        } catch (_: IOException) {
            return QrStatus.WAITING
        }
        val o = runCatching { JSONObject(r.body) }.getOrNull() ?: return QrStatus.WAITING
        val cv = o.optString("channel_v", "")
        if (cv.isEmpty()) return QrStatus.WAITING
        val v = runCatching { JSONObject(cv) }.getOrNull() ?: return QrStatus.WAITING
        val status = v.optLong("status", -1)
        if (status == 1L) return if (session.state.put("scanned", "1") == "1") QrStatus.WAITING else QrStatus.SCANNED
        if (status == 2L) return QrStatus.EXPIRED
        val bdussToken = v.optString("v", "")
        if (status != 0L || bdussToken.isEmpty()) return QrStatus.WAITING

        val loginUrl = "https://passport.baidu.com/v3/login/main/qrbdusslogin?v=$tt&bduss=${enc(bdussToken)}&u=${enc("$API/disk/main#/index?category=all")}&loginVersion=v5&qrcode=1&tpl=netdisk&apiver=v3&tt=$tt&time=${session.state["t1"]}&alg=v3&elapsed=1"
        val lr = http.exec("GET", loginUrl, h, null, null)
        val jar = PanCookies.parse(seed)
        PanCookies.merge(jar, lr.headers("Set-Cookie"))
        val normalized = lr.body.replace('\'', '"')
        grab(normalized, "bduss")?.let { jar["BDUSS"] = it }
        grab(normalized, "ptoken")?.let { jar["PTOKEN"] = it }
        jar.remove("STOKEN")
        if (!jar.containsKey("BDUSS")) throw PanException(id, PanException.Kind.OTHER, "百度未返回登录凭据，请刷新二维码重试")
        follow("$API/disk/main", h, jar)
        vault.writeVerified(id, cookieKey, PanCookies.join(jar))
        login.set(true)
        shelf.clear()
        return QrStatus.CONFIRMED
    }

    private fun follow(startUrl: String, base: Map<String, String>, jar: MutableMap<String, String>) {
        var cur = startUrl
        for (hop in 0 until 8) {
            val h = LinkedHashMap(base)
            h["Cookie"] = PanCookies.join(jar)
            val r = http.exec("GET", cur, h, null, null)
            PanCookies.merge(jar, r.headers("Set-Cookie"))
            val loc = r.header("Location")
            if (r.code !in 300..399 || loc == null) return
            cur = URI.create(cur).resolve(loc).toString()
        }
    }

    private enum class Refresh { OK, DEAD, OFFLINE }

    private fun refreshSession(): Refresh {
        return try {
            val jar = PanCookies.parse(vault.read(cookieKey))
            if (!jar.containsKey("BDUSS")) return Refresh.DEAD
            val h = LinkedHashMap<String, String>()
            h["User-Agent"] = UA
            h["Referer"] = "$API/"
            follow("$API/disk/main", h, jar)
            // 续期 Cookie 没写进去不等于会话死了
            runCatching { vault.write(cookieKey, PanCookies.join(jar)) }
            Refresh.OK
        } catch (_: IOException) {
            Refresh.OFFLINE
        } catch (_: Exception) {
            Refresh.DEAD
        }
    }

    /**
     * 发一个接口请求。errno 非 0 一律抛错（[ok] 里列出的除外），否则会被当成“目录是空的”。
     * [inShare] 表示这是分享相关接口，同一个 errno 含义不同。
     */
    private fun call(
        method: String,
        url: String,
        body: String? = null,
        referer: String = "$API/",
        extraCookie: String? = null,
        inShare: Boolean = false,
        ok: Set<Long> = emptySet(),
    ): JSONObject {
        val r = try {
            http.exec(method, url, headers(referer, extraCookie), body, FORM_CT)
        } catch (e: IOException) {
            throw PanException(id, PanException.Kind.OTHER, "网络错误：${e.message}")
        }
        val loc = r.header("Location")
        if ((r.code == 301 || r.code == 302) && loc != null && loc.contains("passport")) {
            throw PanException(id, PanException.Kind.AUTH, "百度网盘登录已过期")
        }
        val o = runCatching { JSONObject(r.body) }.getOrElse {
            throw PanException(id, PanException.Kind.OTHER, "百度网盘响应异常（HTTP ${r.code}）")
        }
        val errno = o.optLong("errno", 0L)
        if (errno != 0L && errno !in ok) throw mapError(errno, inShare)
        return o
    }

    private fun mapError(errno: Long, inShare: Boolean): PanException {
        fun of(kind: PanException.Kind, text: String) = PanException(id, kind, "$text（errno=$errno）", errno)
        return when (errno) {
            -6L -> of(PanException.Kind.AUTH, "百度网盘登录已过期")
            -9L -> if (inShare) of(PanException.Kind.SHARE_GONE, "提取码不对或缺少提取码") else of(PanException.Kind.OTHER, "目录或文件不存在")
            -12L -> of(PanException.Kind.SHARE_GONE, "提取码不对")
            -62L -> of(PanException.Kind.OTHER, "访问次数过多，请稍后再试")
            31034L -> of(PanException.Kind.OTHER, "请求太频繁，请稍后再试")
            -7L -> of(PanException.Kind.OTHER, "文件名非法或没有访问权限")
            -8L -> of(PanException.Kind.OTHER, "同名文件已存在")
            -10L, 20L -> of(PanException.Kind.QUOTA, "百度网盘空间不足")
            105L -> of(PanException.Kind.SHARE_GONE, "链接不存在")
            -21L, 115L, 117L, 145L -> of(PanException.Kind.SHARE_GONE, "分享已取消或过期")
            else -> if (inShare) of(PanException.Kind.SHARE_GONE, "分享打不开") else of(PanException.Kind.OTHER, "百度网盘返回错误")
        }
    }

    private fun <T> withRetryAuth(block: () -> T): T {
        val epoch = login.epoch
        fun giveUp(e: PanException): Nothing {
            if (epoch == login.epoch) expire()
            throw e
        }
        try {
            return block()
        } catch (e: PanException) {
            if (!e.isAuth) throw e
            when (refreshSession()) {
                Refresh.OK -> Unit
                Refresh.DEAD -> giveUp(e)
                Refresh.OFFLINE -> throw e   // 网络不通时还说不准是不是真过期了，登录态先留着
            }
        }
        return try {
            block()
        } catch (e: PanException) {
            if (e.isAuth) giveUp(e) else throw e
        }
    }

    // ---- 自盘目录浏览与搜索 ----

    override fun listDir(dir: String): PanListing {
        if (!isLoggedIn()) throw PanException(id, PanException.Kind.AUTH, "还没登录百度网盘")
        val target = dir.ifBlank { "/" }
        return withRetryAuth {
            val all = fetchAllPages(PAGE, MAX_PAGES, "fs_id") { page ->
                val o = call("GET", "$API/api/list?dir=${enc(target)}&page=$page&num=$PAGE&order=name&web=1&channel=chunlei&clienttype=0")
                PanPage(o.optJSONArray("list"))
            }
            PanListing(parseEntries(all.rows), all.truncated)
        }
    }

    override fun searchMine(keyword: String): List<PanEntry> {
        if (!isLoggedIn()) throw PanException(id, PanException.Kind.AUTH, "还没登录百度网盘")
        if (keyword.isBlank()) return emptyList()
        return withRetryAuth {
            val o = call("GET", "$API/api/search?key=${enc(keyword.trim())}&recursion=1&num=50&web=1&channel=chunlei&clienttype=0")
            val list = o.optJSONArray("list") ?: return@withRetryAuth emptyList()
            parseEntries((0 until list.length()).mapNotNull { list.optJSONObject(it) }).filter { !it.isDir }
        }
    }

    private fun parseEntries(rows: List<JSONObject>): List<PanEntry> {
        val out = ArrayList<PanEntry>()
        for (f in rows) {
            val isDir = f.optInt("isdir", 0) == 1
            val fname = f.optString("server_filename", "")
            if (!isDir && !PanMediaFilter.isMedia(fname)) continue
            out.add(PanEntry(id = f.optString("fs_id"), name = fname, isDir = isDir, size = f.optLong("size", 0L), path = f.optString("path")))
        }
        return out
    }

    // ---- 公开分享解析 ----

    private fun verifyShare(share: PanShare): ShareCtx {
        val shortId = share.shareId.removePrefix("1")
        val v = call("POST", "$API/share/verify?surl=$shortId&pwd=${enc(share.pwd)}", "pwd=${enc(share.pwd)}&vcode=&vcode_str=", referer = share.url(), inShare = true)
        return ShareCtx(randsk = v.optString("randsk", ""))
    }

    /**
     * randsk 会过期但没有明确的到期时间：缓存的那份被接口拒绝时作废、重新取一次。
     * 没有提取码的公开分享不需要 randsk，直接访问；万一不行，再走一次 verify 兜底。
     */
    private fun <T> withShare(share: PanShare, block: (ShareCtx) -> T): T {
        val cached = synchronized(shares) { shares[share.shareId] }
        val ctx = cached ?: if (share.pwd.isEmpty()) ShareCtx("") else verifyShare(share)
        fun attempt(c: ShareCtx): T {
            val result = block(c)
            synchronized(shares) { shares[share.shareId] = c }
            return result
        }
        return try {
            attempt(ctx)
        } catch (e: PanException) {
            val rejected = e.code != null && e.kind != PanException.Kind.AUTH && e.kind != PanException.Kind.QUOTA
            if (!rejected || (cached == null && share.pwd.isNotEmpty())) throw e
            synchronized(shares) { shares.remove(share.shareId) }
            val fresh = try {
                verifyShare(share)
            } catch (again: PanException) {
                if (share.pwd.isEmpty()) throw e else throw again
            }
            attempt(fresh)
        }
    }

    private fun shareCookie(ctx: ShareCtx): String? = ctx.randsk.takeIf { it.isNotEmpty() }?.let { "BDCLND=$it" }

    override fun listShare(share: PanShare): PanListing = withRetryAuth {
        withShare(share) { ctx -> browseShare(share, ctx) }
    }

    private fun browseShare(share: PanShare, ctx: ShareCtx): PanListing {
        val shortId = share.shareId.removePrefix("1")
        var truncated = false
        fun fetch(url: (Int) -> String, onPage: (JSONObject) -> Unit = {}): List<JSONObject> {
            val all = fetchAllPages(PAGE, MAX_PAGES, "fs_id") { page ->
                val o = call("GET", url(page), referer = share.url(), extraCookie = shareCookie(ctx), inShare = true)
                onPage(o)
                PanPage(o.optJSONArray("list"))
            }
            if (all.truncated) truncated = true
            return all.rows
        }
        val out = ArrayList<PanEntry>()
        fun collect(rows: List<JSONObject>, depth: Int) {
            for (f in rows) {
                val fname = f.optString("server_filename", "")
                if (f.optInt("isdir", 0) == 1) {
                    if (depth >= 2) continue
                    collect(fetch({ page -> "$API/share/list?is_from_web=true&sa=1&uk=${ctx.uk}&shareid=${ctx.shareid}&order=other&desc=1&showempty=0&web=1&page=$page&num=$PAGE&dir=${enc(f.optString("path"))}" }), depth + 1)
                } else if (PanMediaFilter.isMedia(fname)) {
                    out.add(PanEntry(id = f.optString("fs_id"), name = fname, isDir = false, size = f.optLong("size", 0L), path = f.optString("path")))
                }
            }
        }
        val root = fetch(
            { page -> "$API/share/list?web=5&app_id=250528&desc=1&showempty=0&page=$page&num=$PAGE&order=time&shorturl=$shortId&root=1&view_mode=1&channel=chunlei&clienttype=0" },
            onPage = { o ->
                ctx.uk = o.optString("uk", o.optString("share_uk", ctx.uk))
                ctx.shareid = o.optString("share_id", o.optString("shareid", ctx.shareid))
            },
        )
        collect(root, 0)
        return PanListing(out, truncated)
    }

    // ---- 取播放地址 ----

    override fun resolveOwnPlay(entry: PanEntry, trackMode: TrackMode, accompIndex: Int): DirectMedia {
        if (!isLoggedIn()) throw PanException(id, PanException.Kind.AUTH, "还没登录百度网盘")
        return withRetryAuth { streamingPlay(entry.path, trackMode, accompIndex) }
    }

    override fun prepareSharePlay(share: PanShare, entry: PanEntry, trackMode: TrackMode, accompIndex: Int): DirectMedia {
        if (!isLoggedIn()) throw PanException(id, PanException.Kind.AUTH, "还没登录百度网盘")
        return withRetryAuth {
            val key = "${share.shareId}/${entry.id}"
            val savedPath = transfers.obtain(key) { transferOne(share, entry) }
            streamingPlay(savedPath, trackMode, accompIndex)
        }
    }

    private fun streamingPlay(path: String, trackMode: TrackMode, accompIndex: Int): DirectMedia {
        val audio = PanMediaFilter.isAudio(path)
        val hdrs = headers()
        // 音频文件请求视频转码（M3U8_AUTO_1080）会被拒（HTTP 400），走音频流；音频没有双音轨，按单轨放
        return DirectMedia(
            uri = streamingUrl(path), headers = hdrs,
            trackMode = if (audio) TrackMode.SINGLE else trackMode, accompIndex = accompIndex, hasVideo = !audio,
        )
    }

    private fun transferOne(share: PanShare, entry: PanEntry): Submitted {
        // 目录多半已经存在，这一步只有登录失效需要往外抛
        try {
            call("POST", "$API/api/create?a=commit&channel=chunlei&web=1&app_id=250528&clienttype=0", "path=${enc(dirPath)}&isdir=1&block_list=%5B%5D")
        } catch (e: PanException) {
            if (e.isAuth) throw e
        }
        val res = withShare(share) { ctx ->
            if (ctx.uk.isEmpty() || ctx.shareid.isEmpty()) browseShare(share, ctx)
            call(
                "POST",
                "$API/share/transfer?shareid=${ctx.shareid}&from=${ctx.uk}&sekey=${ctx.randsk}&ondup=newcopy&async=1&channel=chunlei&web=1&app_id=250528&clienttype=0",
                "fsidlist=%5B${entry.id}%5D&path=${enc(dirPath)}",
                referer = share.url(),
                extraCookie = shareCookie(ctx),
                inShare = true,
            )
        }
        // ondup=newcopy 时同名文件会被改名，只认接口返回的路径，不能按原文件名去猜
        savedPath(res.optJSONObject("extra")?.optJSONArray("list"))?.let { return Submitted.Done(it) }
        val task = res.optLong("taskid", res.optLong("task_id", 0L))
        if (task > 0L) return Submitted.Task(task.toString())
        throw PanException(id, PanException.Kind.OTHER, "百度转存没有返回文件路径")
    }

    private fun savedPath(list: JSONArray?): String? =
        list?.optJSONObject(0)?.optString("to", "")?.takeIf { it.isNotEmpty() }

    private fun queryTask(taskId: String): TaskState {
        val o = call("GET", "$API/share/taskquery?taskid=${enc(taskId)}&channel=chunlei&web=1&app_id=250528&clienttype=0")
        if (o.optLong("task_errno", 0L) != 0L) return TaskState.Failed
        return when (o.optString("status")) {
            "success" -> TaskState.Done(
                savedPath(o.optJSONArray("list"))
                    ?: throw PanException(id, PanException.Kind.OTHER, "百度转存完成但没有返回文件路径", PanTransfers.NO_RESULT)
            )
            "failed" -> TaskState.Failed
            else -> TaskState.Running
        }
    }

    private fun deleteFiles(paths: List<String>) {
        val arr = JSONArray()
        paths.forEach { arr.put(it) }
        call("POST", "$API/api/filemanager?opera=delete&async=2&onnest=fail&channel=chunlei&web=1&app_id=250528&clienttype=0", "filelist=${enc(arr.toString())}")
    }

    companion object {
        /** 百度在线播放地址：视频要 1080 转码流，音频（按扩展名）要 MP3 音频流。 */
        internal fun streamingUrl(path: String): String {
            val type = if (PanMediaFilter.isAudio(path)) "M3U8_MP3_128" else "M3U8_AUTO_1080"
            return "$API/api/streaming?path=${enc(path)}&app_id=250528&clienttype=0&type=$type&vip=2"
        }

        private const val API = "https://pan.baidu.com"
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val FORM_CT = "application/x-www-form-urlencoded; charset=UTF-8"
        private const val QR_TTL_MS = 280_000L
        private const val PAGE = 100
        private const val MAX_PAGES = 20

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        private fun grab(text: String, key: String): String? {
            val m = Pattern.compile("\"$key\"\\s*:\\s*\"([^\"]*)\"").matcher(text)
            return if (m.find()) m.group(1) else null
        }
    }
}
