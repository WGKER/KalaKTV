package com.local.ktv

/**
 * 应用退到后台期间的播放账本，纯逻辑。
 *
 * 退到后台时播放器全部释放，这里只记“回来以后该做什么”。后台期间迟到的回调
 * （下载完成、播完一首、出错换歌、随机续播）不许起播，统一 [defer]，回到前台由 [leave] 取出执行。
 */
internal class BackgroundHold<S : Any> {
    sealed class Action<out S : Any> {
        /** 从 [positionMs] 放这首；[playing] 为 false 表示停在暂停状态。 */
        data class Play<S : Any>(val song: S, val positionMs: Int = 0, val playing: Boolean = true) : Action<S>()
        data class Next(val fromCompletion: Boolean) : Action<Nothing>()
        object Random : Action<Nothing>()
    }

    /** 主线程写，下载线程也会读。 */
    @Volatile var active = false
        private set
    private var pending: Action<S>? = null

    /** 退到后台。[resume] 是离开时的现场，没有在放的歌时为 null。重复进入不覆盖第一次的现场。 */
    fun enter(resume: Action<S>?): Boolean {
        if (active) return false
        active = true
        pending = resume
        return true
    }

    /** 在后台时记下 [action] 并返回 true，调用方直接返回；在前台返回 false，照常执行。 */
    fun defer(action: Action<S>): Boolean {
        if (!active) return false
        // 随机续播只在没有别的歌要放时才算数，不能顶掉离开时的那首或刚下载好的点歌。
        if (action !is Action.Random || pending == null) pending = action
        return true
    }

    /** 回到前台，取出要恢复的动作。不在后台时返回 null。 */
    fun leave(): Action<S>? {
        active = false
        return pending.also { pending = null }
    }
}
