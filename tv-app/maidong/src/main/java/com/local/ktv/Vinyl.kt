package com.local.ktv

import android.graphics.*
import android.graphics.drawable.Drawable
import com.kalaktv.tv.ui.Skin

/** 仅覆盖待机的空视频窗口。渐变和沟槽均为静态绘制。 */
internal class Vinyl(private val s: Skin) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backdrop = LinearGradient(0f, 0f, 800f, 450f,
        if (s.dark) intArrayOf(0xff11213f.toInt(), 0xff254b7a.toInt(), 0xff287984.toInt())
        else intArrayOf(0xfff5fbff.toInt(), 0xffcee5ff.toInt(), 0xffa1dfed.toInt()), null, Shader.TileMode.CLAMP)
    private val disc = SweepGradient(677f, 264f,
        intArrayOf(0xff11192e.toInt(), 0xff47648a.toInt(), 0xff121b30.toInt(), 0xff060f21.toInt(),
            0xff436486.toInt(), 0xff0d162a.toInt(), 0xff11192e.toInt()), null)
    private val label = LinearGradient(598f,182f,735f,352f,0xff78e6ff.toInt(),0xff3470ef.toInt(),Shader.TileMode.CLAMP)
    override fun draw(c: Canvas) {
        c.save()
        c.translate(bounds.left.toFloat(),bounds.top.toFloat())
        c.scale(bounds.width()/800f,bounds.height()/450f)
        p.style = Paint.Style.FILL
        p.alpha = 255
        p.shader = backdrop
        c.drawRect(0f,0f,800f,450f,p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.6f
        p.color = if (s.dark) 0x2cccefff else 0x334285c8
        for (i in 0..10) c.drawCircle(677f,264f,271f+13f*i,p)
        p.style = Paint.Style.FILL
        p.alpha = 255
        p.shader = disc
        c.drawCircle(677f,264f,259f,p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.color = 0x33c8eaff
        p.strokeWidth = 1f
        for (i in 0..47) c.drawCircle(677f,264f,105f+3.1f*i,p)
        p.style = Paint.Style.FILL
        p.alpha = 255
        p.shader = label
        c.drawCircle(677f,264f,94f,p)
        p.shader = null
        p.color = 0xff13223c.toInt()
        c.drawCircle(677f,264f,10f,p)
        p.color = Color.WHITE
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.DEFAULT_BOLD
        p.textSize = 17f
        c.drawText("KalaKTV",677f,224f,p)
        p.textAlign = Paint.Align.LEFT
        p.color = s.accent
        p.strokeWidth = 5f
        p.strokeCap = Paint.Cap.ROUND
        for ((i,h) in intArrayOf(4,10,16,8,21,13,6).withIndex()) {
            val x = 57f + i*9f
            c.drawLine(x,129f-h,x,129f+h,p)
        }
        p.textSize = 21f
        c.drawText("KalaKTV",137f,137f,p)
        p.textSize = 56f
        p.color = s.text
        c.drawText("想唱什么？",52f,230f,p)
        p.typeface = Typeface.DEFAULT
        p.textSize = 23f
        c.drawText("遥控器选歌，或用手机扫码点歌",55f,290f,p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 3f
        p.color = s.sheen
        c.drawRoundRect(1.5f,1.5f,798.5f,448.5f,22f,22f,p)
        c.restore()
    }
    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.OPAQUE
}
