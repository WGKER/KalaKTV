package com.local.ktv

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat

data class SongRowState(
    val current: Boolean = false,
    val queued: Boolean = false,
    val local: Boolean = false,
    val downloading: Boolean = false,
    val failed: Boolean = false,
    val paused: Boolean = false,
    val progress: Int = 0,
) {
    fun actionText() = when {
        current -> "播放中"
        queued -> "已点"
        downloading -> "下载中"
        else -> "＋ 点歌"
    }
}

/** 合并搜索的行：[rows] 与歌曲列表一一对应，行的身份是歌，不随默认版本变化。 */
internal class MergedRows(
    val rows: List<MergedSong>,
    val stateFor: (MergedSong) -> SongRowState,
    val onPrimary: (MergedSong) -> Unit,
    val onVersions: (MergedSong) -> Unit,
)

class SongListCallbacks(
    val onPrimary: (Song) -> Unit,
    val onDownload: (Song) -> Unit,
    val onMore: (Song) -> Unit,
    val onTop: (Song) -> Unit,
    val onDelete: (Song) -> Unit,
    val onPauseResume: (Song) -> Unit,
)

/** Stateful row renderer based on the original OTT song/rank/order/download layouts. */
class SongListAdapter internal constructor(
    private val context: Context,
    private val songs: List<Song>,
    private val mode: String,
    private val pageOffset: Int,
    private val previousPageFocusId: Int,
    private val nextPageFocusId: Int,
    private val stateFor: (Song) -> SongRowState,
    private val callbacks: SongListCallbacks,
    private val initialRowHeightPx: Int = 0,
    private val rowsPerPage: Int = 0,
    private val singerHeader: SingerGridAdapter? = null,
    private val merged: MergedRows? = null,
) : BaseAdapter() {
    private val density = context.resources.displayMetrics.density
    private val headerCount = if (singerHeader == null) 0 else 1
    private val cardIds = HashMap<String, Int>()

    /** 当前行高(px)。0 = 保持内容自然高度(滚动列表用)。 */
    var rowHeightPx: Int = initialRowHeightPx
        private set

    /**
     * 让行高铺满可用高度: 把列表可视高度按每页行数均分(分页列表专用)。
     * 超出 min/max 范围时收敛, 避免过小/过大。滚动列表(rowsPerPage<=0)忽略。
     */
    fun fitRowHeight(availableHeightPx: Int) {
        if (rowsPerPage <= 0 || availableHeightPx <= 0) return
        val minPx = dp(if (merged != null) 44 else 52)
        val maxPx = dp(160)
        val fitted = (availableHeightPx / (rowsPerPage + headerCount)).coerceIn(minPx, maxPx)
        if (fitted != rowHeightPx) {
            rowHeightPx = fitted
            notifyDataSetChanged()
        }
    }

    private fun cardId(index: Int): Int = cardIds.getOrPut(keyAt(index)) { View.generateViewId() }

    private fun keyAt(index: Int): String = merged?.rows?.getOrNull(index)?.key ?: songKey(songs[index])

    override fun getCount(): Int = songs.size + headerCount
    override fun getItem(position: Int): Any = position
    override fun getItemId(position: Int): Long = if (position < headerCount) Long.MIN_VALUE else keyAt(position - headerCount).hashCode().toLong()
    override fun hasStableIds(): Boolean = true

    fun matches(renderMode: String, renderPageOffset: Int): Boolean =
        mode == renderMode && pageOffset == renderPageOffset

    fun adapterPositionFor(focusMarker: String): Int? {
        val key = focusMarker.removePrefix(FOCUS_PREFIX)
        val index = songs.indices.firstOrNull { keyAt(it) == key } ?: -1
        return index.takeIf { it >= 0 }?.plus(headerCount)
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val index = position - headerCount
        val view = if (index < 0) singerHeader!!.getView(0, null, parent)
        else createSingleRow(songs[index], index).apply {
            if (position == count - 1) nextFocusDownId = if (mode == "catalog") nextPageFocusId else previousPageFocusId
        }
        // 分页列表: 让整行背景铺满均分行高; 滚动列表保持自然高度。
        if (rowHeightPx > 0) {
            view.layoutParams = android.widget.AbsListView.LayoutParams(
                android.widget.AbsListView.LayoutParams.MATCH_PARENT,
                rowHeightPx,
            )
        }
        return view
    }

    private fun createSingleRow(song: Song, index: Int): View = if (merged != null) createMergedRow(merged, index) else when (mode) {
        "rank" -> createRankRow(song, index)
        "ordered" -> createOrderedRow(song, index)
        "downloads" -> createDownloadRow(song, index)
        "sang" -> createSangRow(song, index)
        else -> createCatalogCell(song, index)
    }

    private fun createCatalogCell(song: Song, index: Int): View {
        val state = stateFor(song)
        val card = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(14), 0)
            addView(text((pageOffset + index + 1).toString().padStart(2, '0'), 18, Color.LTGRAY, Gravity.CENTER),
                LinearLayout.LayoutParams(dp(56), -1))
            addView(songInfo(song), LinearLayout.LayoutParams(0, -1, 1f))
            addView(text(state.actionText(), 19, Color.WHITE, Gravity.CENTER), LinearLayout.LayoutParams(dp(82), -1))
            configureSongCard(this, song, index)
            if (index > 0) nextFocusUpId = cardId(index - 1)
            nextFocusDownId = if (index < songs.lastIndex) cardId(index + 1) else nextPageFocusId
        }
        return LinearLayout(context).apply {
            addView(card, LinearLayout.LayoutParams(-1, -1).apply { setMargins(0, dp(3), 0, dp(3)) })
        }
    }

    private fun createMergedRow(merged: MergedRows, index: Int): View {
        val row = merged.rows[index]
        val song = row.default.song
        val state = merged.stateFor(row)
        val many = row.versions.size > 1
        val card = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(10), 0)
            addView(songInfo(song), LinearLayout.LayoutParams(0, -1, 1f))
            addView(text(row.default.source.label, 17, Color.LTGRAY, Gravity.CENTER_VERTICAL), LinearLayout.LayoutParams(dp(42), -1))
            addView(text(if (many) "${row.versions.size} 个版本 ›" else "", 17, Color.LTGRAY, Gravity.CENTER).apply {
                // 遥控器用右键；触摸点这几个字。
                if (many) {
                    setOnClickListener { merged.onVersions(row) }
                    TvFocusStyler.suppressFill(this, focusable = false)
                }
            }, LinearLayout.LayoutParams(dp(92), -1))
            addView(text(state.actionText(), 19, Color.WHITE, Gravity.END or Gravity.CENTER_VERTICAL), LinearLayout.LayoutParams(dp(74), -1))
            configureSongCard(this, song, index, state, flat = true)
            contentDescription = "$contentDescription，来源${row.default.source.label}" + if (many) "，共${row.versions.size}个版本，按右键选择" else ""
            setOnClickListener { merged.onPrimary(row) }
            var rightDown = false
            setOnKeyListener { view, code, event ->
                val down = event.action == KeyEvent.ACTION_DOWN
                when (code) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        // 和点击一样在松开时打开：按下就弹，松开那一下会落到还没拿到焦点的弹窗上。
                        // 只认在这一行按下的那一次；从键盘按住右键一路移过来，到这里的是连发，不算。
                        if (many && !down && rightDown) merged.onVersions(row)
                        rightDown = down && (event.repeatCount == 0 || rightDown)
                        many
                    }
                    // 焦点从键盘直接落到中间某行时，ListView 记的选中行还是旧的，会跳到别处。上下键自己找相邻的行。
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> down &&
                        view.focusSearch(if (code == KeyEvent.KEYCODE_DPAD_UP) View.FOCUS_UP else View.FOCUS_DOWN)?.requestFocus() == true
                    else -> false
                }
            }
            if (index > 0) nextFocusUpId = cardId(index - 1)
            nextFocusDownId = if (index < songs.lastIndex) cardId(index + 1) else nextPageFocusId
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(card, LinearLayout.LayoutParams(-1, 0, 1f))
            if (index < songs.lastIndex) addView(View(context).apply { setBackgroundColor((context as MainActivity).glass.skin.line) },
                LinearLayout.LayoutParams(-1, 1).apply { setMargins(dp(14), 0, dp(14), 0) })
        }
    }

    private fun createRankRow(song: Song, index: Int): View {
        val state = stateFor(song)
        val order = pageOffset + index + 1
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.ott_bg_item)
            val badge = if (order <= 3) {
                icon(
                    intArrayOf(R.drawable.ic_rank_order_1, R.drawable.ic_rank_order_2, R.drawable.ic_rank_order_3)[order - 1],
                    null,
                )
            } else {
                text(order.toString(), 16, Color.WHITE, Gravity.CENTER)
            }
            addView(badge, LinearLayout.LayoutParams(dp(47), dp(48)))
            addView(songInfo(song), LinearLayout.LayoutParams(0, dp(48), 1f))
            if (!state.local || state.queued) {
                addView(icon(if (state.queued) R.drawable.ic_order_song else R.drawable.ott_ic_download, null), LinearLayout.LayoutParams(dp(40), dp(40)))
            }
            addView(icon(R.drawable.ott_ic_more, null), LinearLayout.LayoutParams(dp(40), dp(40)))
            configureSongCard(this, song, index)
        }
    }

    private fun createOrderedRow(song: Song, index: Int): View {
        val state = stateFor(song)
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.ott_bg_download)
            addView(
                if (state.current) icon(R.drawable.ott_ic_playing, null)
                else text((index + 1).toString(), 16, Color.WHITE, Gravity.CENTER),
                LinearLayout.LayoutParams(dp(47), dp(48)),
            )
            addView(songInfo(song), LinearLayout.LayoutParams(0, dp(48), 1f))
            if (!state.current) {
                addView(icon(R.drawable.ic_add_to_top) { callbacks.onTop(song) }, LinearLayout.LayoutParams(dp(36), dp(36)))
                addView(icon(R.drawable.ic_delete) { callbacks.onDelete(song) }, LinearLayout.LayoutParams(dp(36), dp(36)))
            }
            configureSongCard(this, song, index)
        }
    }

    private fun createDownloadRow(song: Song, index: Int): View {
        val state = stateFor(song)
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.ott_bg_download)
            addView(text((index + 1).toString(), 16, Color.WHITE, Gravity.CENTER), LinearLayout.LayoutParams(dp(47), dp(48)))
            addView(songInfo(song), LinearLayout.LayoutParams(0, dp(48), 1f))
            if (state.downloading) {
                addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = state.progress
                    progressDrawable = ContextCompat.getDrawable(context, R.drawable.bg_download_progress)
                }, LinearLayout.LayoutParams(dp(90), dp(8)).apply { marginEnd = dp(6) })
            }
            when {
                state.failed || state.paused -> addView(
                    icon(R.drawable.ic_download_retry) { callbacks.onPauseResume(song) },
                    LinearLayout.LayoutParams(dp(36), dp(36)),
                )
                state.downloading -> addView(
                    icon(R.drawable.ic_pause) { callbacks.onPauseResume(song) },
                    LinearLayout.LayoutParams(dp(36), dp(36)),
                )
                state.local -> addView(
                    icon(R.drawable.ott_ic_play) { callbacks.onPrimary(song) },
                    LinearLayout.LayoutParams(dp(36), dp(36)),
                )
            }
            addView(icon(R.drawable.ic_delete) { callbacks.onDelete(song) }, LinearLayout.LayoutParams(dp(36), dp(36)))
            configureSongCard(this, song, index)
        }
    }

    private fun createSangRow(song: Song, index: Int): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundResource(R.drawable.ott_bg_item)
        addView(text((index + 1).toString(), 16, Color.WHITE, Gravity.CENTER), LinearLayout.LayoutParams(dp(47), dp(48)))
        addView(songInfo(song), LinearLayout.LayoutParams(0, dp(48), 1f))
        addView(icon(R.drawable.ic_order_song) { callbacks.onPrimary(song) }, LinearLayout.LayoutParams(dp(36), dp(36)))
        configureSongCard(this, song, index)
    }

    private fun songInfo(song: Song): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        val align = Gravity.START or Gravity.CENTER_VERTICAL
        addView(text(song.title.orEmpty(), 23, Color.WHITE, align).apply {
            setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
        }, LinearLayout.LayoutParams(0, -1, 1.45f).apply { marginEnd = dp(16) })
        addView(text(song.singer.orEmpty(), 20, Color.LTGRAY, align), LinearLayout.LayoutParams(0, -1, 1f))
    }

    private fun text(value: String, size: Int, color: Int, gravityValue: Int) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        gravity = gravityValue
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun icon(resource: Int, action: (() -> Unit)?): ImageView = ImageView(context).apply {
        setImageResource(resource)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(7), dp(7), dp(7), dp(7))
        isFocusable = action != null
        isClickable = action != null
        action?.let { callback ->
            id = View.generateViewId()
            installPressAnimation(this)
            setOnClickListener { callback() }
        }
    }

    private fun configureSongCard(card: View, song: Song, songIndex: Int, state: SongRowState = stateFor(song), flat: Boolean = false) {
        card.id = cardId(songIndex)
        val stateText = when {
            state.current -> "正在播放"
            state.queued -> "已点"
            state.downloading -> "正在下载百分之${state.progress}"
            state.local -> "已下载"
            else -> "未下载"
        }
        card.setAccessibleFocus(
            FOCUS_PREFIX + keyAt(songIndex),
            "歌曲，${song.title.orEmpty()}，歌手，${song.singer.orEmpty()}，$stateText，双击点歌，长按查看更多",
        )
        (card as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        installPressAnimation(card, flat)
        card.setOnClickListener { callbacks.onPrimary(song) }
        card.setOnLongClickListener { callbacks.onMore(song); true }
    }

    private fun installPressAnimation(view: View, flat: Boolean = false) {
        view.isFocusable = true
        view.isFocusableInTouchMode = false
        view.isClickable = true
        TvFocusStyler.install(view)
        (context as MainActivity).glass.card(view, flat)
        view.setOnTouchListener { target, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> target.animate().scaleX(0.96f).scaleY(0.96f).alpha(0.82f).setDuration(80L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    target.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120L).start()
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        const val FOCUS_PREFIX = "focus:song:"

        private fun songKey(song: Song): String =
            (song.id ?: song.dbId ?: song.filename ?: "${song.title}|${song.singer}").toString()
    }
}
