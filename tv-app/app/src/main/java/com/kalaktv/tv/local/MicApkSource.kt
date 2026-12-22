package com.kalaktv.tv.local

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** 电视自带的麦克风安装包：已解到本机的文件和它的版本信息（与 NAS 的 /api/config mic_app 同字段）。 */
data class MicApk(
    val file: File,
    val version: String?,
    val versionCode: Long?,
    val size: Long,
    val sha256: String,
)

/**
 * 单机模式下由电视提供麦克风安装包下载：构建时把 mic-app 的 release 包放进 assets/mic/kalaktv-mic.apk，
 * 第一次有人要时解到 [dir]，之后直接用；电视应用升级（[stamp] 变了）后重新解一次。
 * assets 里没有这个包（debug 构建没先打 mic 包）时返回 null，手机页显示“没带安装包”。
 *
 * [openAsset] 打开 assets 里的包；[readVersion] 从解出来的 apk 读 versionName / versionCode（安卓上用 PackageManager）。
 */
class MicApkSource(
    private val dir: File,
    private val stamp: String,
    private val openAsset: () -> InputStream?,
    private val readVersion: (File) -> Pair<String?, Long?>,
) {
    private val lock = Any()
    @Volatile private var cached: MicApk? = null
    @Volatile private var missing = false
    /** 上次解包失败（磁盘满等）的时间；一分钟内不再重试，免得每个请求都在锁里重拷 20MB。 */
    @Volatile private var failedAt = 0L

    fun get(): MicApk? {
        cached?.let { if (it.file.isFile) return it }
        if (missing) return null
        synchronized(lock) {
            cached?.let { if (it.file.isFile) return it }
            if (missing) return null
            if (failedAt != 0L && System.currentTimeMillis() - failedAt < RETRY_MS) return null
            val r = runCatching { prepare() }.getOrNull()
            if (r == null) {
                missing = openAsset()?.use { false } ?: true
                failedAt = System.currentTimeMillis()
            } else failedAt = 0L
            cached = r
            return r
        }
    }

    private fun prepare(): MicApk? {
        val apk = File(dir, APK_NAME)
        val stampFile = File(dir, "$APK_NAME.stamp")
        val fresh = apk.isFile && stampFile.isFile && stampFile.readText() == stamp
        if (!fresh) {
            val input = openAsset() ?: return null
            dir.mkdirs()
            val tmp = File(dir, "$APK_NAME.tmp")
            try {
                input.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
            stampFile.delete()
            if (!tmp.renameTo(apk)) { tmp.delete(); return null }
            stampFile.writeText(stamp)
        }
        val (version, code) = runCatching { readVersion(apk) }.getOrDefault(null to null)
        return MicApk(apk, version, code, apk.length(), sha256(apk))
    }

    companion object {
        const val APK_NAME = "kalaktv-mic.apk"
        const val RETRY_MS = 60_000L
        const val ASSET_PATH = "mic/$APK_NAME"
        /** 与 NAS 服务端同一个下载地址，手机页不用分模式。 */
        const val URL = "/phone/dl/$APK_NAME"

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i ->
                val buf = ByteArray(64 * 1024)
                while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
