package com.kalaktv.tv.mic

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * `pcm` 通道的音频包（协议第 2 节，全部小端）：u32 序号 | u32 采样率 | int16[n] 单声道。
 * 纯 Kotlin，可单测。
 */
object PcmPacket {
    const val HEADER = 8
    const val RATE = 48000
    const val MIN_FRAMES = 64
    const val MAX_FRAMES = 1024

    enum class Result {
        OK,
        /** 包长不足 / 为奇数 / 帧数越界：丢弃并计入 dropped。 */
        BAD_FORMAT,
        /** 采样率不是 48000：不混入，这支麦的 state 标 bad_rate。 */
        BAD_RATE,
    }

    /** 解析结果的复用容器（网络线程每支麦一个，避免每包分配）。 */
    class Header { @JvmField var seq = 0L; @JvmField var frames = 0; @JvmField var rate = 0 }

    /**
     * 解析 [buf]（从 position 到 limit 为一个完整消息）。OK 时样本写进 [out] 的前 frames 个，header 填好。
     * [out] 至少 [MAX_FRAMES] 长。不改 buf 的 position/limit，只借用其字节序。
     */
    fun parse(buf: ByteBuffer, out: ShortArray, h: Header): Result {
        val len = buf.remaining()
        if (len < HEADER || (len - HEADER) % 2 != 0) return Result.BAD_FORMAT
        val n = (len - HEADER) / 2
        if (n < MIN_FRAMES || n > MAX_FRAMES) return Result.BAD_FORMAT
        val bb = if (buf.order() == ByteOrder.LITTLE_ENDIAN) buf else buf.order(ByteOrder.LITTLE_ENDIAN)
        val p = bb.position()
        h.seq = bb.getInt(p).toLong() and 0xFFFFFFFFL
        h.rate = bb.getInt(p + 4)
        h.frames = n
        if (h.rate != RATE) return Result.BAD_RATE
        for (i in 0 until n) out[i] = bb.getShort(p + HEADER + 2 * i)
        return Result.OK
    }

    /** 本包的峰值（0–32768）。 */
    fun peak(samples: ShortArray, n: Int): Int {
        var m = 0
        for (i in 0 until n) { val v = samples[i].toInt(); val a = if (v < 0) -v else v; if (a > m) m = a }
        return m
    }
}
