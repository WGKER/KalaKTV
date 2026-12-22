package com.local.ktv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class SongFileValidatorCacheTest {
    private val packet = 188
    /** 时长检查只管官方下载目录。 */
    private val root = java.nio.file.Files.createTempDirectory("maidong").toFile()
    private val oldRoot = AppPaths.baseDir
    private val official = File(root, "video/cloud-song").apply { mkdirs() }
    private var number = 4_100_000

    @org.junit.Before fun useTempRoot() { AppPaths.baseDir = root }
    @org.junit.After fun restoreRoot() { AppPaths.baseDir = oldRoot; root.deleteRecursively() }

    /** 每个包都带 PTS，时间从 0 匀速走到 [seconds]。 */
    private fun ts(seconds: Int): File = File(official, "${number++}.ts").apply {
        val count = (SongFileValidator.MIN_VALID_FILE_SIZE / packet + 1000).toInt()
        outputStream().buffered().use { out ->
            repeat(count) { i ->
                val pts = seconds * 90_000L * i / (count - 1)
                val p = ByteArray(packet)
                p[0] = 0x47; p[1] = 0x40; p[3] = 0x10
                p[6] = 1; p[7] = 0xE0.toByte(); p[11] = 0x80.toByte()
                p[13] = (0x21 or ((pts shr 30).toInt() and 7 shl 1)).toByte()
                p[14] = (pts shr 22).toByte()
                p[15] = (1 or ((pts shr 15).toInt() and 0x7f shl 1)).toByte()
                p[16] = (pts shr 7).toByte()
                p[17] = (1 or (pts.toInt() and 0x7f shl 1)).toByte()
                out.write(p)
            }
        }
    }

    @Test fun `成块读出的时长与逐包一致`() {
        val full = SongFileValidator.inspect(ts(200))
        assertTrue(full.reason, full.valid)
        assertEquals(200_000L, full.durationMs)
        val preview = SongFileValidator.inspect(ts(30))
        assertFalse(preview.valid)
        assertEquals(30_000L, preview.durationMs)
    }

    @Test fun `播放刷新时间后沿用校验结果`() {
        val file = ts(200)
        file.setLastModified(1_000_000L)
        assertTrue(SongFileValidator.inspect(file).valid)
        // 内容改坏但长度不变：touch 之后仍取缓存，说明没有重读文件。
        val before = file.lastModified()
        RandomAccessFile(file, "rw").use { it.write(ByteArray(packet * 10)) }
        file.setLastModified(before)
        SongFileValidator.touch(file)
        assertTrue(file.lastModified() > before)
        assertTrue(SongFileValidator.inspect(file).valid)
        // 别处改过时间的文件照常重新校验。
        file.setLastModified(before + 60_000L)
        assertFalse(SongFileValidator.inspect(file).valid)
        SongFileValidator.touch(file)
        SongFileValidator.forget(file)
    }
}
