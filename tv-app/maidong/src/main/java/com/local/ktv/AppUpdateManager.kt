package com.local.ktv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.security.MessageDigest

/** 从自己的 GitHub Release 检查并下载更新。 */
object AppUpdateManager {
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest"
    private const val AUTO_CHECK_INTERVAL_MS = 24 * 3600_000L
    private const val RETRY_INTERVAL_MS = 30 * 60_000L
    private const val ASSET_PREFIX = "kalaktv-tv"

    data class Release(
        val version: String,
        val title: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
        val size: Long,
        val digest: String,
    )

    sealed class Check {
        /** 仓库或 Release 还不存在。 */
        object NotPublished : Check()
        object UpToDate : Check()
        data class Available(val release: Release) : Check()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("app_update", Context.MODE_PRIVATE)

    /** 自动检查每天最多一次；没查成的隔半小时才能再试。 */
    fun autoCheckDue(context: Context): Boolean = prefs(context).let {
        dueForAutoCheck(it.getLong("checkedAt", 0L), it.getLong("failedAt", 0L), System.currentTimeMillis())
    }

    /** 拿到明确结果（有新版、没有新版、还没发布）才算查过。 */
    fun recordCheck(context: Context, success: Boolean) =
        prefs(context).edit().putLong(if (success) "checkedAt" else "failedAt", System.currentTimeMillis()).apply()

    /** 时钟被往回拨过也算到期，避免永远不再检查。 */
    internal fun dueForAutoCheck(checkedAt: Long, failedAt: Long, now: Long): Boolean {
        fun passed(since: Long, interval: Long) = now < since || now - since >= interval
        return passed(checkedAt, AUTO_CHECK_INTERVAL_MS) && passed(failedAt, RETRY_INTERVAL_MS)
    }

    fun check(currentVersion: String, result: (Result<Check>) -> Unit) {
        Thread({
            result(runCatching {
                val connection = HttpsFetch.open(LATEST_RELEASE_API, "application/vnd.github+json")
                try {
                    val code = connection.responseCode
                    if (code == 404) return@runCatching Check.NotPublished
                    require(code == 200) { "检查更新失败：HTTP $code" }
                    parseRelease(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }, currentVersion)
                } finally {
                    connection.disconnect()
                }
            })
        }, "update-check").start()
    }

    internal fun parseRelease(json: String, currentVersion: String): Check {
        val root = JSONObject(json)
        val version = root.optString("tag_name").trim().removePrefix("v")
        if (version.isEmpty() || compareVersions(version, currentVersion) <= 0) return Check.UpToDate
        val assets = root.optJSONArray("assets") ?: return Check.UpToDate
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (!name.startsWith(ASSET_PREFIX) || !name.endsWith(".apk") || !url.startsWith("https://")) continue
            return Check.Available(Release(
                version = version,
                title = root.text("name").ifBlank { "KalaKTV $version" },
                notes = root.text("body"),
                apkUrl = url,
                apkName = name,
                size = asset.optLong("size", 0L),
                digest = asset.text("digest"),
            ))
        }
        return Check.UpToDate
    }

    private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

    /** 进行中的下载。取消后不再回调，下了一半的文件也删掉。 */
    class Download internal constructor() {
        @Volatile internal var cancelled = false
            private set
        @Volatile private var connection: HttpURLConnection? = null

        internal fun attach(value: HttpURLConnection) {
            connection = value
            if (cancelled) value.disconnect()
        }

        fun cancel() {
            cancelled = true
            // 断开连接会等流关闭，不能占着主线程。
            connection?.let { Thread({ runCatching { it.disconnect() } }, "update-cancel").start() }
        }
    }

    private val SHA256 = Regex("sha256:[0-9a-f]{64}", RegexOption.IGNORE_CASE)
    fun hasDigest(release: Release): Boolean = SHA256.matches(release.digest)

    fun download(
        context: Context,
        release: Release,
        progress: (Int) -> Unit,
        result: (Result<File>) -> Unit,
    ): Download {
        val job = Download()
        Thread({
            val directory = File(context.externalCacheDir ?: context.cacheDir, "updates").apply { mkdirs() }
            val target = File(directory, "kalaktv-tv-update.apk")
            val partial = File(directory, "${target.name}.download")
            val outcome = runCatching {
                partial.delete()
                target.delete()
                val connection = HttpsFetch.open(release.apkUrl, connectTimeout = 15_000, readTimeout = 30_000)
                job.attach(connection)
                try {
                    require(connection.responseCode == 200) { "下载失败：HTTP ${connection.responseCode}" }
                    val total = if (release.size > 0) release.size else connection.contentLengthCompat()
                    var lastPercent = -1
                    connection.inputStream.use { input ->
                        FileOutputStream(partial).use { output ->
                            val buffer = ByteArray(128 * 1024)
                            var downloaded = 0L
                            while (true) {
                                val count = input.read(buffer)
                                check(!job.cancelled) { "已取消" }
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                downloaded += count
                                val percent = if (total > 0) (downloaded * 100 / total).toInt().coerceIn(0, 100) else 0
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    progress(percent)
                                }
                            }
                            output.fd.sync()
                        }
                    }
                } finally {
                    connection.disconnect()
                }
                check(!job.cancelled) { "已取消" }
                verify(context, release, partial)
                require(partial.renameTo(target)) { "无法保存安装包" }
                target
            }
            if (outcome.isFailure) {
                partial.delete()
                target.delete()
            }
            if (!job.cancelled) result(outcome)
        }, "update-download").start()
        return job
    }

    private fun verify(context: Context, release: Release, apk: File) {
        fileProblem(apk, release.size, release.digest)?.let { error(it) }
        val manager = context.packageManager
        val downloaded = requireNotNull(manager.getPackageArchiveInfo(apk.absolutePath, signingFlags())) {
            "下载到的文件不是能识别的安装包"
        }
        val installed = manager.getPackageInfo(context.packageName, signingFlags())
        require(downloaded.packageName == context.packageName) { "下载到的不是本应用的安装包" }
        require(versionCode(downloaded) > versionCode(installed)) { "下载到的版本不比当前版本新，已删除" }
        val mine = signers(installed)
        require(mine.isNotEmpty() && mine == signers(downloaded)) { "安装包签名与当前应用不一致，已删除" }
    }

    /** 大小和 sha256 核对；返回给用户看的原因，没问题返回 null。 */
    internal fun fileProblem(file: File, size: Long, digest: String): String? {
        if (file.length() == 0L || (size > 0 && file.length() != size)) return "下载的安装包不完整，已删除"
        if (!SHA256.matches(digest)) return "这个版本没有提供校验值，请在电脑上下载后用 U 盘安装"
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        val actual = "sha256:" + hash.digest().joinToString("") { "%02x".format(it) }
        return if (actual.equals(digest, ignoreCase = true)) null else "安装包校验值不对，可能下载出错或被改过，已删除"
    }

    @Suppress("DEPRECATION")
    private fun signingFlags(): Int = if (Build.VERSION.SDK_INT >= 28) {
        PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
    } else PackageManager.GET_SIGNATURES

    /** 部分系统读安装包文件时拿不到 signingInfo，退回旧字段。 */
    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> {
        val modern = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null
        return (modern?.takeIf { it.isNotEmpty() } ?: info.signatures).orEmpty().map { it.toCharsString() }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    /**
     * 直接启动系统 Package Installer 安装 APK。
     *
     * Android 8+ 不再手动跳转 Settings 权限列表 (TV 遥控器难以操作),
     * 而是把 APK URI 交给系统安装器; 若缺少"允许安装未知应用"权限,
     * 系统安装器会自动弹出授权对话框, 用户确认后即可继续安装。
     */
    fun install(activity: Activity, apk: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // Android 7+ 允许系统安装器直接拿到 URI 权限, 无需 NEW_TASK
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        activity.startActivity(intent)
    }

    internal fun compareVersions(left: String, right: String): Int {
        fun parts(value: String) = value.removePrefix("v").split(Regex("[^0-9]+"))
            .filter(String::isNotEmpty).map { it.toIntOrNull() ?: 0 }
        val a = parts(left)
        val b = parts(right)
        for (index in 0 until maxOf(a.size, b.size)) {
            val compared = (a.getOrNull(index) ?: 0).compareTo(b.getOrNull(index) ?: 0)
            if (compared != 0) return compared
        }
        return 0
    }
}
