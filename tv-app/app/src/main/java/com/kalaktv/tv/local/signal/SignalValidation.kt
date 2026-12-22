package com.kalaktv.tv.local

internal val ROOM_NAME_RE = Regex("[A-Za-z0-9_-]{1,32}")
internal val CLIENT_ID_RE = Regex("[A-Za-z0-9_-]{1,64}")
internal const val DEFAULT_NAME = "匿名"

/** 同 room.py clean_name：空白折叠、截到 32 字符、空的算“匿名”。 */
internal fun cleanName(name: String?): String =
    name.orEmpty().split(Regex("[\\s\\u3000]+")).filter { it.isNotEmpty() }.joinToString(" ")
        // 按码点截，和 room.py 一致，也不会把 emoji 切成半个
        .let { if (it.codePointCount(0, it.length) > 32) it.substring(0, it.offsetByCodePoints(0, 32)) else it }
        .ifEmpty { DEFAULT_NAME }

/** 参数不合法：握手成功后立即以 4400 关闭（m2-protocol 3.1）。 */
internal fun rejectWs(reason: String): LocalHttpServer.WsListener = object : LocalHttpServer.WsListener {
    override fun onOpen(conn: LocalHttpServer.WsConn) = conn.close(LocalHttpServer.CLOSE_BAD_REQUEST, reason)
}
