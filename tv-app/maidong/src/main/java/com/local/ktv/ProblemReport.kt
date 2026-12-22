package com.local.ktv

import java.net.URLEncoder

/**
 * “报告问题”的纯逻辑：脱敏、拼报告、拼 GitHub 建单链接。
 * 提交后内容是公开的，宁可多抹掉一些。
 */
object ProblemReport {
    /** GitHub 正文上限 65536 字符，给用户写的描述留出余量。 */
    const val MAX_REPORT = 55_000
    const val MAX_LINK = 6_000

    data class Link(val url: String, val truncated: Boolean)

    /** 只有这些公开服务的主机名可以留下；其他主机可能是家里的 NAS 或自建地址。 */
    private val PUBLIC_HOSTS = listOf(
        "github.com", "githubusercontent.com", "cherryonline.cn", "ktvsky.com", "ktv1.top", "w345.my",
        "kk456.top", "desktok.top", "sktv.top", "quark.cn", "baidu.com", "origjoy.com",
    )

    private const val MEDIA = "ts|ls|kls|mp4|mkv|avi|mov|webm|mp3|flac|wav|mpg|mpeg|vob|dat|m4a|aac|lrc|ass|srt" +
        "|ape|rmvb|rm|wma|wmv|flv|f4v|m4v|3gp|asf|ogg|ogv|opus|m2ts|mts|tp|iso|cue|dsf|dff|aiff?|mka|amr|mid|kar"

    private val COOKIE = Regex("""(?i)\b(set-cookie|cookie|authorization)\b"?\s*[:=].*""")
    private val BEARER = Regex("""(?i)\bbearer\s+[\w.~+/=-]+""")
    private val COOKIE_PAIR = Regex("""(?i)\b(muse-portal-connector|BDUSS|STOKEN|__pus|__puus)\s*=\s*[^\s;,"']+""")
    /** 查询参数里可能有没编码的歌名和空格，分不清到哪里结束，问号后面整段不要。 */
    private val URL_QUERY = Regex("""(?i)\b(https?://[^\s"'<>?]*\?).*""")
    private val URL = Regex("""(?i)\b(https?|wss?|rtsp|ftp|smb|content|file)://[^\s"'<>\]]*""")
    private val EMAIL = Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""")
    private val PHONE = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")
    private val MAC = Regex("""(?<![0-9A-Fa-f])(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}(?![0-9A-Fa-f])""")
    // 至少 4 个冒号或带 ::，避开日志时间和 Kotlin 的行号。
    private val IPV6 = Regex(
        """(?<![\w:])(?:(?:[0-9A-Fa-f]{1,4}:){4,7}[0-9A-Fa-f]{0,4}|(?:[0-9A-Fa-f]{1,4}:)*:(?::[0-9A-Fa-f]{1,4})+|(?:[0-9A-Fa-f]{1,4}:)+:(?:[0-9A-Fa-f]{1,4}(?::[0-9A-Fa-f]{1,4})*)?)(?:%\w+)?(?![\w:])"""
    )
    private val IPV4 = Regex("""(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?::\d{1,5})?(?![\d.])""")
    private val SECRET = Regex(
        """(?i)(?<![\w-])([\w-]{0,40}(?:token|bduss|sign|appkey|app_key|sdk_key|password|passwd|pwd|secret|session_?id))("?\s*[=:]\s*"?)[^\s&,;"'}<]+"""
    )
    private val DEVICE = Regex(
        """(?i)\b(sn|serial|serialno|androidid|android_id|_mac|mac|_cid|device_id|deviceid|clientid|client_id|traceid|uid|account)("?\s*[=:]\s*"?)[^\s&,;"'}<]+"""
    )
    private val DEVICE_HEX = Regex("""(?<![0-9A-Za-z])(?=[0-9a-fA-F]*[a-fA-F])[0-9a-fA-F]{12}(?![0-9A-Za-z])""")
    private val PAN_ID = Regex("""\b(baidu|quark|nas):[^\s"',)\]]+""")
    private val HOST_WORD = Regex("""(?i)\b(resolve host|connect to|connection to|hostname|UnknownHostException:(?! Unable to| Host is)|CN=)\s*["']?([^\s"':,<]+)["']?""")
    private val CERT_NAMES = Regex("""(?i)(subjectAltNames\s*[:=]\s*)\[[^\]]*]?""")
    private const val TERMS = "title|singer|artist|keyword|query|nick_?name|nick|user_?name|user_?id|user|标题|歌名|歌手|搜索词|关键词|昵称|用户名"
    /** JSON 里的字段（引号可能转义过），值到哪里结束不好判断，后面整段不要。 */
    private val JSON_TERM = Regex("""(?i)\\*"[^"\\\s]{0,20}($TERMS|name)\\*"\s*:.*""")
    private val TERM = Regex("""(?i)($TERMS)\s*[=:：]\s*.*?(?=\s[A-Za-z_]+=|\s\||$)""")
    /** 路径后面的系统错误码要留下。只认真的错误码，歌名里常有“(EP版)”。 */
    private const val ERRNO = "ENOENT|EACCES|EPERM|ENOSPC|EDQUOT|EIO|EROFS|EBUSY|EINVAL|ENODEV|ENXIO|ENOTCONN|EISDIR|ENOTDIR|ENOTEMPTY|EEXIST|EMFILE|ENAMETOOLONG|ESTALE"
    // 路径里可能有带空格的歌名，一直抹到下一个字段或行尾。
    private val PATH = Regex("""(?<![\w.])/(storage|sdcard|mnt|data|udisk|Users)(?=/).*?(?=\s[A-Za-z_]+=|\s\||\s\((?:$ERRNO)\b|$)""")
    private val FILE_NAME = Regex("""(?i)[^=:|\[\]"'<>]*[^\s=:|\[\]"'<>/]\.($MEDIA)(?![\w.])""")
    private val LONG_TOKEN = Regex("""(?<![\w+=%-])(?=[\w+=%-]*\d)[\w+=%-]{32,}""")
    /** 日志行开头的时间、级别和标签，抹文件名时要保留。 */
    private val PREFIX = Regex("""^\d{4}-\d\d-\d\d [\d:.]+ [A-Z]+ (?:[A-Z][A-Z0-9_-]+ )?""")

    /** @param secrets 本机已知的敏感字面量：NAS 地址、设备标识等。 */
    fun sanitize(text: String, secrets: List<String> = emptyList()): String =
        text.split('\n').joinToString("\n") { line -> sanitizeLine(line, secrets) }

    private fun sanitizeLine(line: String, secrets: List<String>): String {
        val prefix = PREFIX.find(line)?.value.orEmpty()
        var s = line.substring(prefix.length)
        secrets.filter { it.length >= 4 }.sortedByDescending { it.length }
            .forEach { s = s.replace(it, "<已隐藏>", ignoreCase = true) }
        s = COOKIE.replace(s) { "${it.groupValues[1]}: <已隐藏>" }
        s = BEARER.replace(s, "Bearer <已隐藏>")
        s = COOKIE_PAIR.replace(s) { "${it.groupValues[1]}=<已隐藏>" }
        s = URL_QUERY.replace(s) { it.groupValues[1] }
        s = URL.replace(s) {
            val url = it.value.trimEnd(',', '.', ';', ')', '，', '。')
            safeUrl(url) + it.value.substring(url.length)
        }
        s = EMAIL.replace(s, "<邮箱>")
        s = MAC.replace(s, "<MAC>")
        s = IPV6.replace(s, "<IP>")
        s = IPV4.replace(s, "<IP>")
        s = SECRET.replace(s) { "${it.groupValues[1]}${it.groupValues[2]}<已隐藏>" }
        s = DEVICE.replace(s) { "${it.groupValues[1]}${it.groupValues[2]}<设备号>" }
        s = DEVICE_HEX.replace(s, "<设备号>")
        s = PHONE.replace(s, "<号码>")
        s = PAN_ID.replace(s) { "${it.groupValues[1]}:<编号>" }
        s = HOST_WORD.replace(s) {
            val (words, host) = it.destructured
            if (isPublic(host.substringBefore('/'))) it.value else "$words <主机>"
        }
        s = CERT_NAMES.replace(s) { "${it.groupValues[1]}<主机>" }
        s = JSON_TERM.replace(s) { "\"${it.groupValues[1]}\":<已隐藏>" }
        s = TERM.replace(s) { "${it.groupValues[1]}=<已隐藏>" }
        s = PATH.replace(s, "<路径>")
        s = FILE_NAME.replace(s) { if (it.value.startsWith(" ")) " <文件>" else "<文件>" }
        s = LONG_TOKEN.replace(s, "<长串>")
        return prefix + s
    }

    private fun isPublic(host: String): Boolean =
        PUBLIC_HOSTS.any { host.equals(it, true) || host.endsWith(".$it", true) }

    private fun safeUrl(url: String): String {
        val scheme = url.substringBefore("://")
        if (scheme.equals("file", true) || scheme.equals("content", true)) return "$scheme://<路径>"
        val rest = url.substringAfter("://")
        val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }.substringAfterLast('@')
        val host = authority.substringBefore(':').lowercase()
        val known = isPublic(host)
        val hasMore = rest.length > rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it + 1 }
        return "$scheme://${if (known) authority else "<主机>"}${if (hasMore) "/…" else ""}"
    }

    /** 设备信息在前，日志只留放得下的最新部分。[log] 应已脱敏。 */
    fun report(info: String, log: String, maxChars: Int = MAX_REPORT): String {
        val head = "$info\n\n最近日志（旧的在前）：\n"
        val tail = ArrayDeque<String>()
        var size = head.length
        for (line in log.trimEnd().split('\n').asReversed()) {
            if (size + line.length + 1 > maxChars) break
            tail.addFirst(line)
            size += line.length + 1
        }
        return head + tail.joinToString("\n")
    }

    /** 整条链接不超过 [maxLength]。放不下时只带描述、摘要和最近的错误。 */
    fun issueLink(repo: String, description: String, info: String, log: String, maxLength: Int = MAX_LINK): Link {
        val text = description.trim()
        val title = "问题报告：" + text.lineSequence().firstOrNull().orEmpty().take(40).ifEmpty { "（未填写）" }
        val base = "https://github.com/$repo/issues/new?title=${encode(title)}&body="
        val full = base + encode("$text\n\n${report(info, log)}")
        if (full.length <= maxLength) return Link(full, false)

        val note = "（内容过长，这里只带了摘要和最近的错误。完整日志已复制，请粘贴到下面。）"
        var shown = text
        fun body(errors: List<String>) =
            "$shown\n\n$info\n\n最近的错误：\n${errors.joinToString("\n")}\n\n$note\n"
        while (shown.isNotEmpty() && base.length + encode(body(emptyList())).length > maxLength) {
            shown = shown.take(shown.length * 3 / 4)
        }
        val errors = ArrayDeque<String>()
        for (line in log.split('\n').asReversed()) {
            if (" ERROR " !in line && " WARN " !in line) continue
            errors.addFirst(line.take(300))
            if (base.length + encode(body(errors)).length > maxLength) {
                errors.removeFirst()
                break
            }
        }
        return Link((base + encode(body(errors))).take(maxLength), true)
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
