package com.kalaktv.tv.mic

import android.util.Log

/**
 * 原生 AAudio 输出（libaaudioout.so）的 JNI 封装。每条流由 [nativeOpen] 返回的句柄标识，没有全局流；
 * 一个句柄只由拥有它的那条线程使用并只关一次。
 *
 * 库加载失败（UnsatisfiedLinkError 等）不抛出：[loaded] 为 false，调用方改用 AudioTrack，应用其余功能照常。
 */
object AAudioOut {
    /** 原生库是否加载成功。 */
    @JvmField val loaded: Boolean = try {
        System.loadLibrary("aaudioout"); true
    } catch (t: Throwable) {
        Log.w("KalaMicOut", "libaaudioout 加载失败，输出只能用 AudioTrack：$t"); false
    }

    /** [nativeOpen] 的返回值是不是失败：0 或 AAudio 错误码（-1000..-1）。其余都是句柄（指针，可能为负）。 */
    fun isError(h: Long): Boolean = h in -1000L..0L

    /** 返回句柄（指针，64 位上可能是负数）；失败返回 AAudio 错误码（-900 附近）。用 [isError] 判断。 */
    external fun nativeOpen(sampleRate: Int, channels: Int): Long
    external fun nativeFramesPerBurst(h: Long): Int
    /** 阻塞写 interleaved int16；返回写入帧数（0=超时），负数=错误码。 */
    external fun nativeWrite(h: Long, buf: ShortArray, frames: Int, timeoutMs: Int): Int
    /** [isMMap(1/0/-1未知), sharing(0=EXCLUSIVE,1=SHARED), rate, channels, burst, bufSize, capacity, xrun(-1=n/a), inFlightMs(-1=n/a)] */
    external fun nativeStats(h: Long): DoubleArray
    /** 流状态（AAUDIO_STREAM_STATE_*），没有流 = -1；文字用 [nativeStateText]。 */
    external fun nativeGetState(h: Long): Int
    /** xrun 计数，没有流/取不到 = -1。 */
    external fun nativeXRunCount(h: Long): Int
    external fun nativeStateText(state: Int): String
    external fun nativeClose(h: Long)
    external fun nativeErrText(code: Int): String
}
