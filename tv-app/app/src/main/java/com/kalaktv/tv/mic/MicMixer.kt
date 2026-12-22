package com.kalaktv.tv.mic

import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * 多部手机（多路麦克风）混成一路。纯 Kotlin，不依赖 Android API，可在 JVM 上用模拟时钟测试。
 *
 * 每路来源（按手机 id）各有一个独立的 [JitterBuffer]：各自的序号、预缓冲、欠载、漂移补偿、自动目标互不影响。
 * 播放线程每个 chunk 调一次 [mix]：每一路各 read 一块（预缓冲/欠载的那路是静音），32 位整数累加后过 [Limiter] 转 16 位。
 *
 * 生命周期：
 *  - 某 id 的包第一次到达时自动建一路（[newSession] 也会建，并清掉旧状态）；
 *  - [remove]（手机离开）立刻移除并把 id 标记为已关闭，之后迟到的包被丢弃，直到 [newSession] 重新打开；
 *    “已关闭”集合有上限 [MAX_CLOSED]，满了丢最老的（M0 的 closed_set_growth 缺陷：不同 id 进出越多越涨）；
 *  - 某一路超过 [idleTimeoutNs] 没有任何包（含被拒的包）时在下一次 [mix] 里移除（不标记关闭，再来包就是新会话）；
 *  - 例外：[newSession] 时带 keepWhenIdle=true 的路（M3 里每支连着 ctl 的麦）不移除，只是“停放”：
 *    不参与混音，统计计数保留；下一个包到来时先清缓冲再接着收（协议 3.2：混音器 5 秒无包摘掉这一路，但这支麦仍在、统计不清零）。
 *
 * 缓冲目标按手机 id（协议 5）：[newSession] 传入该 id 的档位，[setManualTarget] 随时改；没传时用 [targetLookup]。
 *
 * 混音之后依次经过 [chain]（麦克风音量 → 混响）和 [Limiter]。chain 默认直通，此时输出与 M0 逐样本一致。
 *
 * 采样率：输出固定 [OUTPUT_RATE]。某一路不是这个采样率时本版不做重采样，整路拒收（不混入），
 * [SourceStats.rejectedRate] 记下它的采样率，并通过 [onEvent] 报一次"手机 X 采样率 N 不支持"。
 *
 * 线程：网络线程调 [onPacket]，播放线程调 [mix]，界面线程读 [snapshot]；来源表由一把锁保护，
 * 各路 JitterBuffer 自带锁，[mix] 在锁外读各路，所以一路的网络包不会被别的路的读取阻塞太久。
 */
class MicMixer(
    /** 某一路超过这么久没有任何包就移除。 */
    val idleTimeoutNs: Long = IDLE_TIMEOUT_NS,
    /** 事件回调（新来源、移除、采样率不支持等），由调用方接到日志/诊断屏。 */
    @Volatile var onEvent: (String) -> Unit = {},
) {
    companion object {
        const val OUTPUT_RATE = 48000
        const val MAX_LEVEL = 150   // 单麦相对音量，100% 保持原始电平
        private const val RAMP_FRAMES = OUTPUT_RATE / 200 // 5 ms
        const val MAX_SOURCES = 4               // 与信令服务端的手机位上限一致；多出来的直接拒收
        const val MAX_CLOSED = 64               // “已离开”id 集合的上限
        const val IDLE_TIMEOUT_NS = 5_000_000_000L
        /** 诊断屏/日志里显示的 id 前缀长度。 */
        const val SHORT_ID = 4
        fun shortId(id: String) = if (id.length <= SHORT_ID) id else id.substring(0, SHORT_ID)
    }

    private class Source(val id: String, val createdNs: Long, val keepWhenIdle: Boolean, val slot: Int) {
        @Volatile var filterSession = Any()
        fun reset() { jb.reset(); filterSession = Any() }
        val jb = JitterBuffer()
        @Volatile var level = 100
        // 仅播放线程推进斜坡，首次读包直接用保存值，静音重连时不会漏出开头。
        var gain = Float.NaN
        @Volatile var lastPacketNs = createdNs
        @Volatile var rejectedRate = 0
        val rejectedPackets = java.util.concurrent.atomic.AtomicLong()
    }

    /** 某一路的统计快照（界面/测试用）。 */
    data class SourceStats(
        val id: String,
        /** ≠0：该路采样率不是 48000，被整路拒收。 */
        val rejectedRate: Int,
        val rejectedPackets: Long,
        val packets: Long, val lost: Long, val late: Long, val duplicates: Long,
        val underruns: Int, val trimmed: Int, val restartDrops: Int,
        val effectiveTargetMs: Double, val isAuto: Boolean, val targetRaised: Boolean,
        val smoothedMs: Double, val bufferedMs: Double, val ratioPpm: Double, val jitterMs: Double,
    ) {
        val shortId: String get() = shortId(id)
    }

    private val lock = Any()
    private val sources = LinkedHashMap<String, Source>()
    /** [sources] 的数组快照（结构一变就在锁内重建），播放线程每块遍历它，不再每次新建迭代器 / 列表。 */
    @Volatile private var snap: Array<Source> = emptyArray()
    private val expiredIds = arrayOfNulls<String>(MAX_SOURCES)

    private fun publishSnap() { snap = sources.values.toTypedArray() }
    /** 已明确离开的 id：迟到的 DataChannel 包不再把它建回来，直到 [newSession]。 */
    private val closed = LinkedHashSet<String>()
    private val limiter = Limiter()
    /** 麦克风音量与混响（混音之后、限幅之前）。 */
    val chain = MicChain()
    private var acc = IntArray(0)
    private var tmp = ShortArray(0)

    /** 手机 id 超出 [MAX_SOURCES] 而被丢弃的包数。 */
    val overflowPackets = java.util.concurrent.atomic.AtomicLong()

    /** 没有按 id 指定档位时，新来源用的手动缓冲目标 ms（0 = 自动）。只影响之后新建的来源。 */
    @Volatile var defaultTargetMs: Int = 0
    /** 查某个 id 的档位（新来源由包自动建出来时用）；默认返回 [defaultTargetMs]。 */
    @Volatile var targetLookup: (String) -> Int = { defaultTargetMs }

    /** 建立新来源时加载，播放线程不访问偏好存储。 */
    var levelLookup: (String) -> Int = { 100 }

    fun setLevel(id: String, percent: Int): Boolean = synchronized(lock) {
        if (percent !in 0..MAX_LEVEL) return false
        val source = sources[id] ?: return false
        source.level = percent
        true
    }

    /** 改某个 id 的手动缓冲目标 ms（0 = 自动）；该 id 不在混音里时什么都不做。 */
    fun setManualTarget(id: String, ms: Int) {
        synchronized(lock) { sources[id]?.jb?.manualTargetMs = ms }
    }

    val sourceCount: Int get() = synchronized(lock) { sources.size }

    /**
     * 某 id 开始新会话（新 offer）：清掉旧缓冲与统计，重新预缓冲。
     * [manualMs] = 这个 id 的缓冲档位（null 用 [targetLookup]）；[keepWhenIdle] 见类说明。
     * 返回 false = 已满 [MAX_SOURCES] 路，没建。
     */
    fun newSession(id: String, nowNs: Long, keepWhenIdle: Boolean = false, manualMs: Int? = null): Boolean {
        synchronized(lock) {
            closed.remove(id)
            val had = sources.remove(id) != null
            if (!had && sources.size >= MAX_SOURCES) { onEvent("手机 ${shortId(id)}：已有 $MAX_SOURCES 路，不再混入"); publishSnap(); return false }
            sources[id] = newSource(id, nowNs, keepWhenIdle, manualMs)
            publishSnap()
            return true
        }
    }

    /** 输出流重开后调用：清空所有路的积压缓冲（来源与统计计数保留），各路重新预缓冲、从当前数据接着放。 */
    fun resetAll() {
        synchronized(lock) { for (s in sources.values) s.reset() }
    }

    /** 清掉某一路的缓冲、序号与抖动窗口（计数保留）。静音 / 采集被打断恢复时用：中间停发的那段不该被当成网络延迟。 */
    fun resetSource(id: String) {
        val s = synchronized(lock) { sources[id] } ?: return
        s.reset()
    }

    /** 全部移除（不标记已关闭）。引擎停止时用。 */
    fun clear() {
        synchronized(lock) { sources.clear(); closed.clear(); publishSnap() }
    }

    /** 某一路的统计快照；没有这一路返回 null。 */
    fun statsOf(id: String): SourceStats? = snapshot().firstOrNull { it.id == id }

    /** 手机离开：移除那一路并拒收它之后迟到的包。 */
    fun remove(id: String) {
        val removed = synchronized(lock) {
            closed.remove(id); closed.add(id)          // 重新放到队尾：淘汰时先丢最久以前离开的
            while (closed.size > MAX_CLOSED) closed.remove(closed.first())
            (sources.remove(id) != null).also { publishSnap() }
        }
        if (removed) onEvent("手机 ${shortId(id)} 离开，移除该路")
    }

    private fun newSource(id: String, nowNs: Long, keepWhenIdle: Boolean = false, manualMs: Int? = null): Source {
        // 分配固定槽位，其他麦离开时正在唱的麦不丢失滤波状态。
        val slot = (0 until MAX_SOURCES).first { index -> sources.values.none { it.slot == index } }
        val s = Source(id, nowNs, keepWhenIdle, slot)
        s.level = levelLookup(id).coerceIn(0, MAX_LEVEL)
        s.jb.manualTargetMs = manualMs ?: targetLookup(id)
        return s
    }

    /**
     * 网络线程：收到手机 id 的一个包。返回 false = 被丢弃（已关闭/超上限/采样率不支持/JitterBuffer 判为迟到重复）。
     */
    fun onPacket(id: String, seq: Long, sr: Int, samples: ShortArray, n: Int, nowNs: Long): Boolean {
        var created = false
        val src: Source = synchronized(lock) {
            if (id in closed) return false
            sources[id] ?: run {
                if (sources.size >= MAX_SOURCES) { overflowPackets.incrementAndGet(); return false }
                created = true
                newSource(id, nowNs).also { sources[id] = it; publishSnap() }
            }
        }
        if (created) onEvent("手机 ${shortId(id)} 加入混音")
        // 停放中的来源（超过 idleTimeout 没包）恢复：缓冲里是陈旧数据，清掉重新预缓冲；计数保留
        if (src.keepWhenIdle && nowNs - src.lastPacketNs > idleTimeoutNs) {
            src.reset()
            onEvent("手机 ${shortId(id)} 恢复来包，重新预缓冲")
        }
        src.lastPacketNs = nowNs
        if (sr != OUTPUT_RATE) {
            src.rejectedPackets.incrementAndGet()
            if (src.rejectedRate != sr) {
                src.rejectedRate = sr
                onEvent("手机 ${shortId(id)} 采样率 $sr 不支持（只收 $OUTPUT_RATE），该路不混入")
            }
            return false
        }
        if (src.rejectedRate != 0) {
            src.rejectedRate = 0
            onEvent("手机 ${shortId(id)} 采样率恢复为 $OUTPUT_RATE，开始混入")
        }
        return src.jb.onPacket(seq, sr, samples, n, nowNs)
    }

    /**
     * 播放线程：混出 need 帧到 out（out.size ≥ need），nowNs 只用于超时移除。
     * 返回本次有真实数据的路数（0 时 out 是静音）。
     */
    fun mix(out: ShortArray, need: Int, nowNs: Long, feedback: FeedbackSuppression? = null): Int {
        if (need <= 0) return 0
        if (acc.size < need) { acc = IntArray(need); tmp = ShortArray(need) }
        java.util.Arrays.fill(acc, 0, need, 0)
        var contributing = 0
        var nExpired = 0
        val arr = snap
        for (s in arr) {
            if (nowNs - s.lastPacketNs > idleTimeoutNs) {
                if (!s.keepWhenIdle && nExpired < expiredIds.size) expiredIds[nExpired++] = s.id    // keepWhenIdle：停放，不参与混音
                continue
            }
            if (s.rejectedRate != 0) continue
            if (s.jb.read(tmp, need) > 0) {
                contributing++
                // 静音也消费缓冲，恢复时不重放旧声音。先按路调整，再统一混响与限幅。
                val target = s.level / 100f
                // 收音表已在收包处采样。只处理该路，保留用户音量、静音和伴奏。
                feedback?.process(s.slot, if (target == 0f) null else s.filterSession, tmp, need)
                val from = if (s.gain.isNaN()) target else s.gain
                val ramp = if (from == target) 0 else minOf(need, RAMP_FRAMES)
                for (i in 0 until ramp) {
                    val g = from + (target - from) * (i + 1) / ramp
                    acc[i] += (tmp[i] * g).roundToInt()
                }
                s.gain = target
                when (target) {
                    0f -> Unit
                    1f -> for (i in ramp until need) acc[i] += tmp[i].toInt()
                    else -> for (i in ramp until need) acc[i] += (tmp[i] * target).roundToInt()
                }
            }
            // read 返回 0 时 tmp 是静音，不累加即可
        }
        if (nExpired > 0) {                       // 罕见：摘掉超时的来源
            synchronized(lock) {
                for (k in 0 until nExpired) {
                    val id = expiredIds[k]!!
                    val cur = sources[id]
                    if (cur != null && nowNs - cur.lastPacketNs > idleTimeoutNs) sources.remove(id)
                }
                publishSnap()
            }
            for (k in 0 until nExpired) { onEvent("手机 ${shortId(expiredIds[k]!!)} 超过 ${idleTimeoutNs / 1_000_000_000L}s 没有包，移除该路"); expiredIds[k] = null }
        }
        chain.process(acc, need)
        limiter.process(acc, out, need)
        return contributing
    }

    /** 各路统计快照，按加入顺序。 */
    fun snapshot(): List<SourceStats> {
        val list = synchronized(lock) { sources.values.toList() }
        return list.map { s ->
            val jb = s.jb
            SourceStats(
                s.id, s.rejectedRate, s.rejectedPackets.get(),
                jb.packets.get(), jb.lost.get(), jb.late.get(), jb.duplicates.get(),
                jb.underruns.get(), jb.trimmed.get(), jb.restartDrops.get(),
                jb.effectiveTargetMs, jb.isAuto, jb.manualRaised,
                jb.smoothedMs, jb.bufferedMs, jb.ratioPpm, jb.jitterMs,
            )
        }
    }

    /** 当前限幅增益（1.0 = 未压缩），诊断用。 */
    val limiterGain: Double get() = limiter.gain
    /** 限幅器起作用（增益 < 1）的 chunk 计数。 */
    val limiterActiveChunks: Long get() = limiter.activeChunks

    /** 测试用：取某一路的 JitterBuffer。 */
    internal fun jitterBufferOf(id: String): JitterBuffer? = synchronized(lock) { sources[id]?.jb }

    /**
     * 峰值限幅器（瞬时起控、指数释放的增益限幅），把 32 位累加和压进 16 位。
     *
     * 静态特性：|x| 不超过 16 位范围时增益恒为 1（恒等，不加任何着色）；超过时增益 = 满幅 / |x|，即输出恰好贴住满幅。
     * 动态：增益一旦压下，以 [RELEASE_MS] 的时间常数指数回升到 1（接近 1 时直接归 1，保证之后严格恒等）。
     * 所以不是逐样本削顶：一次过载后的若干周期整体按同一增益缩小，波形形状保留，只有过载起始的那半个周期被削平。
     * 没有前视（前视要加延迟，本项目延迟优先）。
     * 只有一路且无额外增益时累加和在 16 位范围内，增益恒为 1，输出与直接 read 逐样本一致。
     */
    class Limiter(rate: Int = OUTPUT_RATE) {
        companion object {
            const val RELEASE_MS = 80.0
            private const val POS_MAX = 32767.0
            private const val NEG_MAX = 32768.0
            private const val SNAP = 1e-6       // 1 − g < 这个值就归 1：32767 × 1e-6 ≪ 0.5，不影响取整
        }
        private val relCoef = 1.0 - exp(-1.0 / (RELEASE_MS * 1e-3 * rate))
        @Volatile var gain = 1.0; private set
        @Volatile var activeChunks = 0L; private set

        fun process(acc: IntArray, out: ShortArray, n: Int) {
            var g = gain
            var active = false
            for (i in 0 until n) {
                if (g < 1.0) { g += (1.0 - g) * relCoef; if (1.0 - g < SNAP) g = 1.0 }
                val x = acc[i]
                val lim = if (x > 32767) POS_MAX / x else if (x < -32768) NEG_MAX / -x else 1.0
                if (lim < g) g = lim
                if (g == 1.0) out[i] = x.toShort()  // 恒等路径：x 已在 16 位范围内
                else {
                    active = true
                    val v = (x * g).roundToInt()
                    out[i] = (if (v > 32767) 32767 else if (v < -32768) -32768 else v).toShort()
                }
            }
            gain = g
            if (active) activeChunks++
        }
    }
}
