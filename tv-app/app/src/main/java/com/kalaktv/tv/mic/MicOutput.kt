package com.kalaktv.tv.mic

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

/**
 * 麦克风输出：播放线程里 混音 → 音量 → 混响 → 限幅 → AAudio（MMAP 低延迟）写出，输出恒为 48000 Hz。
 *
 * 流的开关由 [OutputGate] 决定（第一支麦连上时打开，最后一支离开 30 s 后关闭）；后端选择由 [BackendPolicy] 决定。
 * 在 M0 的基础上补了“已知未修”的退回路径：
 *  - 退回 AudioTrack 时清空各路积压（[MicMixer.resetAll]）；
 *  - AudioTrack 写入失败不空转：按一个 chunk 的时长睡眠，连续失败或 DEAD_OBJECT 就重建，建不出来每秒重试一次；
 *  - 退回后隔一段时间（30 s 起，失败翻倍，封顶 5 min）重新尝试 AAudio，不再永久退回。
 *
 * 线程与重启：每次 [start] 起一个新的 [Runner]（自带全部可变状态：开关门、后端策略、看门狗、流句柄），
 * [stop] 只是让它的令牌作废、立刻返回（不阻塞调用线程）；旧线程在下一轮循环看到令牌不是自己的就退出，
 * 退出前只关自己持有的流句柄。新线程开始前先等旧线程退出（在新线程里等，最多 1 s），所以不会有两个线程同时写。
 * 循环里每一轮都 catch Throwable，不会因为一个异常让线程死掉或空转。
 *
 * 第一次上真机看日志：logcat 标签 `KalaMicOut`（本类）与 `aaudio_out`（C 层），见 [MicEngine] 的说明。
 */
class MicOutput(
    private val ctx: Context,
    private val mixer: MicMixer,
    private val micCount: () -> Int,
) {
    companion object {
        private const val TAG = "KalaMicOut"
        const val OUT_RATE = MicMixer.OUTPUT_RATE
        /** AAudio 阻塞写的单次超时。 */
        const val WRITE_TIMEOUT_MS = 200
        /** 看门狗重开 AAudio 流的累计次数（应用启动以来，协议 3.2 `reopens`）。 */
        private val reopensTotal = AtomicInteger()
        val reopens: Int get() = reopensTotal.get()
    }

    private val owner = LoopOwner()
    @Volatile private var lastThread: Thread? = null

    /** 当前对外报告的 `out` 取值。 */
    @Volatile var outName: String = OutNames.NONE; private set
    /** 最近一次的 AAudio 统计（见 [AAudioOut.nativeStats]），诊断用。 */
    @Volatile var aaStats: DoubleArray? = null; private set

    fun start() {
        val token = owner.begin()
        val prev = lastThread
        val t = Thread({ Runner(token, prev).run() }, "mic-out")
        lastThread = t
        t.start()
    }

    /** 立刻返回；线程自己看到令牌作废后退出并关流。 */
    fun stop() {
        owner.invalidate()
        outName = OutNames.NONE
        aaStats = null
    }

    private inner class Runner(private val token: Any, private val prev: Thread?) {
        private val gate = OutputGate()
        private var feedback: FeedbackSuppression? = null
        private val policy = BackendPolicy()
        private val watchdog = WriteWatchdog()
        private var backend = OutBackend.NONE
        private var track: AudioTrack? = null
        private var handle = 0L
        private var vendorLowLat = false
        private var chunk = ShortArray(0)
        private var stereo = ShortArray(0)
        private var trackFails = 0
        private var lastLog = 0L
        private var lastStat = 0L

        private fun current() = owner.isCurrent(token)
        private fun nowMs() = SystemClock.elapsedRealtime()
        private fun sleepQuiet(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) {} }
        private fun publish(name: String) { if (current()) outName = name }

        private fun nativeBurst(): Int =
            (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                .getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull()?.takeIf { it > 0 } ?: 256

        /** TCL/MTK 固件的厂商低延迟开关（M0：MMAP 通道的配套参数）；别的电视上无效果。 */
        private fun setVendorLowLat(on: Boolean) {
            if (vendorLowLat == on) return
            vendorLowLat = on
            try {
                (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).setParameters("AudioOutputLowLatency=" + if (on) "enable" else "disable")
            } catch (e: Throwable) { Log.w(TAG, "设置厂商低延迟参数失败：$e") }
        }

        private fun aaDiag(): String {
            val st = AAudioOut.nativeGetState(handle)
            val stText = if (st < 0) "无流" else AAudioOut.nativeStateText(st)
            return "state=$stText($st) xrun=${AAudioOut.nativeXRunCount(handle)}"
        }

        private fun closeTrack() {
            track?.let { try { it.stop() } catch (_: Throwable) {}; try { it.release() } catch (_: Throwable) {} }
            track = null
        }

        private fun closeAAudio() {
            if (handle != 0L) { try { AAudioOut.nativeClose(handle) } catch (_: Throwable) {}; handle = 0L }
            if (current()) aaStats = null
        }

        private fun closeAll(why: String) {
            if (backend != OutBackend.NONE) Log.i(TAG, "关闭输出流（$why）")
            closeTrack(); closeAAudio()
            backend = OutBackend.NONE
            publish(OutNames.NONE)
            setVendorLowLat(false)
        }

        /** 打开 AAudio；成功返回 true。实际采样率不是 48000 当作这个后端不可用（不能静默变调）。 */
        private fun openAAudio(): Boolean {
            if (!AAudioOut.loaded) return false
            val h = AAudioOut.nativeOpen(OUT_RATE, 2)
            // 句柄是指针：64 位安卓的堆指针带标记位（最高字节非 0），当成有符号数是负的，不能用 h <= 0 判失败。
            // AAudio 错误码是 -900 附近的小负数，只有落在这个范围（或 0）才是失败。
            if (AAudioOut.isError(h)) {
                Log.w(TAG, "AAudio 打开失败 (${h.toInt()} ${AAudioOut.nativeErrText(h.toInt())})")
                return false
            }
            val rate = AAudioOut.nativeStats(h)[2].toInt()
            if (!OutRate.acceptable(rate)) {
                Log.w(TAG, "AAudio 实际采样率 $rate ≠ $OUT_RATE，这个后端不可用")
                AAudioOut.nativeClose(h)
                return false
            }
            handle = h
            chunk = ShortArray(maxOf(1, AAudioOut.nativeFramesPerBurst(h)))
            stereo = ShortArray(chunk.size * 2)
            return true
        }

        private fun openTrack(): Boolean {
            return try {
                val burst = nativeBurst()
                val minBytes = AudioTrack.getMinBufferSize(OUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val b = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(OUT_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(minBytes, burst * 4 * 2))
                if (Build.VERSION.SDK_INT >= 26) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                val t = b.build()
                if (!OutRate.acceptable(t.sampleRate)) {
                    Log.w(TAG, "AudioTrack 实际采样率 ${t.sampleRate} ≠ $OUT_RATE，这个后端不可用")
                    t.release()
                    return false
                }
                t.bufferSizeInFrames = burst * 2
                t.play()
                track = t
                chunk = ShortArray(burst)
                true
            } catch (e: Throwable) {
                Log.w(TAG, "AudioTrack 建立失败：$e")
                track = null
                false
            }
        }

        fun run() {
            try {
                prev?.let { if (it.isAlive) it.join(1000) }        // 等旧线程把它的流关干净再开
                feedback = FeedbackSuppression()
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                while (current()) {
                    try { iterate() } catch (t: Throwable) {
                        // 任何异常都不让线程死，也不空转
                        Log.w(TAG, "输出循环出错：$t")
                        try { closeAll("出错重建") } catch (_: Throwable) {}
                        sleepQuiet(200)
                    }
                }
            } finally {
                feedback?.close()
                try { closeAll("线程退出") } catch (_: Throwable) {}
            }
        }

        private fun iterate() {
            val now = nowMs()
            if (!gate.update(micCount(), now)) {
                if (backend != OutBackend.NONE) closeAll("最后一支麦离开已超过 ${OutputGate.CLOSE_DELAY_MS / 1000} s")
                sleepQuiet(100)      // 没有麦时只是等第一支接入，不必每秒醒 50 次
                return
            }
            // 选后端：AAudio 的退避期结束就（重新）尝试
            val wantAA = AAudioOut.loaded && policy.wantAAudio(now)
            if (backend == OutBackend.NONE || (backend == OutBackend.TRACK && wantAA)) {
                val wasTrack = backend == OutBackend.TRACK
                if (backend == OutBackend.NONE) setVendorLowLat(true)
                if (wasTrack) closeTrack()
                if (wantAA && openAAudio()) {
                    backend = OutBackend.AAUDIO
                    watchdog.reset()             // 全新打开才清历史；看门狗自己的“关流重开”不清，否则 3 次/10 s 的退回永远数不满
                    policy.onAAudioStarted(now)
                    if (wasTrack) mixer.resetAll()
                    val st = AAudioOut.nativeStats(handle)
                    if (current()) aaStats = st
                    publish(OutNames.of(backend, st[0].toInt()))
                    Log.i(TAG, "AAudio 已打开：$outName burst=${chunk.size} frames sharing=${if (st[1] == 0.0) "EXCLUSIVE" else "SHARED"} rate=${st[2].toInt()}")
                } else {
                    if (wantAA) policy.onAAudioFailed(now)    // 刚才的尝试失败了
                    if (!openTrack()) { backend = OutBackend.NONE; publish(OutNames.NONE); sleepQuiet(1000); return }
                    backend = OutBackend.TRACK
                    publish(OutNames.TRACK)
                    trackFails = 0
                    Log.w(TAG, "使用 AudioTrack（延迟大）" + if (AAudioOut.loaded) "，${policy.retryDelayMs / 1000} s 后再试 AAudio" else "（AAudio 库不可用）")
                }
            }
            val need = chunk.size
            mixer.mix(chunk, need, System.nanoTime(), feedback)
            if (backend == OutBackend.AAUDIO) writeAAudio(now, need) else if (backend == OutBackend.TRACK) writeTrack(need)
        }

        private fun writeAAudio(now: Long, need: Int) {
            for (i in 0 until need) { val v = chunk[i]; stereo[2 * i] = v; stereo[2 * i + 1] = v }
            val t0 = System.nanoTime()
            val w = AAudioOut.nativeWrite(handle, stereo, need, WRITE_TIMEOUT_MS)
            when {
                w > 0 -> { watchdog.onWriteOk(); policy.onAAudioRunning(now) }
                w == 0 -> {
                    val nowNs = System.nanoTime()
                    when (watchdog.onTimeout(nowNs / 1_000_000L, (nowNs - t0) / 1_000_000L)) {
                        WriteWatchdog.Action.NONE -> {}
                        WriteWatchdog.Action.REOPEN -> {
                            reopensTotal.incrementAndGet()
                            Log.w(TAG, "AAudio 写入连续超时 ≥${WriteWatchdog.STALL_LIMIT_MS} ms，关流重开（累计 ${reopensTotal.get()} 次）：" + aaDiag())
                            closeAAudio()
                            if (openAAudio()) {
                                mixer.resetAll()         // 卡住期间各路积压全部丢掉，从当前数据接着放
                                val st = AAudioOut.nativeStats(handle); if (current()) aaStats = st
                                publish(OutNames.of(OutBackend.AAUDIO, st[0].toInt()))
                                Log.i(TAG, "AAudio 已重开：$outName burst=${chunk.size} frames，已清空各路缓冲")
                            } else fallbackToTrack("AAudio 重开失败", now)
                        }
                        WriteWatchdog.Action.FALLBACK -> fallbackToTrack("AAudio ${WriteWatchdog.REOPEN_WINDOW_MS / 1000} s 内重开 ${WriteWatchdog.MAX_REOPENS} 次仍卡住：" + aaDiag(), now)
                    }
                }
                else -> fallbackToTrack("AAudio 写入出错 ($w ${AAudioOut.nativeErrText(w)})", now)
            }
            if (backend == OutBackend.AAUDIO && now - lastStat > 300) {
                lastStat = now
                val st = AAudioOut.nativeStats(handle); if (current()) aaStats = st
                publish(OutNames.of(OutBackend.AAUDIO, st[0].toInt()))
                if (now - lastLog > 10_000) {
                    lastLog = now
                    Log.i(TAG, "AAudio 运行中：$outName xrun=${st[7].toInt()} 已写未播=${"%.1f".format(st[8])} ms burst=${st[4].toInt()} ${aaDiag()}")
                }
            }
        }

        private fun writeTrack(need: Int) {
            val w = track?.write(chunk, 0, need) ?: -1
            if (w > 0) { trackFails = 0; return }
            // 写入失败（DEAD_OBJECT 等）：绝不空转。睡一个 chunk 的时长，连续失败就重建
            trackFails++
            sleepQuiet(maxOf(1L, need * 1000L / OUT_RATE))
            if (w == AudioTrack.ERROR_DEAD_OBJECT || trackFails >= 5) {
                Log.w(TAG, "AudioTrack 写入失败 ($w)，重建")
                closeTrack()
                if (!openTrack()) { backend = OutBackend.NONE; publish(OutNames.NONE); sleepQuiet(1000) } else mixer.resetAll()
                trackFails = 0
            }
        }

        /** AAudio 不行了：关掉、清各路积压、转 AudioTrack，并让策略安排之后的重试。 */
        private fun fallbackToTrack(why: String, nowMs: Long) {
            Log.w(TAG, "$why，退回 AudioTrack")
            closeAAudio()
            mixer.resetAll()
            policy.onAAudioFailed(nowMs)
            backend = OutBackend.NONE      // 下一轮按策略选后端：退避期内走 AudioTrack
            publish(OutNames.NONE)
        }
    }
}
