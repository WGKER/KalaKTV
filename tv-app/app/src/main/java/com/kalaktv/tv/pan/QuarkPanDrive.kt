package com.kalaktv.tv.pan

import com.kalaktv.tv.play.DirectMedia
import com.kalaktv.tv.play.TrackMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID

/**
 * 夸克网盘直连实现（协议移植自 ElderTV QuarkDrive.java，补齐 KTV 自盘目录浏览、搜索与原画单连接直链）。
 */
class QuarkPanDrive(
    private val http: PanHttp,
    internal val vault: PanVault,
    deviceTag: String,
    private val clock: () -> Long = { System.currentTimeMillis() },
    sleep: (Long) -> Unit = { Thread.sleep(it) },
) : PanDrive {

    override val id: String = PanShare.QUARK
    override val name: String = "夸克网盘"

    private val cookieKey = "quark.cookie"
    private val shelf = PanShelf(vault, id)
    private val dirName = "KalaKTV-$deviceTag"
    private val stokens = LinkedHashMap<String, String>()
    private val login = PanLoginState { PanCookies.parse(vault.read(cookieKey)).containsKey("__pus") }
    private val transfers = PanTransfers(id, shelf, PanPending(vault, id), ::queryTask, ::deleteFids, clock, sleep)

    override fun isLoggedIn(): Boolean = login.get()

    override fun logout() {
        expire()
        shelf.clear()
    }

    /** 接口说登录失效了：清掉本地登录态，界面上点一下就能重新扫码。 */
    private fun expire() {
        vault.delete(cookieKey)
        login.set(false)
        synchronized(stokens) { stokens.clear() }
    }

    private fun headers(auth: Boolean, ua: String = UA): MutableMap<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = ua
        h["Referer"] = "$SITE/"
        h["Origin"] = SITE
        if (auth) {
            vault.read(cookieKey)?.takeIf { it.isNotEmpty() }?.let { h["Cookie"] = it }
        }
        return h
    }

    // ---- 扫码登录 ----

    override fun startQr(): QrSession {
        val rid = UUID.randomUUID().toString()
        val r = http.exec("GET", "${CAS}getTokenForQrcodeLogin?request_id=$rid&client_id=$CLIENT_ID&v=1.2", headers(false), null, null)
        val o = JSONObject(r.body)
        val token = o.optJSONObject("data")?.optJSONObject("members")?.optString("token", "").orEmpty()
        if (token.isEmpty()) throw IOException("quark qr token missing status=${o.optLong("status", -1)}")
        val qrText = String.format(QR_TEMPLATE, token)
        val s = QrSession(UUID.randomUUID().toString(), id, qrText, null, clock())
        s.state["rid"] = rid
        s.state["token"] = token
        return s
    }

    override fun pollQr(session: QrSession): QrStatus {
        if (clock() - session.createdAt > QR_TTL_MS) return QrStatus.EXPIRED
        val rid = session.state["rid"] ?: return QrStatus.EXPIRED
        val token = session.state["token"] ?: return QrStatus.EXPIRED
        val r = http.exec("GET", "${CAS}getServiceTicketByQrcodeToken?request_id=$rid&client_id=$CLIENT_ID&v=1.2&token=$token", headers(false), null, null)
        val o = JSONObject(r.body)
        val status = o.optLong("status", -1)
        if (status == 50004002L) return QrStatus.EXPIRED
        if (status != 2000000L) return QrStatus.WAITING
        val ticket = o.optJSONObject("data")?.optJSONObject("members")?.optString("service_ticket", "").orEmpty()
        if (ticket.isEmpty()) return QrStatus.WAITING

        val jar = LinkedHashMap<String, String>()
        val info = http.exec("GET", "$ACCOUNT_INFO${enc(ticket)}", headers(false), null, null)
        PanCookies.merge(jar, info.headers("Set-Cookie"))
        val h = headers(false)
        h["Cookie"] = PanCookies.join(jar)
        val probe = http.exec("GET", "${API}file/sort?pdir_fid=0&_page=1&_size=1&_sort=file_type:asc,updated_at:desc&$PR", h, null, null)
        PanCookies.merge(jar, probe.headers("Set-Cookie"))
        if (!jar.containsKey("__pus")) throw PanException(id, PanException.Kind.OTHER, "夸克未返回登录凭据，请刷新二维码重试")
        vault.writeVerified(id, cookieKey, PanCookies.join(jar))
        login.set(true)
        shelf.clear()
        return QrStatus.CONFIRMED
    }

    // ---- API 封装 ----

    private fun api(method: String, path: String, body: JSONObject? = null, ua: String = UA): JSONObject {
        val sep = if ('?' in path) "&" else "?"
        val url = "$API$path$sep$PR"
        val epoch = login.epoch
        val r = try {
            http.exec(method, url, headers(true, ua), body?.toString(), JSON_CT)
        } catch (e: IOException) {
            throw PanException(id, PanException.Kind.OTHER, "网络错误：${e.message}")
        }
        refreshCookie(r)
        val parsed = runCatching { JSONObject(r.body) }.getOrNull()
        val code = parsed?.optLong("code", 0L) ?: 0L
        if (r.code == 401 || code == 31001L || code == 31002L) {
            if (epoch == login.epoch) expire()
            throw PanException(id, PanException.Kind.AUTH, "夸克网盘登录已过期")
        }
        val o = parsed ?: throw PanException(id, PanException.Kind.OTHER, "夸克响应异常（HTTP ${r.code}）")
        if (code != 0L) throw mapError(code, o.optString("message", ""))
        return o
    }

    private fun refreshCookie(r: PanHttp.Resp) {
        val sc = r.headers("Set-Cookie")
        if (sc.isEmpty()) return
        val jar = PanCookies.parse(vault.read(cookieKey))
        if (jar.isEmpty()) return
        // 续期 Cookie 写失败不该让这次请求失败
        if (PanCookies.merge(jar, sc)) runCatching { vault.write(cookieKey, PanCookies.join(jar)) }
    }

    private fun mapError(code: Long, msg: String): PanException = when {
        code == 32003L -> PanException(id, PanException.Kind.QUOTA, "夸克网盘空间满了", code)
        code in 41000L..41999L -> PanException(id, PanException.Kind.SHARE_GONE, "分享已失效", code)
        else -> PanException(id, PanException.Kind.OTHER, "夸克网盘返回 $code $msg".trim(), code)
    }

    // ---- 自盘目录浏览与搜索（KTV 专用扩展）----

    override fun listDir(dir: String): PanListing {
        if (!isLoggedIn()) throw PanException(id, PanException.Kind.AUTH, "还没登录夸克网盘")
        val pdir = dir.ifBlank { "0" }
        val all = fetchDir(pdir, "file_type:asc,file_name:asc")
        val out = ArrayList<PanEntry>()
        for (f in all.rows) {
            val isDir = f.optBoolean("dir", false)
            val fname = f.optString("file_name", "")
            if (!isDir && !PanMediaFilter.isMedia(fname)) continue
            out.add(PanEntry(id = f.optString("fid"), name = fname, isDir = isDir, size = f.optLong("size", 0L), path = pdir))
        }
        return PanListing(out, all.truncated)
    }

    private fun fetchDir(pdir: String, sort: String): PanRows = fetchAllPages(DIR_PAGE, DIR_MAX_PAGES, "fid") { page ->
        val o = api("GET", "file/sort?pdir_fid=${enc(pdir)}&_page=$page&_size=$DIR_PAGE&_fetch_total=1&_sort=$sort")
        PanPage(o.optJSONObject("data")?.optJSONArray("list"), o.optJSONObject("metadata")?.optLong("_total", 0L) ?: 0L)
    }

    override fun searchMine(keyword: String): List<PanEntry> {
        if (!isLoggedIn()) throw PanException(id, PanException.Kind.AUTH, "还没登录夸克网盘")
        if (keyword.isBlank()) return emptyList()
        val o = api("GET", "file/search?q=${enc(keyword.trim())}&_page=1&_size=50&_sort=file_type:asc,updated_at:desc")
        val list = o.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        val out = ArrayList<PanEntry>()
        for (i in 0 until list.length()) {
            val f = list.optJSONObject(i) ?: continue
            val isDir = f.optBoolean("dir", false)
            val fname = f.optString("file_name", "")
            if (isDir || !PanMediaFilter.isMedia(fname)) continue
            out.add(PanEntry(id = f.optString("fid"), name = fname, isDir = false, size = f.optLong("size", 0L)))
        }
        return out
    }

    // ---- 公开分享解析 ----

    /**
     * stoken 会过期但没有明确的到期时间：用缓存的 stoken 被接口拒绝时作废重取一次。
     * 分享真没了的话，重取那一步会照样报错。
     */
    private fun <T> withStoken(share: PanShare, block: (String) -> T): T {
        val cached = synchronized(stokens) { stokens[share.shareId] }
        val st = cached ?: fetchStoken(share)
        return try {
            block(st)
        } catch (e: PanException) {
            if (cached == null || e.code == null || e.kind == PanException.Kind.AUTH || e.kind == PanException.Kind.QUOTA) throw e
            synchronized(stokens) { stokens.remove(share.shareId) }
            block(fetchStoken(share))
        }
    }

    private fun fetchStoken(share: PanShare): String {
        val body = JSONObject().put("pwd_id", share.shareId).put("passcode", share.pwd)
        val r = try {
            http.exec("POST", "${TOKEN_API}share/sharepage/token?$PR", headers(false), body.toString(), JSON_CT)
        } catch (e: IOException) {
            throw PanException(id, PanException.Kind.OTHER, "网络错误：${e.message}")
        }
        val o = JSONObject(r.body)
        val st = o.optJSONObject("data")?.optString("stoken", "").orEmpty()
        if (st.isEmpty()) {
            val code = o.optLong("code", -1L)
            if (r.code == 403 || r.code == 404 || code in 41000L..41999L) {
                throw PanException(id, PanException.Kind.SHARE_GONE, "分享已失效：${o.optString("message")}", code)
            }
            throw mapError(code, o.optString("message", ""))
        }
        synchronized(stokens) { stokens[share.shareId] = st }
        return st
    }

    override fun listShare(share: PanShare): PanListing = withStoken(share) { st ->
        val out = ArrayList<PanEntry>()
        val truncated = walkShare(share, st, "0", 0, out)
        PanListing(out, truncated)
    }

    /** 返回是否有目录到了翻页上限。 */
    private fun walkShare(share: PanShare, st: String, dir: String, depth: Int, out: MutableList<PanEntry>): Boolean {
        val all = fetchAllPages(SHARE_PAGE, SHARE_MAX_PAGES, "fid") { page ->
            val r = try {
                http.exec(
                    "GET",
                    "${API}share/sharepage/detail?pwd_id=${share.shareId}&stoken=${enc(st)}&pdir_fid=$dir&force=0&_page=$page&_size=$SHARE_PAGE&_fetch_total=1&_sort=file_type:asc,file_name:asc&$PR",
                    headers(false), null, null
                )
            } catch (e: IOException) {
                throw PanException(id, PanException.Kind.OTHER, "网络错误：${e.message}")
            }
            val o = JSONObject(r.body)
            val code = o.optLong("code", 0L)
            if (code != 0L) throw mapError(code, o.optString("message", ""))
            PanPage(o.optJSONObject("data")?.optJSONArray("list"), o.optJSONObject("metadata")?.optLong("_total", 0L) ?: 0L)
        }
        var truncated = all.truncated
        for (f in all.rows) {
            val fname = f.optString("file_name", "")
            if (f.optBoolean("dir", false)) {
                if (depth < 2 && walkShare(share, st, f.optString("fid"), depth + 1, out)) truncated = true
            } else if (PanMediaFilter.isMedia(fname)) {
                out.add(
                    PanEntry(
                        id = f.optString("fid"),
                        name = fname,
                        isDir = false,
                        size = f.optLong("size", 0L),
                        shareFidToken = f.optString("share_fid_token", ""),
                    )
                )
            }
        }
        return truncated
    }

    // ---- 取播放地址（单连接原画优先，保留 KTV 双音轨）----

    override fun resolveOwnPlay(entry: PanEntry, trackMode: TrackMode, accompIndex: Int): DirectMedia {
        if (!isLoggedIn()) throw PanException(id, PanException.Kind.AUTH, "还没登录夸克网盘")
        return fetchRawStream(entry.id, trackMode, accompIndex, PanMediaFilter.isAudio(entry.name))
    }

    override fun prepareSharePlay(share: PanShare, entry: PanEntry, trackMode: TrackMode, accompIndex: Int): DirectMedia {
        if (!isLoggedIn()) throw PanException(id, PanException.Kind.AUTH, "还没登录夸克网盘")
        val key = "${share.shareId}/${entry.id}"
        val existing = shelf.find(key)
        val savedFid = transfers.obtain(key) { saveShareOne(share, entry) }
        return try {
            fetchRawStream(savedFid, trackMode, accompIndex, PanMediaFilter.isAudio(entry.name))
        } catch (e: PanException) {
            // 只有接口明确拒绝（文件没了）才重新转存；网络抖一下不能把缓存记录扔掉
            if (existing == null || e.code == null || e.isAuth) throw e
            shelf.remove(key)
            val again = transfers.obtain(key) { saveShareOne(share, entry) }
            fetchRawStream(again, trackMode, accompIndex, PanMediaFilter.isAudio(entry.name))
        }
    }

    /** 原画直链（音频文件也是这条，播放器按内容识别 mp3/flac）；[audio] 时按单轨、无画面。 */
    private fun fetchRawStream(fid: String, trackMode: TrackMode, accompIndex: Int, audio: Boolean = false): DirectMedia {
        val body = JSONObject().put("fids", JSONArray().put(fid))
        val o = api("POST", "file/download?sys=win32", body, ua = PC_UA)
        val arr = o.optJSONArray("data")
        val url = arr?.optJSONObject(0)?.optString("download_url", "").orEmpty()
        if (url.isEmpty()) throw PanException(id, PanException.Kind.OTHER, "夸克未返回原画直链")
        val hdrs = LinkedHashMap<String, String>()
        hdrs["User-Agent"] = PC_UA
        hdrs["Referer"] = "$SITE/"
        vault.read(cookieKey)?.let { hdrs["Cookie"] = it }
        return DirectMedia(uri = url, headers = hdrs, trackMode = if (audio) TrackMode.SINGLE else trackMode, accompIndex = accompIndex, hasVideo = !audio)
    }

    private fun saveShareOne(share: PanShare, entry: PanEntry): Submitted {
        val dirFid = ensureSaveDir()
        val res = withStoken(share) { st ->
            val body = JSONObject()
                .put("fid_list", JSONArray().put(entry.id))
                .put("fid_token_list", JSONArray().put(entry.shareFidToken ?: ""))
                .put("to_pdir_fid", dirFid)
                .put("pwd_id", share.shareId)
                .put("stoken", st)
                .put("pdir_fid", "0")
                .put("scene", "link")
            api("POST", "share/sharepage/save", body)
        }
        val taskId = res.optJSONObject("data")?.optString("task_id", "").orEmpty()
        if (taskId.isEmpty()) throw PanException(id, PanException.Kind.OTHER, "夸克转存未返回 task_id")
        return Submitted.Task(taskId)
    }

    private fun queryTask(taskId: String): TaskState {
        val data = api("GET", "task?task_id=${enc(taskId)}&retry_index=0").optJSONObject("data") ?: return TaskState.Running
        return when (data.optInt("status", 0)) {
            2 -> {
                val fid = data.optJSONObject("save_as")?.optJSONArray("save_as_top_fids")?.optString(0, "").orEmpty()
                if (fid.isEmpty()) throw PanException(id, PanException.Kind.OTHER, "转存完成但未返回文件 id", PanTransfers.NO_RESULT)
                TaskState.Done(fid)
            }
            3 -> TaskState.Failed
            else -> TaskState.Running
        }
    }

    private fun ensureSaveDir(): String {
        for (f in fetchDir("0", "file_type:asc,updated_at:desc").rows) {
            if (f.optBoolean("dir", false) && f.optString("file_name") == dirName) return f.optString("fid")
        }
        val created = api("POST", "file", JSONObject().put("pdir_fid", "0").put("file_name", dirName).put("dir_path", "").put("dir_init_lock", false))
        return created.optJSONObject("data")?.optString("fid", "").orEmpty().ifEmpty {
            throw PanException(id, PanException.Kind.OTHER, "创建转存目录失败")
        }
    }

    private fun deleteFids(fids: List<String>) {
        val arr = JSONArray()
        fids.forEach { arr.put(it) }
        api("POST", "file/delete", JSONObject().put("action_type", 2).put("filelist", arr).put("exclude_fids", JSONArray()))
    }

    companion object {
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val PC_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 QuarkPC/4.5.5.535 quark-cloud-drive/2.5.40 Channel/pckk_other_ch"
        private const val API = "https://drive-pc.quark.cn/1/clouddrive/"
        private const val TOKEN_API = "https://drive-h.quark.cn/1/clouddrive/"
        private const val PR = "pr=ucpro&fr=pc&uc_param_str="
        private const val SITE = "https://pan.quark.cn"
        private const val CAS = "https://uop.quark.cn/cas/ajax/"
        private const val CLIENT_ID = "532"
        private const val QR_TEMPLATE = "https://su.quark.cn/4_eMHBJ?token=%s&client_id=532&ssb=weblogin&uc_param_str=&uc_biz_str=S%%3Acustom%%7COPT%%3ASAREA%%400%%7COPT%%3AIMMERSIVE%%401%%7COPT%%3ABACK_BTN_STYLE%%400"
        private const val ACCOUNT_INFO = "https://pan.quark.cn/account/info?lw=scan&st="
        private const val JSON_CT = "application/json;charset=UTF-8"
        private const val QR_TTL_MS = 170_000L
        private const val DIR_PAGE = 100
        private const val DIR_MAX_PAGES = 20
        private const val SHARE_PAGE = 50
        private const val SHARE_MAX_PAGES = 40

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    }
}
