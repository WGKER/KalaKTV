package com.kalaktv.tv.mic

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 每部手机一个 PeerConnection（电视是 answer 方），接收 `pcm` 与 `ctl` 两个 DataChannel（协议第 1 节）。
 * 没有音频轨，局域网直连，不配 STUN/TURN。
 *
 * 线程：所有信令处理、建立 / 关闭连接、通道挂接、stats 都在 [exec]（引擎的单线程）上串行；
 * libwebrtc 回调线程只做轻量工作：`pcm` 直接进 [MicChannel.onPcm]，其余一律转回 [exec]（含 `dc.state()` 之类对原生对象的访问）。
 * 所有回调入口先看 [released] / `peer.closed`；执行器已关闭时投递会被 [SafeExec] 吞掉。
 *
 * 原生库失败（PeerConnectionFactory 初始化、创建连接抛 Error）一律走 [availability]：之后的 offer 回 `unavailable`，
 * 应用其余功能照常。
 *
 * 关于音频设备模块：只用 DataChannel 时本不需要，但 libwebrtc 的 Java 工厂在没传模块时的行为未在真机验证
 * （原生那一头可能直接 CHECK 崩进程），所以沿用 M0 已验证的写法创建一个最小的 JavaAudioDeviceModule：
 * 不开硬件回声消除 / 降噪、不申请录音权限；没有音频轨就不会启动任何采集或播放，不占音频通路。
 */
class PeerHub(
    private val ctx: Context,
    private val mixer: MicMixer,
    private val prefs: BufferPrefs,
    private val exec: SafeExec,
    private val availability: MicAvailability,
    private val sendSignal: (JSONObject) -> Unit,
    /** 麦的集合或状态变了（在 exec 线程调用）。 */
    private val onChanged: () -> Unit,
    private val onVolume: (String, Int) -> Unit,
    private val withVolume: (String, JSONObject) -> JSONObject,
) {
    companion object {
        private const val TAG = "KalaMic"
        /** offer 之后这么久 ctl 还没打开就放弃这一路。 */
        const val CONNECT_TIMEOUT_MS = 20_000L
        /** 回完版本不匹配的 hello 之后等这么久再关连接，让那条消息先送出去。 */
        const val CLOSE_GRACE_MS = 300L
        @Volatile private var initialized = false
    }

    private class Peer(val id: String, val ch: MicChannel) {
        @Volatile var closed = false
        var pc: PeerConnection? = null
        var ctl: DataChannel? = null
        val channels = ChannelSet()
        var remoteSet = false
        val pendingIce = ArrayList<IceCandidate>()
    }

    private val peers = ConcurrentHashMap<String, Peer>()
    private val names = HashMap<String, String>()     // peer 通知里带的昵称（exec 线程访问）
    private var factory: PeerConnectionFactory? = null
    @Volatile private var released = false
    private val open = AtomicInteger()               // ctl 已打开的麦数（输出线程每轮读，不遍历集合）

    /** ctl 已打开的麦。 */
    fun channels(): List<MicChannel> = peers.values.filter { !it.closed }.map { it.ch }.sortedBy { it.id }
    fun readMeter(id: String): Int = peers[id]?.ch?.readMeter(System.nanoTime()) ?: 0

    /** 与 stats 一样在 exec 线程发送，同一可靠通道保证顺序。 */
    fun sendVolume(id: String) {
        val peer = peers[id] ?: return
        if (peer.ch.kind == "android") sendCtl(peer, withVolume(id, JSONObject().put("t", "volume")))
    }

    val openCount: Int get() = open.get()

    private fun ensureFactory(): PeerConnectionFactory? {
        factory?.let { return it }
        val f = availability.guard("初始化 libwebrtc") {
            if (!initialized) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions())
                initialized = true
            }
            val adm = JavaAudioDeviceModule.builder(ctx.applicationContext)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .createAudioDeviceModule()
            val fac = PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory()
            adm.release()                // 工厂已持有引用
            fac
        }
        factory = f
        return f
    }

    /** exec 线程：处理信令服务端转来的一条消息。 */
    fun handleSignal(m: JSONObject) {
        if (released) return
        try {
            when (m.optString("type")) {
                "peer" -> if (m.optString("role") == "phone") {
                    val id = m.optString("id", "")
                    if (id.isEmpty()) return
                    when (m.optString("state")) {
                        "join" -> { names[id] = CtlProtocol.cleanName(m.optString("name", "")); Log.i(TAG, "手机 ${MicMixer.shortId(id)} 上线（信令）") }
                        "leave" -> { Log.i(TAG, "手机 ${MicMixer.shortId(id)} 离开（信令）"); closePeer(id, true); names.remove(id); onChanged() }
                    }
                }
                "offer" -> onOffer(m.optString("from", ""), m)
                "ice" -> {
                    val p = peers[m.optString("from", "")] ?: return
                    val c = IceCandidate(m.optString("sdpMid"), m.optInt("sdpMLineIndex"), m.optString("candidate"))
                    if (p.remoteSet) p.pc?.addIceCandidate(c) else p.pendingIce.add(c)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "处理信令出错：$t")
            availability.noteFailure("处理信令", t)
        }
    }

    private fun onOffer(id: String, m: JSONObject) {
        if (id.isEmpty()) return
        val sdp = m.optString("sdp", "")
        if (sdp.isEmpty()) return
        closePeer(id, true)                                    // 同 id 的新 offer 顶掉旧连接，序号归零
        val outcome = OfferFlow.open(mixer, availability, id, System.nanoTime(), prefs.get(id)) { createPeer(id, sdp) }
        when (outcome) {
            is OfferOutcome.Rejected -> {
                Log.w(TAG, "手机 ${MicMixer.shortId(id)} 的 offer 被拒：${outcome.error}")
                sendSignal(OfferFlow.errorAnswer(id, outcome.error))
            }
            OfferOutcome.Failed -> Log.w(TAG, "手机 ${MicMixer.shortId(id)} 的 offer 处理失败")
            is OfferOutcome.Created -> {}
        }
    }

    /** 建 PeerConnection 并开始握手；成功返回 Peer（已登记），失败抛出或返回 null（由 [OfferFlow] 释放槽位）。 */
    private fun createPeer(id: String, sdp: String): Peer? {
        val ch = MicChannel(id, mixer, prefs, names[id] ?: "")
        val peer = Peer(id, ch)
        val cfg = PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) { if (!peer.closed && !released) Log.i(TAG, "${MicMixer.shortId(id)} ice $s") }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                if (peer.closed || released) return
                Log.i(TAG, "${MicMixer.shortId(id)} pc $s")
                // FAILED / CLOSED 是终态（手机可能在电视信令断开期间离开，收不到 leave）：把这一路清掉
                if (s == PeerConnection.PeerConnectionState.FAILED || s == PeerConnection.PeerConnectionState.CLOSED) {
                    exec.execute { if (peers[id] === peer) { closePeer(id, true); onChanged() } }
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidate(c: IceCandidate) {
                if (peer.closed || released) return
                sendSignal(JSONObject().put("type", "ice").put("to", id).put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex))
            }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: org.webrtc.MediaStream) {}
            override fun onRemoveStream(s: org.webrtc.MediaStream) {}
            // 通道挂接转到 exec 上做：与 closePeer 串行，close 之后才到的通道会被立即释放
            override fun onDataChannel(dc: DataChannel) {
                if (released || !exec.executeCritical { attachChannel(peer, dc) }) disposeNow(dc)
            }
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, s: Array<out org.webrtc.MediaStream>) {}
            override fun onTrack(t: RtpTransceiver) {}
        }
        val f = ensureFactory() ?: throw UnsatisfiedLinkError("libwebrtc 不可用")
        val p = f.createPeerConnection(cfg, observer) ?: return null
        peer.pc = p
        peers[id] = peer
        Log.i(TAG, "手机 ${MicMixer.shortId(id)} offer：新建连接，档位 ${prefs.peek(id)} ms")
        p.setRemoteDescription(object : Sdp() {
            override fun onSetSuccess() {
                exec.execute {
                    if (peer.closed) return@execute
                    peer.remoteSet = true
                    peer.pendingIce.forEach { p.addIceCandidate(it) }
                    peer.pendingIce.clear()
                    p.createAnswer(object : Sdp() {
                        override fun onCreateSuccess(d: SessionDescription) {
                            exec.execute {
                                if (peer.closed) return@execute
                                p.setLocalDescription(Sdp(), d)
                                sendSignal(JSONObject().put("type", "answer").put("to", id).put("sdp", d.description))
                            }
                        }
                    }, MediaConstraints())
                }
            }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
        exec.schedule(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS) {
            if (peers[id] === peer && !peer.ch.ctlOpen) {
                Log.w(TAG, "手机 ${MicMixer.shortId(id)} ${CONNECT_TIMEOUT_MS / 1000} s 内 ctl 没有打开，放弃这一路")
                closePeer(id, true); onChanged()
            }
        }
        return peer
    }

    private fun disposeNow(dc: DataChannel) {
        try { dc.unregisterObserver() } catch (_: Throwable) {}
        try { dc.dispose() } catch (_: Throwable) {}
    }

    private fun managed(dc: DataChannel) = object : ManagedChannel {
        override fun unregister() { dc.unregisterObserver() }
        override fun dispose() { dc.close(); dc.dispose() }
    }

    /** exec 线程。 */
    private fun attachChannel(peer: Peer, dc: DataChannel) {
        if (peer.closed || released) { disposeNow(dc); return }
        val label = dc.label()
        Log.i(TAG, "${MicMixer.shortId(peer.id)} datachannel $label")
        when (label) {
            "pcm" -> {
                if (!peer.channels.add(managed(dc))) return
                dc.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(p: Long) {}
                    override fun onStateChange() {}
                    // 已关闭的旧连接迟到的包不再送进混音器
                    override fun onMessage(b: DataChannel.Buffer) { if (b.binary && !peer.closed && !released) peer.ch.onPcm(b.data, System.nanoTime()) }
                })
            }
            "ctl" -> {
                if (!peer.channels.add(managed(dc))) return
                peer.ctl = dc
                dc.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(p: Long) {}
                    // 不在 libwebrtc 线程上读 dc.state()：转到 exec 上再读
                    override fun onStateChange() { if (!peer.closed && !released) exec.execute { ctlStateChanged(peer) } }
                    override fun onMessage(b: DataChannel.Buffer) {
                        if (b.binary || peer.closed || released) return
                        // 先按字节数限流 / 限长，通过了才解码成字符串
                        val len = b.data.remaining()
                        if (!peer.ch.ctlGuard.admit(len, System.nanoTime())) return
                        val bytes = ByteArray(len).also { b.data.get(it) }
                        val text = String(bytes, Charsets.UTF_8)
                        exec.execute { if (!peer.closed) runCtl(peer, text) }
                    }
                })
                ctlStateChanged(peer)          // 通道到手时可能已经是 OPEN
            }
            else -> { Log.i(TAG, "忽略未知通道 $label"); disposeNow(dc) }
        }
    }

    /** exec 线程。 */
    private fun ctlStateChanged(peer: Peer) {
        if (peer.closed) return
        val dc = peer.ctl ?: return
        when (CtlLifecycle.onState(dc.state().name, peer.ch.ctlOpen)) {
            CtlLifecycle.Event.OPENED -> {
                peer.ch.ctlOpen = true
                open.incrementAndGet()
                Log.i(TAG, "手机 ${MicMixer.shortId(peer.id)} ctl 打开")
                onChanged()
            }
            // ctl 关闭 = 这支麦离开：关掉整个连接，释放混音槽位（pcm 还在到也不再混）
            CtlLifecycle.Event.CLOSE_PEER -> {
                Log.i(TAG, "手机 ${MicMixer.shortId(peer.id)} ctl 关闭，关闭整个连接")
                if (peers[peer.id] === peer) { closePeer(peer.id, true); onChanged() }
            }
            CtlLifecycle.Event.NONE -> {}
        }
    }

    private fun runCtl(peer: Peer, text: String) {
        val before = Triple(peer.ch.muted, peer.ch.interrupted, peer.ch.name)
        val kind = peer.ch.kind
        for (a in peer.ch.handleCtl(text)) when (a) {
            is CtlAction.Send -> sendCtl(peer, a.json)
            is CtlAction.SetVolume -> onVolume(peer.id, a.percent)
            CtlAction.CloseAfterSend -> {
                Log.w(TAG, "手机 ${MicMixer.shortId(peer.id)} 协议版本不匹配，关闭连接")
                exec.schedule(CLOSE_GRACE_MS, TimeUnit.MILLISECONDS) { if (peers[peer.id] === peer) { closePeer(peer.id, true); onChanged() } }
            }
        }
        if (kind != peer.ch.kind || before != Triple(peer.ch.muted, peer.ch.interrupted, peer.ch.name)) onChanged()
    }

    private fun sendCtl(peer: Peer, json: JSONObject) {
        val dc = peer.ctl ?: return
        if (peer.closed || dc.state() != DataChannel.State.OPEN) return
        try { dc.send(DataChannel.Buffer(ByteBuffer.wrap(json.toString().toByteArray(Charsets.UTF_8)), false)) } catch (e: Throwable) { Log.w(TAG, "发 ctl 失败：$e") }
    }

    /** 每秒给每支 ctl 已打开的麦发一条 stats，返回这一秒的快照（给界面）。exec 线程。 */
    fun tickStats(out: String, reopens: Int): List<Pair<MicChannel, MicStats>> {
        val openPeers = peers.values.filter { !it.closed && it.ch.ctlOpen }.sortedBy { it.id }
        val now = System.nanoTime()
        return openPeers.map { p ->
            val st = p.ch.stats(now, out, reopens, openPeers.size)
            val json = st.toJson()
            sendCtl(p, if (p.ch.kind == "android") withVolume(p.id, json) else json)
            p.ch to st
        }
    }

    /** exec 线程。[removeSource] = 同时从混音里摘掉。关闭顺序：标记 → 注销 observer → 关通道 → 关 PeerConnection。 */
    fun closePeer(id: String, removeSource: Boolean) {
        val p = peers.remove(id) ?: run { if (removeSource) mixer.remove(id); return }
        p.closed = true
        if (p.ch.ctlOpen) { p.ch.ctlOpen = false; open.decrementAndGet() }
        p.channels.closeAll()                                  // 每个通道：unregisterObserver → close → dispose
        try { p.pc?.dispose() } catch (_: Throwable) {}
        p.pc = null; p.ctl = null
        if (removeSource) mixer.remove(id)
        Log.i(TAG, "手机 ${MicMixer.shortId(id)} 连接已关闭")
    }

    fun closeAll() {
        for (id in peers.keys.toList()) closePeer(id, true)
        names.clear()
    }

    /** exec 线程：停止接收回调并关掉一切。之后的信令、回调都被忽略。 */
    fun release() {
        released = true
        closeAll()
        try { factory?.dispose() } catch (_: Throwable) {}
        factory = null
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) { Log.w(TAG, "sdp 创建失败：$e") }
        override fun onSetFailure(e: String?) { Log.w(TAG, "sdp 设置失败：$e") }
    }
}
