package com.kalaktv.tv.mic

import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 抖动缓冲 + 时钟漂移补偿。纯 Kotlin，不依赖 Android API，可在 JVM 上用模拟时钟测试。
 *
 * 线程模型：网络线程调 [onPacket]，播放线程调 [read]，其余读取属性；内部用一把锁串行化。
 * 时间：[onPacket] 传入单调时钟 nowNs（只用来测到达抖动）；控制器的时间全部取自"已读样本数"
 * （播放时钟），所以 [read] 不需要时间参数。
 *
 * 机制：
 *  1. 环形缓冲（1 秒容量）+ 小数读指针。
 *  2. 漂移补偿：每次 [read] 按比率 r≈1 从环里线性插值取样。缓冲量先过一阶低通（[TAU_SEC]），
 *     误差 = 平滑缓冲量 − 目标，**纯比例**控制 r（[KP_PPM_PER_MS]），限幅 ±[MAX_PPM] ppm。
 *     不用积分：积分只换来约 1~2 ms 的稳态精度，却会在卡顿/目标突变后饱和，把平衡点压到欠载门槛以下，
 *     形成"欠载 → 预缓冲 → 再欠载"的极限环。纯比例的代价是固定漂移下有稳态偏差 = 漂移/KP
 *     （300 ppm → 1.2 ms，1000 ppm → 4 ms），由目标下限里的安全余量吸收。
 *  3. 安全网：平滑缓冲量 > 目标 + [TRIM_MARGIN_MS] 时一次性丢掉最旧样本到目标，计 trimmed。
 *     欠载后重新起播的那一刻若缓冲量高于起播门槛（= max(目标, 一个 chunk)），直接丢到门槛，计 [restartDrops]。
 *  4. 目标下限 = chunk + 包时长 + [SAFETY_MS]（[targetFloorMs]）。低于它物理上必然持续欠载，
 *     自动、手动都受它约束；手动值低于下限时按下限执行，[manualRaised] 为 true。
 *  5. 自动目标 = max(下限, 到达抖动 P99 + chunk + 包时长) + 欠载加垫，限幅到 [AUTO_MAX_MS]。
 *     - 抖动 P99 取近 [JITTER_WINDOW_MS] 窗口；目标上升限速 [AUTO_UP_MS_PER_SEC]，下降分快/慢两档（见 [updateAutoTarget]）。
 *     - 欠载加垫：稳定播放中发生欠载 = 模型低估了真实抖动，加垫 +[BUMP_STEP_MS]（上限 [BUMP_MAX_MS]），
 *       之后以 [BUMP_DECAY_MS_PER_SEC] 缓慢回落。仅自动模式生效。
 */
class JitterBuffer {
    companion object {
        const val SESSION_RESET_GAP = 50
        const val MAX_FILL_PACKETS = 20          // 丢包补静音的最大包数
        const val RING_SECONDS = 1

        // —— 漂移控制器（纯比例）——
        const val TAU_SEC = 1.5                  // 缓冲量低通时间常数
        const val KP_PPM_PER_MS = 250.0          // 每 1 ms 误差 → 250 ppm；闭环时间常数 1000/KP = 4 s，配合低通阻尼比 ≈0.8
        const val MAX_PPM = 5000.0               // 限幅 ±0.5%（≈8.6 音分，听不出）
        const val TRIM_MARGIN_MS = 100.0         // 安全网：平滑缓冲量超过 目标+100 ms 才修剪

        // —— 目标下限 ——
        /** 下限里的安全余量：覆盖纯比例在 −1000 ppm 漂移下的稳态偏差（4 ms）+ 插值多读的 1 个样本与低通残余纹波（≈1 ms）。 */
        const val SAFETY_MS = 5.0

        // —— 自动目标 ——
        const val AUTO_MAX_MS = 80.0
        const val AUTO_INITIAL_MS = 20.0
        const val JITTER_WINDOW_MS = 6_000L      // 6 s：单次卡顿最多在窗口里停 6 s；128 帧包时仍有 2250 个样本，P99 稳定
        const val JITTER_PERCENTILE = 0.99
        const val JITTER_RECALC_MS = 500L
        const val JITTER_MIN_SAMPLES = 50
        const val AUTO_UP_MS_PER_SEC = 10.0      // 目标上升速度
        const val AUTO_DOWN_MS_PER_SEC = 10.0    // 快降：卡顿样本移出窗口后 6 s 内从 80 降回 20
        const val AUTO_DOWN_FAST_ABOVE_MS = 3.0  // 高出原始值超过这么多才快降
        const val AUTO_DOWN_SLOW_MS_PER_SEC = 0.3 // 慢降：吸收 P99 读数的统计起伏
        // —— 欠载自适应 ——
        const val BUMP_STEP_MS = 10.0            // 每次稳定播放中的欠载加垫一档
        const val BUMP_MAX_MS = 40.0
        const val BUMP_DECAY_MS_PER_SEC = 0.7    // 一档约 14 s 回落完（满 40 ms 约 57 s）
        const val BUMP_MIN_INTERVAL_SEC = 1.0    // 同一次事件里的连续欠载只加一档
        private const val JITTER_RING = 16384
    }

    private val lock = Any()

    /** 手动目标 ms；0 = 自动。 */
    @Volatile var manualTargetMs = 0

    @Volatile var rate = 0
        private set

    // —— 环形缓冲 ——
    private var ring = ShortArray(0)
    private var rd = 0
    private var count = 0
    private var frac = 0.0
    private var prebuffering = true
    private var everPlayed = false
    private var expectedSeq = -1L
    private var sessionFirstSeq = 0L
    /** bit k = 序号 (expectedSeq − 1 − k) 已收到。用于区分迟到包与重复包。 */
    private var recvMask = 0L

    // —— 控制器状态 ——
    private var smoothedFrames = 0.0
    private var autoTarget = AUTO_INITIAL_MS
    private var baseTarget = AUTO_INITIAL_MS     // 限速后的、不含加垫的自动目标
    private var autoBase = AUTO_INITIAL_MS       // 不含加垫的自动目标原始值
    private var bumpMs = 0.0
    private var playedSec = 0.0                  // 播放时钟（已读帧/采样率）
    private var lastBumpSec = -1e9

    // —— 到达抖动估计 ——
    private val jT = LongArray(JITTER_RING)
    private val jD = DoubleArray(JITTER_RING)
    private var jHead = 0
    private var jN = 0
    private var baseNs = 0L
    private var baseSeq = 0L
    private var baseValid = false
    private var pktFrames = 0
    private var lastJitterCalcNs = 0L
    private var jitterValid = false
    private var jitterMsInternal = 0.0

    // —— 计数（线程安全，对外只读）——
    val packets = java.util.concurrent.atomic.AtomicLong()
    /** 从未收到的序号数（迟到补到的会减回去）。 */
    val lost = java.util.concurrent.atomic.AtomicLong()
    /** 曾被记为丢失、在其位置已补静音之后才到达而被丢弃的包。 */
    val late = java.util.concurrent.atomic.AtomicLong()
    /** 已收到过的序号再次到达（网络重复），直接丢弃，不影响 lost/late。 */
    val duplicates = java.util.concurrent.atomic.AtomicLong()
    val underruns = java.util.concurrent.atomic.AtomicInteger()
    val trimmed = java.util.concurrent.atomic.AtomicInteger()
    /** 欠载后重新起播那一刻缓冲量高于目标、直接丢掉超出部分的次数（与 [trimmed] 分开计）。 */
    val restartDrops = java.util.concurrent.atomic.AtomicInteger()
    /** 上述丢弃累计丢掉的帧数。 */
    val restartDroppedFrames = java.util.concurrent.atomic.AtomicLong()

    // —— 供界面读取的快照 ——
    @Volatile var effectiveTargetMs = AUTO_INITIAL_MS; private set
    /** 当前目标下限（chunk + 包时长 + 安全余量）；还没读过/收过包时为 0。 */
    @Volatile var targetFloorMs = 0.0; private set
    /** 手动目标低于下限、已被抬高到 [effectiveTargetMs]。 */
    @Volatile var manualRaised = false; private set
    /** 欠载自适应当前加垫 ms（仅自动模式）。 */
    @Volatile var underrunBumpMs = 0.0; private set
    @Volatile var smoothedMs = 0.0; private set
    @Volatile var ratioPpm = 0.0; private set
    @Volatile var jitterMs = -1.0; private set   // <0 = 还没测出
    @Volatile var levelMs = 0.0; private set      // 最近一次读取前的瞬时缓冲量
    @Volatile var chunkFrames = 0; private set
    val isAuto: Boolean get() = manualTargetMs <= 0

    /** 当前瞬时缓冲量 ms（实时算）。 */
    val bufferedMs: Double
        get() = synchronized(lock) { if (rate > 0) max(0.0, count - frac) * 1000.0 / rate else 0.0 } // count=0 时 frac 是插值位置，不是负缓冲

    /** 新会话：清缓冲、序号、控制器与抖动窗口。计数保留。 */
    fun reset() = synchronized(lock) { resetLocked() }

    private var epoch = 0
    /** 只由网络线程读写（锁内写、锁外读，同一线程）。 */
    private var pendingJitterN = 0
    private var pendingJitterEpoch = 0
    private val jScratch = DoubleArray(JITTER_RING)

    private fun resetLocked() {
        epoch++
        rd = 0; count = 0; frac = 0.0
        prebuffering = true
        everPlayed = false
        expectedSeq = -1
        recvMask = 0L
        smoothedFrames = 0.0
        ratioPpm = 0.0
        bumpMs = 0.0; underrunBumpMs = 0.0
        jHead = 0; jN = 0; baseValid = false; jitterValid = false; jitterMs = -1.0
        pktFrames = 0
    }

    /**
     * 收到一个包（n 个单声道样本）。网络线程调用。
     * 返回 false 表示该包被丢弃（采样率非法/迟到/重复）。
     */
    fun onPacket(seq: Long, sr: Int, samples: ShortArray, n: Int, nowNs: Long): Boolean {
        val ok = onPacketLocked(seq, sr, samples, n, nowNs)
        // 抖动统计的排序放在锁外：锁内只把窗口拷进预分配数组，音频线程的 read() 不会等排序
        val m = pendingJitterN
        if (m > 0) { pendingJitterN = 0; publishJitter(m, pendingJitterEpoch) }
        return ok
    }

    private fun onPacketLocked(seq: Long, sr: Int, samples: ShortArray, n: Int, nowNs: Long): Boolean = synchronized(lock) {
        if (sr <= 0 || sr > 192000 || n <= 0) return false
        if (rate != sr) {
            resetLocked()
            rate = sr
            ring = ShortArray(sr * RING_SECONDS)
        }
        packets.incrementAndGet()
        if (expectedSeq >= 0) {
            val diff = seq - expectedSeq
            if (diff < -SESSION_RESET_GAP) { // 序号大幅回退：新会话
                resetLocked()
            } else if (diff < 0) {
                // k ∈ [0, SESSION_RESET_GAP) < 64，一定落在 recvMask 里
                val k = (-diff - 1).toInt()
                val bit = 1L shl k
                if (seq < sessionFirstSeq || (recvMask and bit) != 0L) {
                    duplicates.incrementAndGet()      // 重复到达（或早于本会话起点）：不动 lost/late
                } else {
                    recvMask = recvMask or bit         // 乱序迟到：之前计入 lost 并补了静音，更正后丢弃
                    late.incrementAndGet()
                    if (lost.get() > 0) lost.decrementAndGet()
                }
                return false
            } else if (diff > 0) {
                lost.addAndGet(diff)
                if (diff <= MAX_FILL_PACKETS) push(null, (diff * n).toInt()) // 补静音保持时间轴
            }
        }
        if (expectedSeq < 0) { sessionFirstSeq = seq; recvMask = 0L }
        val shift = if (expectedSeq < 0) 1L else seq - expectedSeq + 1
        recvMask = (if (shift >= 64) 0L else recvMask shl shift.toInt()) or 1L
        expectedSeq = seq + 1
        recordArrival(seq, n, nowNs)
        push(samples, n)
        true
    }

    private fun push(s: ShortArray?, n: Int) {
        if (n > ring.size) return
        if (count + n > ring.size) { // 容量保护：丢最旧
            val drop = count + n - ring.size
            rd = (rd + drop) % ring.size; count -= drop
        }
        var w = (rd + count) % ring.size
        if (s == null) { for (i in 0 until n) { ring[w] = 0; if (++w == ring.size) w = 0 } }
        else for (i in 0 until n) { ring[w] = s[i]; if (++w == ring.size) w = 0 }
        count += n
    }

    // ---------------------------------------------------------------- 到达抖动

    /**
     * 单向延迟的相对变化 D = (到达时刻 − 起点) − (seq − 起点seq) × 包时长；
     * 窗口内 D − min(D) 就是"为了不欠载需要多垫的深度"，取其 P99 作为抖动。
     * 比"相邻到达间隔偏差"更能处理卡顿后的突发到达（间隔法会把突发当作 0 抖动）。
     * 已知局限：两端时钟漂移 300 ppm 会让 D 在 6 s 窗口内线性偏移约 1.8 ms，抖动读数会偏大这么多。
     */
    private fun recordArrival(seq: Long, n: Int, nowNs: Long) {
        if (!baseValid || n != pktFrames) { // 首包或包长变化：重新建基准
            jHead = 0; jN = 0; jitterValid = false
            baseNs = nowNs; baseSeq = seq; baseValid = true; pktFrames = n
            lastJitterCalcNs = nowNs
        }
        val pktMs = n * 1000.0 / rate
        val d = (nowNs - baseNs) / 1e6 - (seq - baseSeq) * pktMs
        jT[jHead] = nowNs; jD[jHead] = d
        jHead = (jHead + 1) % JITTER_RING
        if (jN < JITTER_RING) jN++
        if (nowNs - lastJitterCalcNs >= JITTER_RECALC_MS * 1_000_000L) {
            lastJitterCalcNs = nowNs
            recalcJitter(nowNs)
        }
    }

    /** 锁内：把窗口里的 D 拷进预分配的 [jScratch]（已减去最小值），排序留给 [publishJitter]。 */
    private fun recalcJitter(nowNs: Long) {
        val cutoff = nowNs - JITTER_WINDOW_MS * 1_000_000L
        var m = 0
        var minD = Double.MAX_VALUE
        for (k in 0 until jN) {
            val idx = (jHead - 1 - k + JITTER_RING) % JITTER_RING
            if (jT[idx] < cutoff) break  // 环按时间顺序写入，更老的都不在窗口内
            val d = jD[idx]
            jScratch[m++] = d
            if (d < minD) minD = d
        }
        if (m < JITTER_MIN_SAMPLES) return
        for (i in 0 until m) jScratch[i] -= minD
        pendingJitterN = m
        pendingJitterEpoch = epoch
    }

    /** 锁外：排序取 P99，再短暂持锁发布（期间若发生过 reset 就作废）。jScratch 只被网络线程使用。 */
    private fun publishJitter(m: Int, ep: Int) {
        java.util.Arrays.sort(jScratch, 0, m)
        val pos = min(m - 1, floor(JITTER_PERCENTILE * (m - 1) + 0.5).toInt())
        val v = jScratch[pos]
        synchronized(lock) {
            if (ep != epoch) return
            jitterMsInternal = v
            jitterValid = true
            jitterMs = v
        }
    }

    // ---------------------------------------------------------------- 读取

    /**
     * 播放线程：取 need 帧到 out（必须 ≥ need）。返回真实数据帧数（need 或 0；0 时 out 已填静音）。
     * 每次调用对应输出设备走过 need 帧，因此控制器按 need/rate 秒推进。
     */
    fun read(out: ShortArray, need: Int): Int = synchronized(lock) {
        val sr = rate
        if (sr <= 0 || ring.isEmpty() || need <= 0) { java.util.Arrays.fill(out, 0, need, 0); return 0 }
        chunkFrames = need
        val dt = need.toDouble() / sr
        playedSec += dt
        val chunkMs = need * 1000.0 / sr
        val pktMs = if (pktFrames > 0) pktFrames * 1000.0 / sr else 0.0
        val floorMs = chunkMs + pktMs + SAFETY_MS
        targetFloorMs = floorMs

        // 目标（manualTargetMs 只读一次：另一线程中途改成 0 不会让本次目标变成 0）
        val manual = manualTargetMs
        updateAutoTarget(manual, chunkMs, pktMs, floorMs, dt)
        val tgtMs = if (manual > 0) max(manual.toDouble(), floorMs) else autoTarget
        manualRaised = manual > 0 && manual < floorMs
        effectiveTargetMs = tgtMs
        val tgtFrames = tgtMs * sr / 1000.0

        var level = count - frac
        levelMs = level * 1000.0 / sr

        if (prebuffering) {
            val startFrames = max(tgtFrames, need * (1.0 + MAX_PPM * 1e-6) + 2.0)
            if (level >= startFrames) {
                prebuffering = false
                // 欠载后重新起播（everPlayed 只在 reset 时清零）：那一刻本来就断过音，
                // 高出起播门槛的部分（卡顿后突发到达的积压）直接丢掉，不必用 0.5% 的速率慢慢消化。
                if (everPlayed) {
                    val drop = floor(level - startFrames).toInt()
                    if (drop > 0) {
                        rd = (rd + drop) % ring.size; count -= drop
                        level = count - frac
                        restartDrops.incrementAndGet()
                        restartDroppedFrames.addAndGet(drop.toLong())
                    }
                }
                smoothedFrames = level
            }
        }
        var got = 0
        if (!prebuffering) {
            // 低通 + 安全网
            val alpha = 1.0 - exp(-dt / TAU_SEC)
            smoothedFrames += alpha * (level - smoothedFrames)
            if (smoothedFrames > tgtFrames + TRIM_MARGIN_MS * sr / 1000.0) {
                val drop = floor(level - tgtFrames).toInt()
                if (drop > 0) {
                    rd = (rd + drop) % ring.size; count -= drop
                    level = count - frac
                    trimmed.incrementAndGet()
                }
                smoothedFrames = level
            }
            // 纯比例控制（level 高 → 比率>1 → 多吃输入）
            val errMs = (smoothedFrames - tgtFrames) * 1000.0 / sr
            val ppm = (KP_PPM_PER_MS * errMs).coerceIn(-MAX_PPM, MAX_PPM)
            ratioPpm = ppm
            val ratio = 1.0 + ppm * 1e-6

            // 插值取样；最后一个输出点需要其后一个样本
            val lastIdx = floor(frac + (need - 1) * ratio).toInt() + 1
            if (lastIdx < count) {
                var pos = frac
                val size = ring.size
                for (i in 0 until need) {
                    val k = pos.toInt()
                    val f = pos - k
                    var i0 = rd + k; if (i0 >= size) i0 -= size
                    var i1 = i0 + 1; if (i1 >= size) i1 -= size
                    val a = ring[i0].toInt(); val b = ring[i1].toInt()
                    out[i] = (a + (b - a) * f).roundToInt().toShort()
                    pos += ratio
                }
                val whole = pos.toInt()
                frac = pos - whole
                rd = (rd + whole) % size
                count -= whole
                got = need
                everPlayed = true
            } else {
                prebuffering = true; underruns.incrementAndGet()
                // 欠载自适应：稳定播放中欠载 → 自动目标加垫一档（同一事件内只加一次）
                if (manual <= 0 && everPlayed && playedSec - lastBumpSec >= BUMP_MIN_INTERVAL_SEC) {
                    bumpMs = min(BUMP_MAX_MS, bumpMs + BUMP_STEP_MS)
                    lastBumpSec = playedSec
                }
            }
        }
        smoothedMs = smoothedFrames * 1000.0 / sr
        if (prebuffering) ratioPpm = 0.0
        if (got == 0) java.util.Arrays.fill(out, 0, need, 0)
        got
    }

    /**
     * 自动目标 = min(上限, 限速后的基础目标 + 欠载加垫)。
     * 基础目标的原始值 = max(下限, 抖动 P99 + chunk + 包时长)；上升 [AUTO_UP_MS_PER_SEC]；
     * 下降分两档：高出原始值 > [AUTO_DOWN_FAST_ABOVE_MS] 时快降 [AUTO_DOWN_MS_PER_SEC]（卡顿后尽快回来），
     * 否则慢降 [AUTO_DOWN_SLOW_MS_PER_SEC]（P99 读数本身有 ±2 ms 的统计起伏，不跟着来回抖）。
     * 手动模式下基础目标跟随当前生效值，切回自动时不跳；加垫清零（手动值是用户的选择）。
     */
    private fun updateAutoTarget(manual: Int, chunkMs: Double, pktMs: Double, floorMs: Double, dt: Double) {
        val cap = max(AUTO_MAX_MS, floorMs)
        if (manual > 0) {
            baseTarget = max(manual.toDouble(), floorMs).coerceAtMost(cap)
            autoTarget = baseTarget
            bumpMs = 0.0; underrunBumpMs = 0.0
            return
        }
        bumpMs = max(0.0, bumpMs - BUMP_DECAY_MS_PER_SEC * dt)
        underrunBumpMs = bumpMs
        if (jitterValid) autoBase = jitterMsInternal + chunkMs + pktMs // 抖动还没测出（起步/换包长）时沿用上一次的
        val raw = max(floorMs, autoBase).coerceAtMost(cap)
        baseTarget = when {
            raw > baseTarget -> min(raw, baseTarget + AUTO_UP_MS_PER_SEC * dt)
            baseTarget - raw > AUTO_DOWN_FAST_ABOVE_MS -> max(raw, baseTarget - AUTO_DOWN_MS_PER_SEC * dt)
            else -> max(raw, baseTarget - AUTO_DOWN_SLOW_MS_PER_SEC * dt)
        }
        if (baseTarget < floorMs) baseTarget = floorMs  // 下限变化（换包长/chunk）立即生效
        autoTarget = min(cap, baseTarget + bumpMs)
    }
}
