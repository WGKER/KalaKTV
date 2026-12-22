package com.kalaktv.tv.mic

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** 界面层看到的一支在线麦（ctl 已打开）。 */
data class MicInfo(
    val id: String,
    val name: String,
    /** android / web / unknown。 */
    val kind: String,
    val stats: MicStats,
)

/**
 * 电视端麦克风引擎（M3 协议第 1–5 节电视一端的非界面部分）：
 * 信令客户端 → 每部手机一个 PeerConnection（[PeerHub]）→ 按 id 的抖动缓冲 → [MicMixer]（音量、混响、限幅）→ [MicOutput]。
 *
 * 生命周期：[start] / [stop] 都在主线程调用；[stop] 关掉所有麦克风连接和输出流（被另一台电视顶替、房间通道停止时）。
 * 状态读取（[status] / [mics]）任意线程可读；变化通过 [onChange] 在主线程通知。
 *
 * 第一次上真机看什么（logcat 过滤 `KalaMic|KalaMicOut|KalaMicSig|aaudio_out`）：
 *  1. 进没进 MMAP：打开输出时 C 层打 `aaudio_out: opened: ... mmap=1`，Kotlin 层打 `KalaMicOut: AAudio 已打开：aaudio_mmap ...`；
 *     `mmap=0` / `aaudio_legacy` 就是没进（`mmap=-1` = 系统太旧取不到，按 legacy 报）。手机上的 stats.out 同值。
 *  2. 输出流有没有被 ExoPlayer 停住：开着麦，让 ExoPlayer 起播、换歌、暂停恢复各做几次，盯 `KalaMicOut`：
 *     没被停住 = 每 10 s 一条 `AAudio 运行中：... xrun=… 已写未播=… ms`，且没有 `写入连续超时`；
 *     被停住 = `AAudio 写入连续超时 ≥600 ms，关流重开（累计 N 次）：state=…`，N 同时出现在 stats.reopens。
 *     重开后接着 `AAudio 已重开`；3 次/10 s 仍卡住会 `退回 AudioTrack`（此时 stats.out = track，之后 30 s 起退避重试 AAudio）。
 *  3. 输出流开关：`关闭输出流（最后一支麦离开已超过 30 s）` / 第一支麦 ctl 打开后出现 `AAudio 已打开`。
 *  4. 连接：`KalaMic: 手机 xxxx offer / ctl 打开 / pc CONNECTED`；`KalaMicSig` 是信令的关闭码与重连。
 */
class MicEngine(
    private val ctx: Context,
    private val http: OkHttpClient,
    private val store: SharedPreferences,
) {
    companion object { private const val TAG = "KalaMic" }

    private val main = Handler(Looper.getMainLooper())
    /** 原生库（libwebrtc 等）加载失败后为不可用：之后的 offer 回 `unavailable`，应用其余功能照常。 */
    val availability = MicAvailability { Log.w(TAG, it) }
    private val exec = SafeExec(Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mic-engine").also { it.isDaemon = true } }) { Log.w(TAG, it) }
    val prefs = BufferPrefs(PrefsStore(store))
    private val mixer = MicMixer().also {
        it.targetLookup = prefs::peek
        it.levelLookup = ::effectiveLevel
    }
    private val hub = PeerHub(ctx, mixer, prefs, exec, availability,
        { m -> main.post { signal.send(m) } }, { publish() },
        { id, percent -> setLevel(id, percent) }, ::withVolume)
    private val output = MicOutput(ctx, mixer) { hub.openCount }
    private val signal: SignalClient = SignalClient(http, object : SignalClient.Listener {
        override fun onMessage(msg: JSONObject) { exec.execute { hub.handleSignal(msg) } }
        override fun onOpen() { Log.i(TAG, "信令已连接") }
        override fun onRetry(reason: String, inMs: Long) { Log.i(TAG, "信令断开（$reason），${inMs} ms 后重连") }
        override fun onStopped(code: Int, replaced: Boolean) {
            Log.w(TAG, "信令不再重连（code=$code${if (replaced) "，被另一台电视顶替" else ""}），关闭所有麦克风连接")
            shutdownLocal()
        }
    })

    /** 引擎在不在运行（已 [start] 且没有 [stop] / 被顶替）。 */
    @Volatile var running = false; private set
    /** 信令被另一台电视顶替（4000）而停止：要用户在这台“重新连接”才恢复。 */
    @Volatile var replaced = false; private set

    @Volatile private var snapshot: List<MicInfo> = emptyList()
    private val tracker = StatusTracker()
    val status: MicStatusText.Status get() = tracker.status
    /** 引擎是否因原生库问题不可用（有值 = 原因）。 */
    val unavailableReason: String? get() = availability.reason
    /** 麦的数量或有无声音变了，在主线程回调。 */
    @Volatile var onChange: (() -> Unit)? = null

    private var tick: ScheduledFuture<*>? = null
    private var lastSignalUrl: String? = null
    private var micVolume = 80
    private var reverb = ReverbLevel.MID

    init { applySettings(micVolume, reverb.key) }

    // ---- 生命周期（主线程） ----

    /** 启动：连信令、开 1 Hz 的 stats 与状态刷新。已在运行时先停再启（地址可能变了）。 */
    fun start(signalUrl: String) {
        if (running) stopInternal(notify = false)
        lastSignalUrl = signalUrl
        running = true; replaced = false
        exec.executeCritical { output.start() }
        tick = exec.scheduleAtFixedRate(1, 1, TimeUnit.SECONDS) { onTick() }
        signal.start(signalUrl)
        Log.i(TAG, "麦克风引擎启动：$signalUrl")
    }

    /** 关掉所有麦克风连接和输出流。 */
    fun stop() { stopInternal(notify = true) }

    /** 用户在这台“重新连接”：从被顶替 / 停止状态恢复。 */
    fun restart() { lastSignalUrl?.let { start(it) } }

    /** 引擎没在跑（比如被顶替后）时让它回来；已在跑什么都不做。 */
    fun ensureStarted(signalUrl: String) { if (!running && !replaced) start(signalUrl) }

    private fun stopInternal(notify: Boolean) {
        val was = running
        running = false
        signal.stop()
        tick?.cancel(false); tick = null
        exec.executeCritical {
            hub.closeAll()
            mixer.clear()
            output.stop()          // 立刻返回；输出线程自己退出并关流，门状态随线程一起丢弃
            snapshot = emptyList()
            // 任何把状态清零的路径（停止、被顶替、restart / restartWith）都要通知界面，否则底栏停在旧的“麦克风 N”
            val changed = tracker.clear()
            if (changed || (notify && was)) main.post { onChange?.invoke() }
        }
        if (was) Log.i(TAG, "麦克风引擎停止")
    }

    private fun shutdownLocal() {
        replaced = true
        stopInternal(notify = true)
    }

    /** 关闭顺序：标记关闭 → 停信令 → 注销 observer、关 DataChannel、关 PeerConnection → 最后才 shutdown 执行器。 */
    fun release() {
        stopInternal(notify = false)
        exec.shutdownAfter { hub.release() }
    }

    // ---- 设置（房间设置 mic_volume / reverb，任意线程） ----

    fun applySettings(micVolume: Int, reverb: String) {
        this.micVolume = micVolume
        mixer.chain.setVolume(micVolume)
        ReverbLevel.parse(reverb)?.let { this.reverb = it; mixer.chain.setReverb(it) }
    }

    // ---- 界面层接口 ----

    /** 在线的麦（ctl 已打开）及它们最近一秒的状态，按 id 排序。 */
    fun mics(): List<MicInfo> = snapshot

    /** 单麦音量和电视端静音互相独立，手机端自己的静音仍由手机控制。 */
    fun levelOf(id: String) = store.getInt("mic_level_$id", 100).coerceIn(0, MicMixer.MAX_LEVEL)
    fun isMuted(id: String) = store.getBoolean("mic_mute_$id", false)
    private fun effectiveLevel(id: String) = if (isMuted(id)) 0 else levelOf(id)

    fun readMeter(id: String): Int = hub.readMeter(id)

    @Synchronized private fun withVolume(id: String, message: JSONObject): JSONObject =
        message.put("volume_pct", levelOf(id)).put("tv_muted", isMuted(id))

    // 手机只能改增益。电视端静音优先，远端调节不解除静音。
    @Synchronized fun setLevel(id: String, percent: Int, muted: Boolean? = null): Boolean {
        if (percent !in 0..MicMixer.MAX_LEVEL || snapshot.none { it.id == id }) return false
        val silent = muted ?: isMuted(id)
        store.edit().putInt("mic_level_$id", percent).putBoolean("mic_mute_$id", silent).apply()
        val applied = mixer.setLevel(id, if (silent) 0 else percent)
        exec.execute { hub.sendVolume(id) }
        if (muted == null) main.post { onChange?.invoke() }
        return applied
    }

    /** 给某支在线麦设缓冲档位（0 或 20–120 步进 10）；成功后下一条 stats 里就是新值。id 不合法或档位不合法返回 false。 */
    fun setBufferMs(id: String, ms: Int): Boolean {
        val ch = hub.channels().firstOrNull { it.id == id }
        if (ch != null) return ch.setBufferMs(ms).also { if (it) exec.execute { publish() } }
        return prefs.set(id, ms)               // 不在线也能改，下次连上时套用
    }

    /** 某个 id 保存的档位（0 = 自动），在线与否都可查。 */
    fun bufferMsOf(id: String): Int = prefs.peek(id)

    // ---- 内部：每秒一次 ----

    private fun onTick() {
        publish(sendStats = true)
    }

    private val peakLog = MicPeakLog()

    /** exec 线程：刷新界面快照；[sendStats] 时同时给每支麦发一条 stats（每秒一条）。 */
    private fun publish(sendStats: Boolean = false) {
        val out = output.outName
        val reopens = MicOutput.reopens
        val list: List<MicInfo> = if (sendStats) {
            val l = hub.tickStats(out, reopens).map { (ch, st) -> MicInfo(ch.id, ch.name, ch.kind, st) }
            peakLog.tick(l.associate { it.id to it.stats.level }, mixer.chain.currentGain)?.let { Log.i(TAG, it) }
            l
        } else {
            // 非每秒的刷新（ctl 开关、静音等）：沿用上一秒的数字，只替换状态与在线集合
            val now = System.nanoTime()
            val old = snapshot.associateBy { it.id }
            hub.channels().filter { it.ctlOpen }.map { ch ->
                val base = old[ch.id]?.stats ?: ch.stats(now, out, reopens, 0).copy(level = 0.0)
                MicInfo(ch.id, ch.name, ch.kind, base.copy(state = ch.state(now), bufferMs = ch.bufferMs, out = out, reopens = reopens))
            }
        }
        val st = MicStatusText.Status(list.size, list.count { it.stats.state == MicStates.LIVE })
        val changed = tracker.update(st, list.map { it.id to it.stats.state })
        // 首次上线时可能还没有 hello。名字或设备类型补齐后也要刷新已打开的分麦面板。
        val identityChanged = list.indices.any { i ->
            val previous = snapshot.getOrNull(i)
            previous?.kind != list[i].kind || previous.name != list[i].name
        }
        snapshot = list
        if (changed || identityChanged) main.post { onChange?.invoke() }
    }
}
