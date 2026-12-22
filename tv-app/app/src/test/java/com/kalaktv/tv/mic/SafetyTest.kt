package com.kalaktv.tv.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 第二轮：不崩进程、不泄漏、状态机。 */
class SafetyTest {
    private fun safeExec(max: Int = 256, logs: MutableList<String>? = null): Pair<SafeExec, java.util.concurrent.ScheduledExecutorService> {
        val raw = Executors.newSingleThreadScheduledExecutor()
        return SafeExec(raw, max) { logs?.add(it) } to raw
    }

    // ---- 1. 原生库失败 → 不可用 ----
    @Test fun native_link_errors_degrade_to_unavailable() {
        for (err in listOf<Throwable>(UnsatisfiedLinkError("x"), ExceptionInInitializerError("x"), NoClassDefFoundError("x"))) {
            val a = MicAvailability()
            assertNull(a.guard("初始化") { throw err })
            assertTrue("${err.javaClass.simpleName} 应置为不可用", a.unavailable)
        }
        val ok = MicAvailability()
        assertEquals(5, ok.guard("x") { 5 }); assertFalse(ok.unavailable)
    }

    @Test fun offers_are_answered_unavailable_after_a_native_failure_and_never_take_a_slot() {
        val mixer = MicMixer(); val a = MicAvailability()
        a.markUnavailable("test")
        val r = OfferFlow.open(mixer, a, "p1", 0, 0) { "peer" }
        assertEquals("unavailable", (r as OfferOutcome.Rejected).error)
        assertEquals(0, mixer.sourceCount)
        val j = OfferFlow.errorAnswer("p1", "unavailable")
        assertEquals("answer", j.getString("type")); assertEquals("p1", j.getString("to")); assertEquals("unavailable", j.getString("error"))
    }

    // ---- 8. 建连接抛异常要释放槽位 / 13. 满了回 full ----
    @Test fun create_failure_releases_the_slot_so_the_fifth_phone_is_not_locked_out() {
        val mixer = MicMixer(); val a = MicAvailability()
        repeat(10) { assertTrue(OfferFlow.open(mixer, a, "bad$it", 0, 0) { throw IllegalStateException("boom") } === OfferOutcome.Failed) }
        assertEquals("异常路径不占槽位", 0, mixer.sourceCount)
        for (i in 0 until 4) assertTrue(OfferFlow.open(mixer, a, "p$i", 0, 0) { "ok" } is OfferOutcome.Created)
        assertEquals(4, mixer.sourceCount)
        val full = OfferFlow.open(mixer, a, "p4", 0, 0) { "ok" }
        assertEquals("full", (full as OfferOutcome.Rejected).error)
        assertEquals("full", OfferFlow.errorAnswer("p4", "full").getString("error"))
        assertFalse("answer 里没有 sdp，不建连接", OfferFlow.errorAnswer("p4", "full").has("sdp"))
    }

    @Test fun native_error_while_creating_marks_unavailable_and_releases_the_slot() {
        val mixer = MicMixer(); val a = MicAvailability()
        val r = OfferFlow.open(mixer, a, "p1", 0, 0) { throw UnsatisfiedLinkError("no lib") }
        assertEquals("unavailable", (r as OfferOutcome.Rejected).error)
        assertTrue(a.unavailable); assertEquals(0, mixer.sourceCount)
        assertTrue(OfferFlow.open(mixer, a, "p2", 0, 0) { "ok" } is OfferOutcome.Rejected)
    }

    @Test fun null_create_releases_the_slot() {
        val mixer = MicMixer()
        assertTrue(OfferFlow.open<String>(mixer, MicAvailability(), "p1", 0, 0) { null } === OfferOutcome.Failed)
        assertEquals(0, mixer.sourceCount)
    }

    // ---- 2. 任务抛 Error 不杀线程 ----
    @Test fun a_task_throwing_an_error_does_not_kill_the_exec_thread() {
        val logs = ArrayList<String>()
        val (ex, raw) = safeExec(logs = logs)
        ex.execute { throw StackOverflowError() }
        ex.executeCritical { throw UnsatisfiedLinkError() }
        ex.schedule(1, TimeUnit.MILLISECONDS) { throw OutOfMemoryError() }
        val done = CountDownLatch(1)
        ex.execute { done.countDown() }
        assertTrue("后面的任务仍然执行", done.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertTrue(logs.size >= 3)
        raw.shutdownNow()
    }

    // ---- 3. 关闭后投递不抛 ----
    @Test fun submitting_after_shutdown_never_throws() {
        val (ex, raw) = safeExec()
        val ran = CountDownLatch(1)
        ex.shutdownAfter { ran.countDown() }
        assertTrue(ran.await(2, TimeUnit.SECONDS))
        raw.awaitTermination(2, TimeUnit.SECONDS)
        assertTrue(raw.isShutdown)
        assertFalse(ex.execute { })
        assertFalse(ex.executeCritical { })
        assertFalse(ex.schedule(1, TimeUnit.MILLISECONDS) { })
        assertNull(ex.scheduleAtFixedRate(1, 1, TimeUnit.SECONDS) { })
    }

    @Test fun shutdown_runs_queued_close_tasks_before_the_executor_stops() {
        val (ex, raw) = safeExec()
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val gate = CountDownLatch(1)
        ex.executeCritical { gate.await(); order.add("first") }
        ex.executeCritical { order.add("close-peers") }
        ex.shutdownAfter { order.add("release") }
        gate.countDown()
        assertTrue(raw.awaitTermination(2, TimeUnit.SECONDS))
        assertEquals(listOf("first", "close-peers", "release"), order)
    }

    // ---- 11. 队列深度上限 ----
    @Test fun queue_depth_is_capped_and_overflow_is_counted() {
        val (ex, raw) = safeExec(max = 50)
        val block = CountDownLatch(1)
        ex.executeCritical { block.await() }
        val accepted = AtomicInteger()
        repeat(5000) { if (ex.execute { }) accepted.incrementAndGet() }
        assertTrue("接受了 ${accepted.get()} 个，应不超过上限", accepted.get() <= 50)
        assertEquals(5000L - accepted.get(), ex.droppedTasks.get())
        assertTrue("关键任务不受上限影响", ex.executeCritical { })
        block.countDown()
        raw.shutdown(); raw.awaitTermination(2, TimeUnit.SECONDS)
        assertEquals(0, ex.pendingCount)
    }

    // ---- 11. ctl 限速 / 2. 限长 ----
    @Test fun ctl_is_rate_limited_per_connection_and_oversize_is_dropped() {
        val g = CtlGuard()
        val s = 1_000_000_000L
        var ok = 0
        repeat(100) { if (g.admit(50, 5 * s + it * 1000L)) ok++ }
        assertEquals(20, ok)
        assertEquals(80L, g.dropped.get())
        assertTrue("下一秒重新放行", g.admit(50, 6 * s + 1))
        assertFalse(g.admit(CtlProtocol.MAX_CTL_CHARS + 1, 7 * s))
        assertTrue(g.admit(CtlProtocol.MAX_CTL_CHARS, 7 * s + 1))
        assertEquals(81L, g.dropped.get())
    }

    // ---- 4. 关闭时先 unregister 再 dispose；12. 关闭后才到的通道立即释放 ----
    private class FakeCh(val log: MutableList<String>, val n: String) : ManagedChannel {
        override fun unregister() { log.add("unregister $n") }
        override fun dispose() { log.add("dispose $n") }
    }

    @Test fun channels_are_unregistered_before_dispose() {
        val log = ArrayList<String>()
        val s = ChannelSet()
        assertTrue(s.add(FakeCh(log, "pcm"))); assertTrue(s.add(FakeCh(log, "ctl")))
        s.closeAll()
        assertEquals(listOf("unregister pcm", "dispose pcm", "unregister ctl", "dispose ctl"), log)
        s.closeAll()
        assertEquals("不重复释放", 4, log.size)
    }

    @Test fun a_channel_attached_after_close_is_disposed_immediately() {
        val log = ArrayList<String>()
        val s = ChannelSet()
        s.closeAll()
        assertFalse(s.add(FakeCh(log, "late")))
        assertEquals(listOf("unregister late", "dispose late"), log)
    }

    @Test fun a_throwing_channel_does_not_stop_the_others_from_being_released() {
        val log = ArrayList<String>()
        val s = ChannelSet()
        s.add(object : ManagedChannel { override fun unregister() { throw IllegalStateException() }; override fun dispose() { throw IllegalStateException() } })
        s.add(FakeCh(log, "b"))
        s.closeAll()
        assertEquals(listOf("unregister b", "dispose b"), log)
    }

    // ---- 14. ctl 关闭 = 整个连接关闭 ----
    @Test fun ctl_state_rules() {
        assertEquals(CtlLifecycle.Event.NONE, CtlLifecycle.onState("CONNECTING", false))
        assertEquals(CtlLifecycle.Event.OPENED, CtlLifecycle.onState("OPEN", false))
        assertEquals(CtlLifecycle.Event.NONE, CtlLifecycle.onState("OPEN", true))
        assertEquals(CtlLifecycle.Event.CLOSE_PEER, CtlLifecycle.onState("CLOSING", true))
        assertEquals(CtlLifecycle.Event.CLOSE_PEER, CtlLifecycle.onState("CLOSED", true))
        assertEquals("没开过就关了也要清理", CtlLifecycle.Event.CLOSE_PEER, CtlLifecycle.onState("CLOSED", false))
    }

    // ---- 7. 输出线程令牌 ----
    @Test fun a_new_start_invalidates_the_old_loop_and_stop_invalidates_all() {
        val o = LoopOwner()
        val t1 = o.begin()
        assertTrue(o.isCurrent(t1))
        val t2 = o.begin()
        assertFalse("旧线程看到令牌不是自己的就该退出", o.isCurrent(t1)); assertTrue(o.isCurrent(t2))
        o.invalidate()
        assertFalse(o.isCurrent(t2))
    }

    // ---- 16. 采样率 ----
    @Test fun only_48000_is_an_acceptable_output_rate() {
        assertTrue(OutRate.acceptable(48000))
        for (r in listOf(44100, 16000, 96000, 0, -1)) assertFalse("$r", OutRate.acceptable(r))
    }

    // ---- 6. 清零也要通知 ----
    @Test fun clearing_a_non_empty_status_reports_a_change_so_the_ui_refreshes() {
        val t = StatusTracker()
        assertFalse("空状态清零无变化", t.clear())
        assertTrue(t.update(MicStatusText.Status(2, 1), listOf("a" to "live", "b" to "silent")))
        assertFalse(t.update(MicStatusText.Status(2, 1), listOf("a" to "live", "b" to "silent")))
        assertTrue("restart / 被顶替时清零要通知", t.clear())
        assertEquals(MicStatusText.Status(0, 0), t.status)
        assertFalse(t.clear())
    }

    @Test fun a_state_change_inside_the_same_counts_is_a_change() {
        val t = StatusTracker()
        t.update(MicStatusText.Status(1, 1), listOf("a" to "live"))
        assertTrue(t.update(MicStatusText.Status(1, 1), listOf("b" to "live")))
    }

    @Test fun availability_logs_once() {
        val logs = ArrayList<String>()
        val a = MicAvailability { logs.add(it) }
        a.markUnavailable("one"); a.markUnavailable("two")
        assertEquals(1, logs.size); assertNotNull(a.reason); assertEquals("one", a.reason)
    }
}
