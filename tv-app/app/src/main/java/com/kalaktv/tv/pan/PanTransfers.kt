package com.kalaktv.tv.pan

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 转存任务的当前状态。[Done.saved] 是接口返回的真实 fid（夸克）或路径（百度）。 */
sealed class TaskState {
    data class Done(val saved: String) : TaskState()
    object Running : TaskState()
    object Failed : TaskState()
}

/** 提交转存后的结果：当场给出落点，或只给一个任务号。 */
sealed class Submitted {
    data class Done(val saved: String) : Submitted()
    data class Task(val id: String) : Submitted()
}

/** 超时没等到结果的转存任务，存进凭据库，下次转存时收拾。 */
class PanPending(private val vault: PanVault, driveId: String) {
    data class Item(val task: String, val key: String, val at: Long)
    private val storeKey = "$driveId.pending"

    @Synchronized
    fun all(): List<Item> {
        val raw = vault.read(storeKey) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Item(o.optString("id"), o.optString("k"), o.optLong("t"))
        }
    }

    @Synchronized
    fun add(item: Item) {
        val items = all()
        // 已经登记过的保留最初时间，否则反复重点会让它永远不过期
        if (items.none { it.task == item.task }) save((items + item).takeLast(MAX_ITEMS))
    }

    @Synchronized
    fun remove(task: String) = save(all().filterNot { it.task == task })

    private fun save(items: List<Item>) {
        val arr = JSONArray()
        for (it in items) arr.put(JSONObject().put("id", it.task).put("k", it.key).put("t", it.at))
        runCatching { vault.write(storeKey, arr.toString()) }
    }

    companion object {
        private const val MAX_ITEMS = 16
    }
}

/** 两家网盘共用的转存流程：复用已转存的、等任务、超时登记、清理孤儿和超量文件。 */
class PanTransfers(
    private val driveId: String,
    private val shelf: PanShelf,
    private val pending: PanPending,
    private val query: (task: String) -> TaskState,
    private val delete: (List<String>) -> Unit,
    private val clock: () -> Long,
    private val sleep: (Long) -> Unit,
) {
    // 解析在缓存线程池里跑，连着切歌会并发进来：同一首串行，别人正在等的任务不许清理
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    private fun lockFor(key: String) = locks.getOrPut(key) { ReentrantLock() }

    fun obtain(key: String, submit: () -> Submitted): String {
        sweep(key)
        return lockFor(key).withLock { fetch(key, submit) }
    }

    private fun fetch(key: String, submit: () -> Submitted): String {
        shelf.find(key)?.let { return it.saved }
        // 太旧的任务不再接着等，重新提交；旧任务留给以后的清理
        val waiting = pending.all().lastOrNull { it.key == key && clock() - it.at <= RESUME_MS }
        val saved = if (waiting != null) {
            await(key, waiting.task)
        } else {
            when (val s = submit()) {
                is Submitted.Done -> s.saved
                is Submitted.Task -> await(key, s.id)
            }
        }
        val evicted = shelf.put(key, saved, clock())
        if (evicted.isNotEmpty()) runCatching { delete(evicted) }
        return saved
    }

    /** 以前超时的别的歌：跑完了就删掉云端文件，别留孤儿。删不掉的下次再试。 */
    private fun sweep(wantKey: String) {
        for (item in pending.all()) {
            if (item.key == wantKey) continue
            val lock = lockFor(item.key)
            if (!lock.tryLock()) continue
            try {
                runCatching {
                    when (val s = query(item.task)) {
                        is TaskState.Done -> {
                            if (shelf.find(item.key)?.saved != s.saved) delete(listOf(s.saved))
                            pending.remove(item.task)
                        }
                        TaskState.Failed -> pending.remove(item.task)
                        TaskState.Running -> if (clock() - item.at > GIVE_UP_MS) pending.remove(item.task)
                    }
                }.onFailure { if (clock() - item.at > GIVE_UP_MS) pending.remove(item.task) }
            } finally {
                lock.unlock()
            }
        }
    }

    private fun await(key: String, task: String): String {
        var waited = 0L
        var delay = 300L
        while (true) {
            val state = try {
                query(task)
            } catch (e: PanException) {
                // 只有“任务完成但没给落点”是定论；限流、掉登录、网络问题时任务可能还在跑，留着下次接着查
                if (e.code == NO_RESULT) pending.remove(task) else remember(key, task)
                throw e
            }
            when (state) {
                is TaskState.Done -> {
                    pending.remove(task)
                    return state.saved
                }
                TaskState.Failed -> {
                    pending.remove(task)
                    throw PanException(driveId, PanException.Kind.OTHER, "转存任务失败")
                }
                TaskState.Running -> Unit
            }
            if (waited >= WAIT_MS) {
                remember(key, task)
                throw PanException(driveId, PanException.Kind.OTHER, "转存超时，稍后重点这首歌即可继续")
            }
            sleep(delay)
            waited += delay
            delay = minOf(delay * 2, 2_000L)
        }
    }

    private fun remember(key: String, task: String) = pending.add(PanPending.Item(task, key, clock()))

    companion object {
        /** 任务已经结束但接口没给出文件，再查也没有用。 */
        const val NO_RESULT = 0L
        private const val RESUME_MS = 10 * 60_000L
        private const val WAIT_MS = 30_000L
        private const val GIVE_UP_MS = 24 * 60 * 60 * 1000L
    }
}
