package com.kalaktv.tv.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 界面稿 v4 的样式变量（docs/design/ui-mockups-v4.html 里 .sk-d / .sk-l），按 glass-tv 规范。
 * 设计稿按 1920×1080 画、1dp = 2px，所以这里所有尺寸都按“稿上的 px”写，用 [Ui.px] 换算。
 */
data class Skin(
    val dark: Boolean,
    val bg: Int, val aa: Int, val ab: Int,
    val surface: Int, val line: Int, val sheen: Int, val panel: Int,
    val text: Int, val muted: Int, val accent: Int,
    val focus: Int, val onFocus: Int, val ring: Int,
    val good: Int, val warn: Int, val bad: Int,
    /** 焦点行里 warn/bad/good 的深色版（稿：.tile.f .chip.warn 等）。 */
    val warnOnFocus: Int = 0xFF8A4B00.toInt(), val badOnFocus: Int = 0xFFB3261E.toInt(), val goodOnFocus: Int = 0xFF137333.toInt(),
    val restElevation: Float,
) {
    companion object {
        val DARK = Skin(
            dark = true,
            bg = 0xFF070B12.toInt(), aa = 0xFF2F5D92.toInt(), ab = 0xFF1F6F6B.toInt(),
            surface = 0x1AFFFFFF, line = 0x2EFFFFFF, sheen = 0x59FFFFFF, panel = 0xFC141B27.toInt(),
            text = 0xFFF5F7FA.toInt(), muted = 0xFFC3CAD6.toInt(), accent = 0xFF6DB4FF.toInt(),
            focus = 0xFFF2F5FA.toInt(), onFocus = 0xFF0B1220.toInt(), ring = Color.TRANSPARENT,
            good = 0xFF30D158.toInt(), warn = 0xFFFFD60A.toInt(), bad = 0xFFFF453A.toInt(),
            restElevation = 0f,
        )
        val LIGHT = Skin(
            dark = false,
            bg = 0xFFDDE5EE.toInt(), aa = 0xFFB7D3F5.toInt(), ab = 0xFFF6DCC9.toInt(),
            surface = 0xC7FFFFFF.toInt(), line = 0xE6FFFFFF.toInt(), sheen = 0xFFFFFFFF.toInt(), panel = 0xFCF9FBFD.toInt(),
            text = 0xFF14213D.toInt(), muted = 0xFF56607A.toInt(), accent = 0xFF0A5BD3.toInt(),
            focus = 0xFFFFFFFF.toInt(), onFocus = 0xFF0B2A5C.toInt(), ring = 0xFF0A5BD3.toInt(),
            good = 0xFF137333.toInt(), warn = 0xFF8A4B00.toInt(), bad = 0xFFB3261E.toInt(),
            restElevation = 6f,
        )
    }
}

/** 尺寸、字号、绘制小工具。 */
class Ui(val ctx: Context, var skin: Skin) {
    private val density = ctx.resources.displayMetrics.density

    /** 稿上的 px → 实际像素（稿 2px = 1dp）。 */
    fun px(v: Number): Int = Math.round(v.toFloat() * density / 2f)
    fun pxf(v: Number): Float = v.toFloat() * density / 2f

    /** 页面底：底色 + 两团径向光（glass-tv：没有光，半透明卡片就是一块灰）。 */
    fun windowBackground(s: Skin = skin, w: Int = 1920, h: Int = 1080): Drawable {
        val base = GradientDrawable().apply { setColor(s.bg) }
        val r1 = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            colors = intArrayOf(s.aa, s.aa and 0x00FFFFFF)
            gradientRadius = pxf(if (s.dark) 1632 else 1536)
            setGradientCenter(if (s.dark) 0.22f else 0.20f, if (s.dark) 0f else 0.10f)
        }
        val r2 = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            colors = intArrayOf(s.ab, s.ab and 0x00FFFFFF)
            gradientRadius = pxf(if (s.dark) 1440 else 1344)
            setGradientCenter(0.90f, if (s.dark) 1f else 0.95f)
        }
        return LayerDrawable(arrayOf(base, r1, r2))
    }

    /** 播放页没有画面时的底（稿 .play：三团暖冷光）。永远黑肤。 */
    fun playBackground(): Drawable {
        fun blob(c: Int, r: Int, cx: Float, cy: Float) = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            colors = intArrayOf(c, c and 0x00FFFFFF); gradientRadius = pxf(r); setGradientCenter(cx, cy)
        }
        return LayerDrawable(arrayOf(
            GradientDrawable().apply { setColor(0xFF0A0D16.toInt()) },
            blob(0x8CFFAA6E.toInt(), 760, 0.30f, 0.35f),
            blob(0x807A5ADC.toInt(), 850, 0.78f, 0.28f),
            blob(0x99146E8C.toInt(), 1000, 0.5f, 1.1f),
        ))
    }

    /** 静止卡片：半透明填充 + 描边 + 顶边高光。 */
    fun restTile(radius: Float, s: Skin = skin, sheenFrac: Float = 0.07f, fill: Int = s.surface): Drawable {
        val body = GradientDrawable().apply { setColor(fill); cornerRadius = radius; setStroke(px(2), s.line) }
        return SheenDrawable(body, s.sheen, radius, sheenFrac)
    }

    fun focusTile(radius: Float, s: Skin = skin): Drawable = GradientDrawable().apply {
        setColor(s.focus); cornerRadius = radius
        if (s.ring != Color.TRANSPARENT) setStroke(px(6), s.ring)
    }

    /** 可聚焦卡片/胶囊的背景：聚焦实心，其余静止。 */
    fun tileBg(radius: Float, s: Skin = skin, rest: Drawable = restTile(radius, s)): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), focusTile(radius, s))
        addState(intArrayOf(android.R.attr.state_selected), focusTile(radius, s))
        addState(intArrayOf(), rest)
    }

    /** 常亮的环（卡片展开出按钮后，焦点在按钮上，卡片本身用环标出“在这张卡里”）。 */
    fun rimTile(radius: Float, s: Skin = skin): Drawable = LayerDrawable(arrayOf(restTile(radius, s), GradientDrawable().apply {
        setColor(Color.TRANSPARENT); cornerRadius = radius; setStroke(px(6), s.focus)
    }))

    /** 环形焦点（.tile.rim）：不换填充，只加环。 */
    fun rimTileBg(radius: Float, s: Skin = skin): Drawable {
        val rest = restTile(radius, s)
        val rim = LayerDrawable(arrayOf(restTile(radius, s), GradientDrawable().apply {
            setColor(Color.TRANSPARENT); cornerRadius = radius; setStroke(px(6), s.focus)
        }))
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rim)
            addState(intArrayOf(), rest)
        }
    }

    fun panelBg(radius: Float = pxf(44), s: Skin = skin): Drawable = SheenDrawable(
        GradientDrawable().apply { setColor(s.panel); cornerRadius = radius; setStroke(px(2), s.line) }, s.sheen, radius, 0.04f,
    )

    /** 文字色：父视图聚焦时换成 [focused]（需要 duplicateParentState）。 */
    fun csl(normal: Int, focused: Int = skin.onFocus): ColorStateList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_selected), intArrayOf()),
        intArrayOf(focused, focused, normal),
    )

    fun text(
        s: CharSequence = "", size: Number = 44, color: Int = skin.text, bold: Boolean = false,
        focusColor: Int? = skin.onFocus, lines: Int = 1, mono: Boolean = false,
    ): TextView = TextView(ctx).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_PX, pxf(size))
        if (focusColor != null) setTextColor(csl(color, focusColor)) else setTextColor(color)
        typeface = Typeface.create(if (mono) Typeface.MONOSPACE else Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        includeFontPadding = false
        if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
        if (lines == 1) isSingleLine = true
    }

    /** 叠在画面上的白字加阴影（glass-tv：直接叠在画面上的文字永远白字加阴影）。 */
    fun osdText(s: CharSequence = "", size: Number, bold: Boolean = false, alpha: Float = 1f, lines: Int = 1): TextView =
        // 透明度做在字色上，不用 View.alpha：alpha<1 的 View 会先画进离屏层，层按自身边框裁，阴影在亮画面上变成灰色矩形
        text(s, size, Color.argb((alpha * 255).toInt(), 255, 255, 255), bold, focusColor = null, lines = lines).apply {
            setShadowLayer(pxf(14), 0f, pxf(3), 0xD9000000.toInt())
        }

    /** 胶囊按钮（.pill）。 */
    fun pill(label: CharSequence, size: Number = 44, height: Number = 96, padH: Number = 48, s: Skin = skin): TextView =
        text(label, size, s.text, focusColor = s.onFocus).apply {
            gravity = Gravity.CENTER
            setPadding(px(padH), 0, px(padH), 0)
            background = tileBg(pxf(height) / 2f, s)
            isFocusable = true
            minimumHeight = px(height)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(height))
            liftOnFocus(this)
        }

    /** 标记胶囊（.chip）。 */
    fun chip(label: CharSequence, kind: ChipKind, s: Skin = skin): TextView {
        val (color, focusColor) = when (kind) {
            ChipKind.MV -> s.accent to s.onFocus
            ChipKind.LRC -> s.good to s.onFocus
            ChipKind.NONE, ChipKind.OUT, ChipKind.PLAIN -> s.muted to s.onFocus
            ChipKind.WARN -> s.warn to s.warnOnFocus
            ChipKind.BAD -> s.bad to s.badOnFocus
            ChipKind.WHITE -> Color.WHITE to Color.WHITE
        }
        val tv = text(label, 40, color, focusColor = focusColor)
        tv.gravity = Gravity.CENTER
        tv.setPadding(px(22), 0, px(22), 0)
        val dashed = kind == ChipKind.NONE || kind == ChipKind.OUT
        val strokeRest = when (kind) { ChipKind.WARN, ChipKind.BAD -> color; ChipKind.WHITE -> 0x80FFFFFF.toInt(); else -> s.line }
        val strokeFocus = when (kind) { ChipKind.WARN -> s.warnOnFocus; ChipKind.BAD -> s.badOnFocus; else -> 0x660B1220 }
        fun bd(c: Int) = GradientDrawable().apply {
            setColor(Color.TRANSPARENT); cornerRadius = pxf(30)
            if (dashed) setStroke(px(2), c, pxf(8), pxf(6)) else setStroke(px(2), c)
        }
        tv.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), bd(strokeFocus))
            addState(intArrayOf(android.R.attr.state_selected), bd(strokeFocus))
            addState(intArrayOf(), bd(strokeRest))
        }
        tv.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(60))
        return tv
    }

    fun dot(color: Int = skin.good): View = View(ctx).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        layoutParams = LinearLayout.LayoutParams(px(20), px(20))
    }

    fun row(gap: Number = 0, gravity: Int = Gravity.CENTER_VERTICAL): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; this.gravity = gravity
        if (gap.toFloat() > 0) { showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE; dividerDrawable = spacer(gap) }
    }

    fun col(gap: Number = 0, gravity: Int = Gravity.START): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; this.gravity = gravity
        if (gap.toFloat() > 0) { showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE; dividerDrawable = spacer(gap) }
    }

    fun spacer(size: Number): Drawable = GradientDrawable().apply { setColor(Color.TRANSPARENT); setSize(px(size), px(size)) }

    fun lp(w: Int = ViewGroup.LayoutParams.WRAP_CONTENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f) =
        LinearLayout.LayoutParams(w, h, weight)

    fun flp(w: Int, h: Int, gravity: Int = Gravity.NO_GRAVITY, l: Number = 0, t: Number = 0, r: Number = 0, b: Number = 0) =
        FrameLayout.LayoutParams(w, h, gravity).apply { setMargins(px(l), px(t), px(r), px(b)) }

    /** 聚焦升起（glass-tv lift 10dp，140ms；动效关闭时直接到位）。 */
    fun liftOnFocus(v: View) {
        val prev = v.onFocusChangeListener
        v.setOnFocusChangeListener { view, has ->
            val z = if (has) pxf(20) else skin.restElevation
            if (has) unclipAncestors(view)
            if (Prefs.animations) view.animate().translationZ(z).setDuration(140).start() else view.translationZ = z
            prev?.onFocusChange(view, has)
        }
        v.translationZ = skin.restElevation
    }

    /**
     * 聚焦时投影比卡片大，直接父容器默认会把投影裁成矩形（截图里焦点左下角的灰块）。
     * 往上一路关掉裁剪，遇到滚动容器为止（滚动容器必须裁剪，列表里另留了内边距给投影）。
     */
    private fun unclipAncestors(v: View) {
        var p = v.parent
        while (p is ViewGroup && p !is android.widget.ScrollView && p !is android.widget.HorizontalScrollView && p.tag != KEEP_CLIP) {
            p.clipChildren = false; p.clipToPadding = false
            p = p.parent
        }
    }

    companion object {
        /** 打在容器的 tag 上：聚焦投影不要把它的裁剪关掉（里面有会溢出的列表）。 */
        const val KEEP_CLIP = "keep_clip"
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        /** 让卡片里的所有子视图跟着卡片的聚焦状态变色。 */
        fun dupState(v: View) {
            if (v !is ViewGroup) return
            // 父容器只在 addView 时看子视图有没有开“复制父状态”，据此决定聚焦变化时要不要通知子视图；
            // 所以先摘下、开好、再按原顺序挂回去，否则子视图的文字颜色不会跟着焦点变。
            val kids = (0 until v.childCount).map { v.getChildAt(it) to v.getChildAt(it).layoutParams }
            v.removeAllViews()
            kids.forEach { (c, lp) ->
                c.isDuplicateParentStateEnabled = true
                dupState(c)
                v.addView(c, lp)
            }
        }
    }
}

enum class ChipKind { MV, LRC, NONE, WARN, BAD, OUT, PLAIN, WHITE }

/** 进程内的界面偏好（动效开关等），由 [com.kalaktv.tv.app.MainActivity] 从 SharedPreferences 读入。 */
object Prefs {
    @Volatile var animations: Boolean = true
}
