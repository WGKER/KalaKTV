package com.kalaktv.tv.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable

/**
 * 卡片底 + 顶边高光：稿上的 `linear-gradient(to bottom, var(--sheen), transparent 7%)`。
 * 高光按圆角裁剪，只占高度的 [frac]。不用实时模糊（glass-tv 规则 3）。
 */
class SheenDrawable(
    private val body: GradientDrawable,
    private val sheen: Int,
    private val radius: Float,
    private val frac: Float,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()

    override fun onBoundsChange(b: Rect) {
        body.bounds = b
        rect.set(b)
        path.reset()
        path.addRoundRect(rect, radius, radius, Path.Direction.CW)
        val h = (b.height() * frac).coerceAtLeast(2f)
        paint.shader = LinearGradient(0f, b.top.toFloat(), 0f, b.top + h, sheen, sheen and 0x00FFFFFF, Shader.TileMode.CLAMP)
    }

    override fun draw(c: Canvas) {
        body.draw(c)
        val save = c.save()
        c.clipPath(path)
        c.drawRect(rect.left, rect.top, rect.right, rect.top + rect.height() * frac + 1, paint)
        c.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) { body.alpha = alpha; paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { body.colorFilter = colorFilter; paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    override fun getOutline(outline: android.graphics.Outline) = body.getOutline(outline)
}
