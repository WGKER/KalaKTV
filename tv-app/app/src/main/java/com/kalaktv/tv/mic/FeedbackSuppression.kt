package com.kalaktv.tv.mic

import android.util.Log

/** 输出线程独占。按麦分开跟踪，换人、静音或重置时不能带入上次的滤波状态。 */
class FeedbackSuppression internal constructor() {
    private external fun open(rate: Int): Long
    private external fun filter(handle: Long, pcm: ShortArray, count: Int, reset: Boolean)
    private external fun release(handle: Long)

    private val owners = arrayOfNulls<Any>(MicMixer.MAX_SOURCES)
    private val handles = LongArray(MicMixer.MAX_SOURCES) {
        if (AAudioOut.loaded) open(MicMixer.OUTPUT_RATE) else 0L
    }

    init {
        if (handles.any { it == 0L }) Log.w("KalaMicOut", "部分麦克风无法启用啸音抑制，保留原声")
    }

    internal fun process(slot: Int, owner: Any?, pcm: ShortArray, count: Int) {
        val h = handles[slot]
        if (owner != null && h != 0L) filter(h, pcm, count, owners[slot] !== owner)
        owners[slot] = owner
    }

    internal fun close() {
        for (i in handles.indices) {
            if (handles[i] != 0L) release(handles[i])
            handles[i] = 0
        }
    }
}
