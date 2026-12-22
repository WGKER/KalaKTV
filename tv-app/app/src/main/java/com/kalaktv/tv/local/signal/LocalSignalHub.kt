package com.kalaktv.tv.local

import org.json.JSONObject

/**
 * 麦克风 WebRTC 信令中继（镜像 server/homektv/signaling.py）：
 * 仅中继 offer / answer / ice，维护每个房间的 tv + 最多 4 支手机麦，并在上下线时回调房间 presence。
 * 发送只入队不阻塞，所以一把锁管全部房间。
 */
class LocalSignalHub(
    private val onMicsChanged: (room: String, mics: List<Pair<String, String>>) -> Unit = { _, _ -> },
) {
    private class SRoom {
        var tv: LocalHttpServer.WsConn? = null
        val phones = LinkedHashMap<String, Pair<LocalHttpServer.WsConn, String>>()
        fun empty() = tv == null && phones.isEmpty()
    }

    private val lock = Any()
    private val rooms = HashMap<String, SRoom>()

    fun attach(req: LocalHttpServer.HttpRequest): LocalHttpServer.WsListener {
        val role = req.query["role"].orEmpty()
        val roomName = req.query["room"] ?: "default"
        val pid = if (role == "phone") req.query["id"].orEmpty().ifEmpty { "default" } else ""
        if (role != "tv" && role != "phone" || !ROOM_NAME_RE.matches(roomName) ||
            role == "phone" && !CLIENT_ID_RE.matches(pid)
        ) {
            return rejectWs("bad role/room/id")
        }
        val name = if (role == "phone") cleanName(req.query["name"]) else ""

        return object : LocalHttpServer.WsListener {
            override fun onOpen(conn: LocalHttpServer.WsConn) = synchronized(lock) {
                val room = rooms.getOrPut(roomName) { SRoom() }
                if (role == "phone" && pid !in room.phones && room.phones.size >= MAX_PHONES) {
                    conn.close(LocalHttpServer.CLOSE_ROOM_FULL, "room full")
                    return@synchronized
                }
                // 先登记新连接再踢旧的：旧连接收尾时看到槽位不是自己，就不会清槽位、不发 leave
                val old = if (role == "tv") room.tv.also { room.tv = conn } else room.phones.put(pid, conn to name)?.first
                old?.close(LocalHttpServer.CLOSE_REPLACED, "replaced")
                if (role == "tv") {
                    for ((pId, pair) in room.phones) {
                        pair.first.send(peerMsg("tv", "join"))
                        conn.send(peerMsg("phone", "join", pId, pair.second))
                    }
                } else {
                    val tv = room.tv
                    if (tv != null && tv.isOpen) {
                        tv.send(peerMsg("phone", "join", pid, name))
                        conn.send(peerMsg("tv", "join"))
                    }
                    micsChanged(roomName, room)
                }
            }

            override fun onText(conn: LocalHttpServer.WsConn, text: String) {
                val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (obj.opt("type") !in RELAY_TYPES) return
                synchronized(lock) {
                    val room = rooms[roomName] ?: return
                    if (role == "phone") {
                        obj.remove("to")
                        obj.put("from", pid)
                        room.tv?.send(obj.toString())
                    } else {
                        val to = obj.opt("to") as? String
                        obj.remove("to")
                        obj.remove("from")
                        if (to != null) room.phones[to]?.first?.send(obj.toString())
                    }
                }
            }

            override fun onClose(conn: LocalHttpServer.WsConn, code: Int, reason: String) = synchronized(lock) {
                val room = rooms[roomName] ?: return@synchronized
                if (role == "tv") {
                    if (room.tv === conn) {
                        room.tv = null
                        for ((_, pair) in room.phones) pair.first.send(peerMsg("tv", "leave"))
                    }
                } else if (room.phones[pid]?.first === conn) {
                    room.phones.remove(pid)
                    room.tv?.send(peerMsg("phone", "leave", pid))
                    micsChanged(roomName, room)
                }
                if (room.empty()) rooms.remove(roomName)
            }
        }
    }

    /** 在锁内回调，保证 presence 按上下线的先后更新（房间那边从不反过来调本类，不会死锁）。 */
    private fun micsChanged(roomName: String, room: SRoom) =
        onMicsChanged(roomName, room.phones.map { (id, p) -> id to p.second })

    companion object {
        const val MAX_PHONES = 4
        private val RELAY_TYPES = setOf("offer", "answer", "ice")

        private fun peerMsg(role: String, state: String, id: String? = null, name: String? = null): String {
            val o = JSONObject().put("type", "peer").put("role", role).put("state", state)
            if (id != null) o.put("id", id)
            if (name != null) o.put("name", name)
            return o.toString()
        }
    }
}
