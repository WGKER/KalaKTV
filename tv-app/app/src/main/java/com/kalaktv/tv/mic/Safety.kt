package com.kalaktv.tv.mic

import org.json.JSONObject
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 麦克风引擎的“不要把进程带崩”工具集（纯 Kotlin，可单测）。
 * 原则：原生库加载失败 → 麦克风不可用但应用照常；任何一个任务抛 Error 都不能杀掉线程；
 * 关闭之后 libwebrtc 的迟到回调往已关闭的执行器投递，不能抛出去。
 */

/** 麦克风是否可用。原生库（libwebrtc、自己的 AAudio 库）加载 / 初始化失败后置为不可用，之后的 offer 一律回 `unavailable`。 */
class MicAvailability(private val log: (String) -> Unit = {}) {
    @Volatile var reason: String? = null; private set
    val unavailable: Boolean get() = reason != null

    fun markUnavailable(why: String) {
        if (reason == null) { reason = why; log("麦克风不可用：$why") }
    }

    /** 执行 [block]，抛任何 Throwable（含 UnsatisfiedLinkError / ExceptionInInitializerError / NoClassDefFoundError）都标为不可用并返回 null。 */
    fun <T> guard(what: String, block: () -> T): T? = try { block() } catch (t: Throwable) { markUnavailable("$what 失败：$t"); null }

    /** 一次失败要不要算“库不可用”：Error 类（链接 / 初始化 / 内存）算，普通异常不算。 */
    fun noteFailure(what: String, t: Throwable): Boolean {
        if (t is Error) { markUnavailable("$what 失败：$t"); return true }
        return false
    }
}

/**
 * 包一层的单线程调度器：
 *  - 每个任务都 catch Throwable（记录后继续），一个坏任务不会让线程死掉；
 *  - 执行器已关闭时 [execute] / [schedule] 返回 false 而不是抛 RejectedExecutionException；
 *  - [execute] 有队列深度上限（回调来的、可以丢的任务），超出直接丢并计数；[executeCritical] 不受限（启停、关闭任务）。
 */
class SafeExec(
    private val inner: ScheduledExecutorService,
    val maxPending: Int = 256,
    private val log: (String) -> Unit = {},
) {
    private val pending = AtomicInteger()
    val droppedTasks = AtomicLong()
    @Volatile var closed = false; private set

    val pendingCount: Int get() = pending.get()

    private fun wrap(r: () -> Unit): Runnable = Runnable {
        try { r() } catch (t: Throwable) { log("mic-engine 任务出错：$t") } finally { pending.decrementAndGet() }
    }

    private fun submit(r: () -> Unit): Boolean {
        pending.incrementAndGet()
        return try { inner.execute(wrap(r)); true } catch (_: RejectedExecutionException) { pending.decrementAndGet(); false }
    }

    /** 可丢的任务（网络回调转进来的）。队列满了丢弃并计数。 */
    fun execute(r: () -> Unit): Boolean {
        if (closed) return false
        if (pending.get() >= maxPending) { droppedTasks.incrementAndGet(); return false }
        return submit(r)
    }

    /** 不能丢的任务（启动、停止、关闭）。 */
    fun executeCritical(r: () -> Unit): Boolean = submit(r)

    fun schedule(delay: Long, unit: TimeUnit, r: () -> Unit): Boolean {
        if (closed) return false
        pending.incrementAndGet()
        return try { inner.schedule(wrap(r), delay, unit); true } catch (_: RejectedExecutionException) { pending.decrementAndGet(); false }
    }

    /** 周期任务。不计入队列深度（它自己不堆积）；每次执行都 catch Throwable。 */
    fun scheduleAtFixedRate(initial: Long, period: Long, unit: TimeUnit, r: () -> Unit): ScheduledFuture<*>? = try {
        inner.scheduleAtFixedRate({ try { r() } catch (t: Throwable) { log("mic-engine 周期任务出错：$t") } }, initial, period, unit)
    } catch (_: RejectedExecutionException) { null }

    /** 先停止接收新任务，把已排队的（含 [last]）跑完，最后在执行器线程上 shutdown。 */
    fun shutdownAfter(last: () -> Unit) {
        closed = true
        try { inner.execute { try { last() } catch (t: Throwable) { log("关闭任务出错：$t") } finally { inner.shutdown() } } }
        catch (_: RejectedExecutionException) {}
    }
}

/** ctl 的每连接限流：单条长度上限 + 每秒条数上限，超出丢弃并计数。 */
class CtlGuard(private val maxChars: Int = CtlProtocol.MAX_CTL_CHARS, private val perSecond: Int = 20) {
    val dropped = AtomicLong()
    private var windowStartNs = Long.MIN_VALUE
    private var count = 0

    /** [len] 是文本字节 / 字符数（超长的在解码成字符串之前就拒掉）。线程：只被该连接的 ctl 回调线程调用。 */
    @Synchronized fun admit(len: Int, nowNs: Long): Boolean {
        if (len > maxChars) { dropped.incrementAndGet(); return false }
        if (windowStartNs == Long.MIN_VALUE || nowNs - windowStartNs >= 1_000_000_000L) { windowStartNs = nowNs; count = 0 }
        if (++count > perSecond) { dropped.incrementAndGet(); return false }
        return true
    }
}

/** 一个 DataChannel 的释放动作：先注销 observer 再 dispose（否则 observer 引用着 Peer，每次重连泄漏一份）。 */
interface ManagedChannel {
    fun unregister()
    fun dispose()
}

/** 一个 PeerConnection 上的通道集合。关闭之后才到的通道立即释放，不会漏。 */
class ChannelSet {
    private val list = ArrayList<ManagedChannel>(2)
    private var closed = false

    /** 加入；已关闭则立即释放并返回 false。 */
    @Synchronized fun add(c: ManagedChannel): Boolean {
        if (closed) { release(c); return false }
        list.add(c); return true
    }

    @Synchronized fun closeAll() {
        closed = true
        for (c in list) release(c)
        list.clear()
    }

    private fun release(c: ManagedChannel) {
        try { c.unregister() } catch (_: Throwable) {}
        try { c.dispose() } catch (_: Throwable) {}
    }
}

/** ctl 通道状态变化该怎么办：ctl 关闭 = 这支麦离开，关掉整个 PeerConnection 并释放槽位（pcm 还在也不要）。 */
object CtlLifecycle {
    enum class Event { NONE, OPENED, CLOSE_PEER }

    /** [state] 是 DataChannel.State 的名字（CONNECTING / OPEN / CLOSING / CLOSED）。 */
    fun onState(state: String, wasOpen: Boolean): Event = when (state) {
        "OPEN" -> if (wasOpen) Event.NONE else Event.OPENED
        "CLOSING", "CLOSED" -> Event.CLOSE_PEER
        else -> Event.NONE
    }
}

sealed class OfferOutcome<out P> {
    class Created<P>(val peer: P) : OfferOutcome<P>()
    /** 不建连接，回 `{"type":"answer","to":id,"error":<error>}`（full / unavailable）。 */
    class Rejected(val error: String) : OfferOutcome<Nothing>()
    /** 建失败了（非原生库问题）：槽位已释放，不回 answer。 */
    object Failed : OfferOutcome<Nothing>()
}

/** 处理一个 offer：槽位占用、失败释放、拒绝原因。 */
object OfferFlow {
    fun errorAnswer(id: String, error: String): JSONObject = JSONObject().put("type", "answer").put("to", id).put("error", error)

    /**
     * [create] 里创建 PeerConnection 等；它抛任何 Throwable 都会释放刚占的混音槽位（M0：槽位永不释放，4 次后第 5 部永远被拒）。
     */
    fun <P> open(
        mixer: MicMixer, availability: MicAvailability, id: String, nowNs: Long, manualMs: Int,
        create: () -> P?,
    ): OfferOutcome<P> {
        if (availability.unavailable) return OfferOutcome.Rejected("unavailable")
        if (!mixer.newSession(id, nowNs, keepWhenIdle = true, manualMs = manualMs)) return OfferOutcome.Rejected("full")
        return try {
            val p = create()
            if (p == null) { mixer.remove(id); OfferOutcome.Failed } else OfferOutcome.Created(p)
        } catch (t: Throwable) {
            mixer.remove(id)
            if (availability.noteFailure("建立连接", t)) OfferOutcome.Rejected("unavailable") else OfferOutcome.Failed
        }
    }
}

/** 输出线程的“运行令牌”：新线程开始时旧令牌作废，旧线程看到自己不是当前令牌就退出且不再碰输出流。 */
class LoopOwner {
    private val cur = AtomicReference<Any?>(null)
    fun begin(): Any { val t = Any(); cur.set(t); return t }
    fun invalidate() { cur.set(null) }
    fun isCurrent(t: Any): Boolean = cur.get() === t
}

object OutRate {
    /** 输出流实际采样率必须是 48000，否则按“这个后端不可用”处理（不能静默变调）。 */
    fun acceptable(actual: Int) = actual == MicMixer.OUTPUT_RATE
}

/** 状态变化检测：清零（停止 / 重启）也算一次变化，保证界面收到通知。 */
class StatusTracker {
    var status = MicStatusText.Status(); private set
    private var keys: List<Pair<String, String>> = emptyList()

    /** 返回有没有变化。[keys] = 每支在线麦的 (id, state)。 */
    fun update(s: MicStatusText.Status, k: List<Pair<String, String>>): Boolean {
        val changed = s != status || k != keys
        status = s; keys = k
        return changed
    }

    /** 清零；之前不是空的返回 true（要通知界面）。 */
    fun clear(): Boolean = update(MicStatusText.Status(), emptyList())
}
