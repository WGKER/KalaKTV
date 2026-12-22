package com.local.ktv

import java.net.HttpURLConnection
import java.net.URL

/** 只走 HTTPS 的 GET：跳转逐次跟随并复核，任何一跳不是 HTTPS 就拒绝。 */
internal object HttpsFetch {
    fun open(url: String, accept: String = "*/*", connectTimeout: Int = 10_000, readTimeout: Int = 15_000): HttpURLConnection {
        var current = requireHttps(URL(url))
        repeat(6) {
            val connection = (current.openConnection() as HttpURLConnection).apply {
                this.connectTimeout = connectTimeout
                this.readTimeout = readTimeout
                instanceFollowRedirects = false
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "KalaKTV/${BuildConfig.VERSION_NAME}")
            }
            if (connection.responseCode !in 300..399) return connection
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            current = redirect(current, location)
        }
        error("跳转次数过多")
    }

    fun requireHttps(url: URL): URL = url.also { require(it.protocol == "https") { "只允许 HTTPS 地址" } }

    fun redirect(from: URL, location: String?): URL {
        require(!location.isNullOrBlank()) { "跳转缺少地址" }
        return requireHttps(URL(from, location))
    }
}
