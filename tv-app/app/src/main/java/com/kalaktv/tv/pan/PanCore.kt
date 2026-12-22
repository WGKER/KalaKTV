package com.kalaktv.tv.pan

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.kalaktv.tv.play.DirectMedia
import com.kalaktv.tv.play.TrackMode
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PanEntry(
    val id: String,
    val name: String,
    val isDir: Boolean,
    val size: Long = 0L,
    val path: String = "",
    val shareFidToken: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("is_dir", isDir)
        .put("size", size)
        .put("path", path)
        .apply { if (shareFidToken != null) put("share_fid_token", shareFidToken) }
}

data class PanShare(
    val driveId: String,
    val shareId: String,
    val pwd: String = "",
) {
    fun url(): String = when (driveId) {
        QUARK -> "https://pan.quark.cn/s/$shareId" + if (pwd.isNotEmpty()) "?pwd=$pwd" else ""
        BAIDU -> "https://pan.baidu.com/s/$shareId" + if (pwd.isNotEmpty()) "?pwd=$pwd" else ""
        else -> ""
    }

    companion object {
        const val QUARK = "quark"
        const val BAIDU = "baidu"

        private val QUARK_RE = Pattern.compile("https?://pan\\.quark\\.cn/s/([0-9A-Za-z]+)")
        private val BAIDU_RE = Pattern.compile("https?://pan\\.baidu\\.com/s/([0-9A-Za-z_-]+)")
        // share/init?surl=X 与短链 /s/1X 是同一个分享
        private val BAIDU_INIT_RE = Pattern.compile("https?://pan\\.baidu\\.com/share/init\\?(?:[^\\s#]*&)?surl=([0-9A-Za-z_-]+)")
        private val PWD_QUERY_RE = Pattern.compile("[?&]pwd=([0-9A-Za-z]{4})")
        private val PWD_TEXT_RE = Pattern.compile("(?:提取码|密码)[：:\\s]*([0-9A-Za-z]{4})")

        fun parse(text: String, explicitPwd: String = ""): PanShare? {
            val pwd = explicitPwd.trim().ifEmpty {
                val m1 = PWD_QUERY_RE.matcher(text)
                if (m1.find()) m1.group(1)!! else {
                    val m2 = PWD_TEXT_RE.matcher(text)
                    if (m2.find()) m2.group(1)!! else ""
                }
            }
            val qm = QUARK_RE.matcher(text)
            if (qm.find()) return PanShare(QUARK, qm.group(1)!!, pwd)
            val bm = BAIDU_RE.matcher(text)
            if (bm.find()) return PanShare(BAIDU, bm.group(1)!!, pwd)
            val im = BAIDU_INIT_RE.matcher(text)
            if (im.find()) return PanShare(BAIDU, "1" + im.group(1)!!, pwd)
            return null
        }
    }
}

enum class QrStatus { WAITING, SCANNED, CONFIRMED, EXPIRED }

data class QrSession(
    val sessionId: String,
    val driveId: String,
    val qrText: String?,
    val qrPng: ByteArray?,
    val createdAt: Long,
    val state: MutableMap<String, String> = LinkedHashMap(),
)

class PanException(
    val driveId: String,
    val kind: Kind,
    override val message: String,
    /** 网盘接口返回的错误码；网络或本机错误为 null。 */
    val code: Long? = null,
) : Exception(message) {
    enum class Kind { AUTH, QUOTA, SHARE_GONE, STORAGE, OTHER }
    val isAuth: Boolean get() = kind == Kind.AUTH
}

/** 目录或分享的列表结果；[truncated] 表示到了翻页上限，后面还有没取到的。 */
class PanListing(private val items: List<PanEntry>, val truncated: Boolean = false) : List<PanEntry> by items

interface PanDrive {
    val id: String
    val name: String
    fun isLoggedIn(): Boolean
    fun logout()
    fun startQr(): QrSession
    fun pollQr(session: QrSession): QrStatus
    /** 浏览自己网盘目录（夸克传 fid，默认 "0"；百度传路径，默认 "/"）。 */
    fun listDir(dir: String): PanListing
    /** 搜索自己网盘中的音视频文件。 */
    fun searchMine(keyword: String): List<PanEntry>
    /** 解析公开分享链接中的音视频文件。 */
    fun listShare(share: PanShare): PanListing
    /** 取自己网盘文件的直连播放信息（默认原画单连接，保留双音轨）。 */
    fun resolveOwnPlay(entry: PanEntry, trackMode: TrackMode = TrackMode.DUAL_TRACK, accompIndex: Int = 0): DirectMedia
    /** 将分享链接中的单曲转存到专属目录并取直连播放信息。 */
    fun prepareSharePlay(share: PanShare, entry: PanEntry, trackMode: TrackMode = TrackMode.DUAL_TRACK, accompIndex: Int = 0): DirectMedia
}

interface PanVault {
    fun read(name: String): String?
    fun write(name: String, value: String)
    fun delete(name: String)
}

/** 写入并回读校验；没存住就抛 [PanException.Kind.STORAGE]，不能当作成功。 */
fun PanVault.writeVerified(owner: String, name: String, value: String) {
    val failure = try {
        write(name, value)
        if (read(name) == value) return
        "回读内容不一致"
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }
    throw PanException(owner, PanException.Kind.STORAGE, "凭据保存失败（$failure），请重试")
}

/** 登录态缓存：第一次读凭据库（要做 Keystore 解密），之后只看内存。 */
class PanLoginState(private val load: () -> Boolean) {
    @Volatile private var cached: Boolean? = null

    /** 每次登录 / 退出 / 过期加一，用来忽略旧请求带回的“登录失效”。 */
    @Volatile var epoch = 0
        private set

    fun get(): Boolean = cached ?: synchronized(this) { cached ?: load().also { cached = it } }

    @Synchronized
    fun set(value: Boolean) {
        cached = value
        epoch++
    }
}

class MemoryPanVault : PanVault {
    private val map = LinkedHashMap<String, String>()
    @Synchronized override fun read(name: String): String? = map[name]
    @Synchronized override fun write(name: String, value: String) { map[name] = value }
    @Synchronized override fun delete(name: String) { map.remove(name) }
}

/** AES-256-GCM 凭据库（Android Keystore，镜像 ElderTV KeystoreVault）。 */
class KeystorePanVault internal constructor(
    private val dir: File,
    private val keySource: () -> SecretKey,
) : PanVault {
    constructor(context: Context) : this(File(context.filesDir, "pan"), ::keystoreKey)

    init {
        if (!dir.exists()) dir.mkdirs()
    }

    private fun key(): SecretKey = keySource()

    private fun file(name: String) = File(dir, name.replace(Regex("[^a-zA-Z0-9_.-]"), "_") + ".bin")

    @Synchronized
    override fun read(name: String): String? {
        val f = file(name)
        if (!f.exists()) return null
        return runCatching {
            val all = f.readBytes()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all.copyOfRange(0, IV)))
            String(c.doFinal(all, IV, all.size - IV), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    @Synchronized
    override fun write(name: String, value: String) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = c.iv
        val body = c.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        val target = file(name)
        val tmp = File(dir, target.name + ".tmp")
        tmp.outputStream().use { it.write(iv); it.write(body) }
        if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true).also { tmp.delete() }
    }

    @Synchronized
    override fun delete(name: String) {
        file(name).delete()
    }

    companion object {
        private const val ALIAS = "kalaktv_pan_v1"
        private const val IV = 12

        private fun keystoreKey(): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val entry = ks.getEntry(ALIAS, null)
            if (entry is KeyStore.SecretKeyEntry) return entry.secretKey
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return gen.generateKey()
        }
    }
}

object PanCookies {
    fun parse(raw: String?): MutableMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (raw.isNullOrBlank()) return out
        for (part in raw.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq).trim()
            val v = part.substring(eq + 1).trim()
            if (k.isNotEmpty()) out[k] = v
        }
        return out
    }

    fun merge(jar: MutableMap<String, String>, setCookies: List<String>): Boolean {
        var changed = false
        for (sc in setCookies) {
            val first = sc.substringBefore(';').trim()
            val eq = first.indexOf('=')
            if (eq <= 0) continue
            val k = first.substring(0, eq).trim()
            val v = first.substring(eq + 1).trim()
            if (k.isEmpty()) continue
            if (v.isEmpty() || v.equals("deleted", ignoreCase = true)) {
                if (jar.remove(k) != null) changed = true
            } else if (jar[k] != v) {
                jar[k] = v
                changed = true
            }
        }
        return changed
    }

    fun join(jar: Map<String, String>): String = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

/** 记录本机转存过的文件，最多保留 MAX_ITEMS 份，只清理自己转存的文件。 */
class PanShelf(private val vault: PanVault, driveId: String) {
    data class Item(val key: String, val saved: String, val at: Long)
    private val storeKey = "$driveId.shelf"

    @Synchronized
    fun find(key: String): Item? = load().firstOrNull { it.key == key }

    @Synchronized
    fun put(key: String, saved: String, now: Long): List<String> {
        val items = load().filterNot { it.key == key }.toMutableList()
        items.add(Item(key, saved, now))
        val evicted = ArrayList<String>()
        while (items.size > MAX_ITEMS) evicted.add(items.removeAt(0).saved)
        save(items)
        return evicted
    }

    @Synchronized
    fun remove(key: String) {
        save(load().filterNot { it.key == key })
    }

    @Synchronized
    fun clear() {
        vault.delete(storeKey)
    }

    private fun load(): List<Item> {
        val raw = vault.read(storeKey) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Item(o.optString("k"), o.optString("s"), o.optLong("t"))
        }
    }

    private fun save(items: List<Item>) {
        val arr = JSONArray()
        for (it in items) arr.put(JSONObject().put("k", it.key).put("s", it.saved).put("t", it.at))
        // 书架只是记账，写失败不该挡住这次播放
        runCatching { vault.write(storeKey, arr.toString()) }
    }

    companion object {
        const val MAX_ITEMS = 4
    }
}

object PanMediaFilter {
    private val EXTS = setOf("mp4", "mkv", "ts", "mpg", "mpeg", "avi", "mov", "flv", "webm", "m2ts", "vob", "dat", "mp3", "flac", "wav", "m4a")
    /** 纯音频（没有画面、没有双音轨可选）：网盘点歌走单轨，百度要用音频流类型。 */
    private val AUDIO = setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "ape")
    fun isAudio(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return false
        return name.substring(dot + 1).lowercase(Locale.ROOT) in AUDIO
    }

    fun isMedia(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return false
        return name.substring(dot + 1).lowercase(Locale.ROOT) in EXTS
    }
}

interface PanHttp {
    data class Resp(val code: Int, val body: String, val headers: Map<String, List<String>>) {
        fun headers(name: String): List<String> = headers[name.lowercase(Locale.ROOT)] ?: emptyList()
        fun header(name: String): String? = headers(name).firstOrNull()
    }

    @Throws(IOException::class)
    fun exec(method: String, url: String, headers: Map<String, String>, body: String?, contentType: String?): Resp

    @Throws(IOException::class)
    fun bytes(url: String, headers: Map<String, String>): ByteArray
}

class OkPanHttp(baseClient: OkHttpClient) : PanHttp {
    private val client = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    override fun exec(method: String, url: String, headers: Map<String, String>, body: String?, contentType: String?): PanHttp.Resp {
        val rb = Request.Builder().url(url)
        headers.forEach { (k, v) -> rb.header(k, v) }
        val reqBody = body?.toRequestBody(contentType?.toMediaTypeOrNull())
            ?: if (method == "POST" || method == "PUT") ByteArray(0).toRequestBody(null) else null
        rb.method(method, reqBody)
        client.newCall(rb.build()).execute().use { r ->
            val hdrs = LinkedHashMap<String, MutableList<String>>()
            for (i in 0 until r.headers.size) {
                val k = r.headers.name(i).lowercase(Locale.ROOT)
                hdrs.computeIfAbsent(k) { ArrayList() }.add(r.headers.value(i))
            }
            return PanHttp.Resp(r.code, r.body.string(), hdrs)
        }
    }

    override fun bytes(url: String, headers: Map<String, String>): ByteArray {
        val rb = Request.Builder().url(url)
        headers.forEach { (k, v) -> rb.header(k, v) }
        client.newCall(rb.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body.bytes()
        }
    }
}
