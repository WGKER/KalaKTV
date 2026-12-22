package com.kalaktv.tv.pan

import org.json.JSONException
import java.io.IOException

/**
 * 扫码轮询。调度和线程由调用方给（界面用主线程 Handler，测试直接同步跑）。
 */
class PanQrPoller(
    private val drive: PanDrive,
    private val session: QrSession,
    private val later: (delayMs: Long, block: () -> Unit) -> Unit,
    private val background: (block: () -> Unit) -> Unit,
    private val post: (block: () -> Unit) -> Unit,
    private val alive: () -> Boolean,
    private val listener: (Event) -> Unit,
) {
    sealed class Event {
        data class Status(val status: QrStatus) : Event()
        /** 网络抖了一下，还会接着轮询。 */
        data class Retrying(val message: String) : Event()
        /** 出了重试解决不了的问题，轮询停止。 */
        data class Failed(val message: String) : Event()
    }

    private var failures = 0

    fun start() = schedule(INTERVAL_MS)

    private fun schedule(delayMs: Long) {
        later(delayMs) {
            if (!alive()) return@later
            background {
                val result = runCatching { drive.pollQr(session) }
                post {
                    if (!alive()) return@post
                    result.fold(::onStatus, ::onError)
                }
            }
        }
    }

    private fun onStatus(status: QrStatus) {
        failures = 0
        listener(Event.Status(status))
        if (status == QrStatus.WAITING || status == QrStatus.SCANNED) schedule(INTERVAL_MS)
    }

    private fun onError(e: Throwable) {
        val message = e.message ?: e.javaClass.simpleName
        // 网络类错误退避后继续；二维码过期由 pollQr 按时间判定（不需要联网），所以一定会停下来
        if (e is IOException || e is JSONException) {
            failures++
            listener(Event.Retrying(message))
            schedule(minOf(INTERVAL_MS shl minOf(failures, 3), MAX_DELAY_MS))
        } else {
            listener(Event.Failed(message))
        }
    }

    companion object {
        private const val INTERVAL_MS = 1_800L
        private const val MAX_DELAY_MS = 10_000L
    }
}
