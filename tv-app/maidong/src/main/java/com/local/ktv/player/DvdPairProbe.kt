package com.local.ktv.player

/**
 * 识别 DVD 双 AC3：私有流 1（0xBD）里同时出现子流 0x80 与 0x81。QuarkMediaSource.prime() 用起播缓冲探测，
 * 结果决定走 Media3 单播放器（KtvPsExtractor 按子流分轨）还是 ijk。
 * 按 PES 起始码和头长度定位子流号；包可以跨越缓冲边界，不能假定每个包都紧跟扇区头。
 */
internal object DvdPairProbe {
    private inline fun scan(b: ByteArray, size: Int, onAudio: (Int, Int) -> Unit) {
        var p = 0
        while (p + 13 <= size) {
            if (b[p] != 0.toByte() || b[p + 1] != 0.toByte() || b[p + 2] != 1.toByte() ||
                b[p + 3] != 0xbd.toByte() || b[p + 6].toInt() and 0xc0 != 0x80
            ) {
                p++
                continue
            }
            val end = p + 6 + ((b[p + 4].toInt() and 255) shl 8) + (b[p + 5].toInt() and 255)
            val sub = p + 9 + (b[p + 8].toInt() and 255)
            if (sub - p - 9 <= 251 && sub + 4 <= minOf(size, end) && b[sub].toInt() and 255 in 0x80..0x81) {
                onAudio(p + 3, sub)
                p = end
            } else p++
        }
    }

    fun hasPair(data: ByteArray, size: Int): Boolean {
        var seen = 0
        scan(data, size) { _, sub ->
            seen = seen or (1 shl (data[sub].toInt() and 1))
            if (seen == 3) return true
        }
        return false
    }
}
