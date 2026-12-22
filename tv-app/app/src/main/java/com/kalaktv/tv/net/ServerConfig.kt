package com.kalaktv.tv.net

import android.content.SharedPreferences
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Locale

/** 服务端地址与本机客户端 id，存在 SharedPreferences。 */
class ServerConfig(private val prefs: SharedPreferences) {

    /**
     * 电视内置本地服务的运行时地址（如 `http://127.0.0.1:8090`），不持久化；
     * 只在单机主控模式（[standalone]）下作为 Api / RoomSocket 的目标。
     */
    @Volatile var localBaseUrl: String? = null

    /**
     * 现算电视局域网地址（如 `http://192.168.1.20:8090`）的函数，由 Ktv 在本机服务启动时设置、停止时清空。
     * 每次用时现算：换 Wi-Fi / DHCP 换地址后二维码跟着变。
     */
    @Volatile var lanAddress: (() -> String?)? = null

    /** 电视局域网可访问地址；取不到或只拿到回环地址时为 null（手机打不开 127.0.0.1，宁可不出二维码）。 */
    val lanBaseUrl: String? get() = lanAddress?.invoke()?.takeUnless { isLoopbackUrl(it) }

    /** 外部 NAS 服务端根地址（持久化），如 `http://192.168.1.20:8000`；未配置为 null。 */
    var nasUrl: String?
        get() = prefs.getString(K_BASE, null)?.takeIf { it.isNotBlank() }
        set(v) { prefs.edit().putString(K_BASE, v?.takeIf { it.isNotBlank() }).apply() }

    /**
     * 模式只由 [nasUrl] 决定，不加开关：
     * - 配了 NAS → NAS 直连模式，Api / RoomSocket / 二维码 / 更新全部指向 NAS（与 main 一致）；
     * - 没配 → 单机主控模式，连电视内置本地服务。
     */
    val standalone: Boolean get() = nasUrl == null

    /** 配没配 NAS。 */
    val hasNas: Boolean get() = nasUrl != null

    /**
     * 有没有可连的服务：NAS 模式连 NAS；单机模式本机服务随 Ktv.start() 起来，冷启动时 [localBaseUrl] 还没赋值也算有。
     * 首页据此决定要不要显示“还没服务端”的引导、要不要跑局域网发现（两种模式都不需要）。
     */
    val hasService: Boolean get() = hasNas || standalone

    /** 当前 Api / RoomSocket / 麦克风信令实际连接的根地址。 */
    val baseUrl: String? get() = nasUrl ?: localBaseUrl

    /** 每台电视一个随机 id（协议第 0 节），首次读取时生成。 */
    val clientId: String
        get() = prefs.getString(K_ID, null) ?: newId().also { prefs.edit().putString(K_ID, it).apply() }

    val wsUrl: String? get() = baseUrl?.let { wsUrlFor(it, clientId) }

    /** 二维码内容：NAS 模式是 NAS 的手机页（协议第 5 节：电视自己拼）；单机模式是电视局域网地址的手机页。 */
    val phoneUrl: String? get() = (nasUrl ?: lanBaseUrl)?.let { it.trimEnd('/') + "/phone/" }

    /** 检查更新的服务端：只有 NAS 提供 /api/update/tv；单机模式没有更新源。三处 Updater 都用它。 */
    val updateBaseUrl: String? get() = nasUrl

    sealed class Validation {
        data class Ok(val url: String) : Validation()
        data class Bad(val reason: String) : Validation()
    }

    companion object {
        const val ROOM = "default"
        const val TV_NAME = "客厅电视"
        private const val K_BASE = "server_base"
        private const val K_ID = "client_id"

        /**
         * 把用户输入的地址整理成 `scheme://host[:port]`。只接受 http/https；没写协议按 http；
         * 没写端口时保持不写（http 80 / https 443）。不合法返回 null。
         */
        fun normalize(input: String): String? {
            var s = input.trim().trimEnd('/')
            if (s.isEmpty()) return null
            if (!s.contains("://")) s = "http://$s"
            val scheme = s.substringBefore("://").lowercase()
            if (scheme != "http" && scheme != "https") return null
            val rest = s.substringAfter("://")
            // 根地址后面再拼 /api、/ws：带查询串、片段或账号信息的地址拼出来都是错的，直接拒绝
            if (rest.any { it == '?' || it == '#' || it == '@' || it == '\\' }) return null
            val hostPort = rest.substringBefore('/')
            if (hostPort.isEmpty() || hostPort.any { it.isWhitespace() }) return null
            val host = if (hostPort.startsWith("[")) hostPort.substringBefore("]") + "]" else hostPort.substringBefore(':')
            if (host.isEmpty() || host == "[]") return null
            val portPart = hostPort.removePrefix(host)
            if (portPart.isNotEmpty()) {
                val p = portPart.removePrefix(":").toIntOrNull() ?: return null
                if (p !in 1..65535) return null
            }
            val path = rest.removePrefix(hostPort).trimEnd('/')
            return "$scheme://$hostPort$path"
        }

        /**
         * 只接受 http/https、有主机名的根地址（复用引导页的 [normalize]）；
         * 拒绝回环、0.0.0.0 和电视自己的地址：NAS 指向自己会让代理无限回环。
         * 主机名不做 DNS 解析（避免阻塞服务线程），只按字面判断。
         */
        fun validateNasUrl(input: String, selfHosts: Set<String>): Validation {
            val url = normalize(input) ?: return Validation.Bad("NAS 地址无效：只支持 http/https，需要主机名")
            val hostPort = url.substringAfter("://").substringBefore('/')
            val host0 = (if (hostPort.startsWith("[")) hostPort.substringBefore("]").removePrefix("[")
                else hostPort.substringBefore(':')).lowercase(Locale.ROOT)
            // 尾点（localhost.）在解析时等价于不带点
            val host = host0.trimEnd('.')
            if (host.isEmpty()) return Validation.Bad("NAS 地址缺少主机名")
            // 最后一段是数字（或 0x 十六进制）就当 IP：只认标准点分四段十进制。127.1、2130706433、0x7f.0.0.1、0177.0.0.1
            // 这类 inet_aton 写法会被系统解析器当成回环，字面判断拦不住，直接拒绝
            if (':' !in host && Regex("""^(0x[0-9a-f]*|\d+)$""").matches(host.substringAfterLast('.')) && !isStrictDottedQuad(host))
                return Validation.Bad("NAS 地址的 IP 写法不规范，请写成 192.168.x.x 形式")
            if (host == "localhost" || host.endsWith(".localhost")) return Validation.Bad("NAS 地址不能指向电视自己")
            val literal = literalIp(host)
            if (literal != null && (literal.isLoopbackAddress || literal.isAnyLocalAddress))
                return Validation.Bad("NAS 地址不能指向电视自己")
            val self = selfHosts.map { it.lowercase(Locale.ROOT) }.toSet()
            if (host in self || (literal != null && literal.hostAddress?.lowercase(Locale.ROOT) in self))
                return Validation.Bad("NAS 地址不能指向电视自己")
            return Validation.Ok(url)
        }

        private fun isStrictDottedQuad(host: String): Boolean {
            val parts = host.split('.')
            return parts.size == 4 && parts.all { p ->
                p.isNotEmpty() && p.length <= 3 && p.all(Char::isDigit) && (p == "0" || !p.startsWith("0")) && p.toInt() <= 255
            }
        }

        /** 只解析字面 IP，不触发 DNS。 */
        private fun literalIp(host: String): InetAddress? {
            val v4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
            return when {
                v4.matches(host) -> if (host.split('.').all { it.toInt() in 0..255 }) runCatching { InetAddress.getByName(host) }.getOrNull() else null
                ':' in host && host.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' } ->
                    runCatching { InetAddress.getByName(host) }.getOrNull()
                else -> null
            }
        }

        fun localInterfaceHosts(): Set<String> = runCatching {
            val out = HashSet<String>()
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { nif ->
                nif.inetAddresses.toList().forEach { a ->
                    val h = a.hostAddress ?: return@forEach
                    out += h.substringBefore('%').lowercase(Locale.ROOT)
                    if (a is Inet4Address) out += h
                }
            }
            out
        }.getOrDefault(emptySet())

        /** 引导页、局域网发现用：拿本机网卡地址做 [validateNasUrl]。 */
        fun checkNasUrl(input: String): Validation = validateNasUrl(input, localInterfaceHosts())

        private fun isLoopbackUrl(url: String): Boolean {
            val host = url.substringAfter("://").substringBefore('/').let { hp ->
                if (hp.startsWith("[")) hp.substringBefore("]").removePrefix("[") else hp.substringBefore(':')
            }.lowercase(Locale.ROOT)
            return host == "localhost" || host.startsWith("127.") || host == "::1" || host == "0.0.0.0"
        }

        fun wsUrlFor(base: String, id: String): String {
            val ws = when {
                base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
                else -> "ws://" + base.removePrefix("http://")
            }
            return ws.trimEnd('/') + "/ws/room?room=$ROOM&role=tv&id=$id&name=" +
                java.net.URLEncoder.encode(TV_NAME, "UTF-8").replace("+", "%20")
        }

        private fun newId(): String {
            val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
            val r = SecureRandom()
            return "tv_" + (1..12).map { chars[r.nextInt(chars.length)] }.joinToString("")
        }
    }
}
