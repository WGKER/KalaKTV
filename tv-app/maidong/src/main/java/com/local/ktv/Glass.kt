package com.local.ktv

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.*
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.graphics.PathParser
import com.kalaktv.tv.ui.Skin
import com.kalaktv.tv.ui.Ui

/** 沿用 Kala 的玻璃色板与绘制器。只更新外观，不重建 Activity 或视频 Surface。 */
internal class Glass(private val activity: Activity) {
    private val prefs = activity.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    val ui = Ui(activity, if (prefs.getBoolean("light", false)) Skin.LIGHT else Skin.DARK)
    val skin get() = ui.skin
    private fun dp(n: Int) = ui.px(n * 2)
    private fun radius(n: Int) = dp(n).toFloat()
    private fun <T : View> view(id: Int) = activity.findViewById<T>(id)
    private val homes = mapOf(
        R.id.home_card_rank to "M4,20 V11 H8 V20 Z M10,20 V4 H14 V20 Z M16,20 V8 H20 V20 Z",
        R.id.home_card_song to "M9,17 V6 L20,3 V15 M9,17 a3.5,3 0,1 1,-7,0 a3.5,3 0,1 1,7,0 M20,15 a3.5,3 0,1 1,-7,0 a3.5,3 0,1 1,7,0",
        R.id.home_card_singer to "M12,3 a4,4 0,1 1,0,8 a4,4 0,1 1,0,-8 M4,21 V19 C4,12 20,12 20,19 V21 Z",
        R.id.home_card_local to "M2,7 Q2,5 4,5 H9 L11,7 H20 Q22,7 22,9 V17 Q22,20 19,20 H5 Q2,20 2,17 Z M3,10 H21",
        R.id.home_card_regular to "M9,11 V6 a3,3 0,0 1,6,0 V11 a3,3 0,0 1,-6,0 M5,10 a7,7 0,0 0,14,0 M12,17 V21 M8,21 H16",
        R.id.home_card_favorite to "M12,21 L4,13 C-3,5 7,0 12,7 C17,0 27,5 20,13 Z",
        R.id.home_card_category to "M3,3 H10 V10 H3 Z M14,3 H21 V10 H14 Z M3,14 H10 V21 H3 Z M14,14 H21 V21 H14 Z"
    )
    private val focus = intArrayOf(android.R.attr.state_focused)
    private val press = intArrayOf(android.R.attr.state_pressed)
    private fun ink(color: Int) = ColorStateList(arrayOf(focus, press, intArrayOf()), intArrayOf(skin.onFocus, skin.onFocus, color))
    private fun bg(r: Float, normal: Drawable) = StateListDrawable().apply {
        addState(focus, ui.focusTile(r))
        addState(press, ui.focusTile(r))
        addState(intArrayOf(), normal)
    }

    fun action(v: View, selected: Boolean = false, flat: Boolean = false, corner: Int = 18) {
        val r = radius(corner)
        val fill = if (selected) (skin.accent and 0xffffff) or 0x26000000 else skin.surface
        v.background = bg(r, if (flat && !selected) ColorDrawable(Color.TRANSPARENT) else ui.restTile(r, fill = fill))
        if (v is TextView) {
            v.setTextColor(ink(if (selected) skin.accent else skin.text))
            v.compoundDrawableTintList = v.textColors
        }
    }

    fun dialogBackground(): Drawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR, intArrayOf(skin.aa or Color.BLACK, skin.bg, skin.ab or Color.BLACK)
    ).apply {
        cornerRadius = radius(22)
        setStroke(dp(1), skin.line)
    }

    fun choiceFocus() = GradientDrawable().apply {
        cornerRadius = radius(12)
        setColor((skin.accent and 0xffffff) or 0x42000000)
        setStroke(dp(3), skin.accent)
    }

    // 视频上始终用深色衬底，避免高亮画面淹没遥控器焦点。
    fun videoControl(item: ViewGroup) {
        val colors = ColorStateList(arrayOf(focus, press, intArrayOf()), intArrayOf(Skin.DARK.onFocus, Skin.DARK.onFocus, Color.WHITE))
        item.background = StateListDrawable().apply {
            addState(focus, ui.focusTile(radius(14), Skin.DARK))
            addState(press, ui.focusTile(radius(14), Skin.DARK))
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        (item.getChildAt(0) as ImageView).imageTintList = colors
        (item.getChildAt(1) as TextView).setTextColor(colors)
        Ui.dupState(item)
    }

    private var songPanel = false

    /** 合并搜索的结果放在一整块玻璃里，行本身不带底色；其他列表仍是一行一张卡片。 */
    fun songPanel(on: Boolean) {
        songPanel = on
        view<View>(R.id.song_list).background = if (on) ui.restTile(radius(16)) else null
    }

    fun card(v: View, flat: Boolean = false) {
        action(v, flat = flat, corner = 12)
        if (v is ImageView) v.imageTintList = ink(skin.text)
        if (v !is ViewGroup) return
        fun content(group: ViewGroup) {
            repeat(group.childCount) { i ->
                when (val child = group.getChildAt(i)) {
                    is TextView -> child.setTextColor(ink(if (child.currentTextColor == Color.WHITE) skin.text else skin.muted))
                    is ViewGroup -> content(child)
                    is ImageView -> if (child.scaleType != ImageView.ScaleType.CENTER_CROP) child.imageTintList = ink(skin.text)
                }
            }
        }
        content(v)
        Ui.dupState(v)
    }

    fun apply() {
        val root = view<FrameLayout>(R.id.layout_root)
        root.background = ui.windowBackground()
        view<View>(R.id.top_bar).background = null
        view<View>(R.id.bottom_bar).background = null
        view<TextView>(R.id.top_brand_name).setTextColor(skin.text)
        view<ImageView>(R.id.glass_wifi).setColorFilter(skin.muted)
        val toggle = view<TextView>(R.id.theme_toggle)
        toggle.text = if (skin.dark) "浅色" else "深色"
        toggle.contentDescription = "切换到${toggle.text}主题"
        toggle.setOnClickListener {
            ui.skin = if (skin.dark) Skin.LIGHT else Skin.DARK
            prefs.edit().putBoolean("light", !skin.dark).apply()
            apply()
        }
        val search = view<TextView>(R.id.btn_top_search)
        val icon = activity.getDrawable(R.drawable.ott_ic_search)?.mutate()
        icon?.setBounds(0, 0, dp(16), dp(16))
        search.setCompoundDrawablesRelative(icon, null, null, null)
        search.compoundDrawablePadding = dp(5)
        search.setPadding(dp(12),0,dp(12),0)
        val label = view<TextView>(R.id.text_top_order_label)
        label.setTextColor(ink(skin.text))
        label.compoundDrawableTintList = label.textColors
        listOf(R.id.theme_toggle, R.id.btn_top_search, R.id.btn_top_order, R.id.btn_top_vocal,
            R.id.btn_top_next, R.id.btn_top_pause, R.id.btn_top_replay, R.id.btn_top_tone,
            R.id.btn_bottom_guess, R.id.btn_bottom_settings, R.id.btn_bottom_sources, R.id.btn_bottom_exit,
            R.id.btn_back, R.id.btn_prev_page, R.id.btn_next_page).forEach { id ->
            action(view<View>(id), corner = 24)
        }
        view<TextView>(R.id.text_top_order_badge).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(skin.accent) }
            setTextColor(if (skin.dark) skin.onFocus else Color.WHITE)
        }
        homes.forEach { (id, path) ->
            val tile = view<TextView>(id)
            action(tile, corner = 17)
            tile.gravity = Gravity.CENTER_VERTICAL
            tile.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            tile.textSize = if (activity.resources.configuration.screenWidthDp < 900) 19f else 25f
            tile.setPadding(dp(15), 0, dp(12), 0)
            tile.compoundDrawableTintList = null
            val size = dp(if (activity.resources.configuration.screenWidthDp < 900) 32 else 46)
            val icon = TileIcon(path, skin).apply { setBounds(0, 0, size, size) }
            tile.setCompoundDrawablesRelative(null, null, icon, null)
            tile.elevation = skin.restElevation
        }
        val panel = view<ViewGroup>(R.id.home_qr_panel)
        panel.background = ui.restTile(radius(17))
        panel.foreground = activity.getDrawable(R.drawable.bg_player_focus)
        view<TextView>(R.id.qr_title).setTextColor(skin.text)
        view<TextView>(R.id.qr_mic).apply {
            setTextColor(skin.accent)
            val icon = TileIcon(homes.getValue(R.id.home_card_regular), skin)
            icon.setBounds(0, 0, dp(32), dp(32))
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(6)
        }
        listOf(R.id.qr_hint, R.id.qr_subtitle).forEach { view<TextView>(it).setTextColor(skin.muted) }
        listOf(R.id.shortcut_new, R.id.shortcut_opera, R.id.shortcut_dance).forEach { action(view(it), corner = 22) }
        view<View>(R.id.keyboard_area).background = ui.restTile(radius(16))
        view<View>(R.id.glass_nav).background = ui.restTile(radius(16))
        view<View>(R.id.browse_pagination).background = null
        view<TextView>(R.id.breadcrumb_current).setTextColor(skin.text)
        view<TextView>(R.id.text_page_info).setTextColor(skin.muted)
        view<TextView>(R.id.search_input).apply {
            background = ui.restTile(radius(20))
            setTextColor(skin.text)
            setHintTextColor(skin.muted)
        }
        listOf(R.id.key_abc, R.id.key_123, R.id.key_space, R.id.key_clear, R.id.key_backspace, R.id.breadcrumb_home)
            .forEach { action(view<View>(it), selected = view<View>(it).isActivated || it == R.id.breadcrumb_home, flat = true) }
        fun keys(group: ViewGroup) {
            repeat(group.childCount) {
                when (val child = group.getChildAt(it)) {
                    is TextView -> action(child, corner = 9)
                    is ViewGroup -> keys(child)
                }
            }
        }
        keys(view(R.id.keyboard_grid))
        listOf(R.id.category_list, R.id.tab_container).forEach { id ->
            val group = view<ViewGroup>(id)
            repeat(group.childCount) { i ->
                val child = group.getChildAt(i)
                if (child is TextView) action(child, child.isActivated, true)
            }
        }
        val list = view<ListView>(R.id.song_list)
        songPanel(songPanel)
        view<TextView>(R.id.quick_title).setTextColor(skin.text)
        listOf(R.id.quick_notice, R.id.quick_hint).forEach { view<TextView>(it).setTextColor(skin.muted) }
        list.invalidateViews()
        val idle = view<View>(R.id.glass_idle)
        idle.background = Vinyl(skin)
    }

    private class TileIcon(path: String, private val s: Skin) : Drawable() {
        private val glyph = PathParser.createPathFromPathData(path)!!
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(c: Canvas) {
            c.save()
            c.translate(bounds.left.toFloat(), bounds.top.toFloat())
            c.scale(bounds.width()/44f, bounds.height()/44f)
            p.style = Paint.Style.FILL
            p.color = if (s.dark) 0x246db4ff else 0x160a5bd3
            c.drawCircle(22f, 22f, 21f, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = .8f
            p.color = s.line
            c.drawCircle(22f, 22f, 21f, p)
            c.translate(10f,10f)
            p.color = s.accent
            p.strokeWidth = 1.8f
            p.strokeJoin = Paint.Join.ROUND
            p.strokeCap = Paint.Cap.ROUND
            c.drawPath(glyph, p)
            c.restore()
        }
        override fun setAlpha(alpha: Int) { p.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf }
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
