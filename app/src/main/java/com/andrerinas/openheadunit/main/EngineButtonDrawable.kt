package com.andrerinas.openheadunit.main

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/** The start button's panel: a red frame on the panel edge and an angular inner frame. */
class EngineButtonDrawable(private val cornerRadius: Float) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val area = RectF(bounds)
        // Drawn on a 466 unit square and stretched to the panel.
        val sx = area.width() / 466f
        val sy = area.height() / 466f
        val unit = minOf(sx, sy)
        val line = 5f * unit
        area.inset(line / 2, line / 2)
        shape(PANEL, Paint.Style.FILL)
        canvas.drawRoundRect(area, cornerRadius, cornerRadius, paint)
        shape(RED, Paint.Style.STROKE, line)
        canvas.drawRoundRect(area, cornerRadius, cornerRadius, paint)

        polygon(OUTER, sx, sy)
        shape(INNER, Paint.Style.FILL)
        canvas.drawPath(path, paint)
        shape(RED, Paint.Style.STROKE, line)
        canvas.drawPath(path, paint)

        polygon(DETAIL, sx, sy)
        shape(GREY, Paint.Style.STROKE, 2f * unit)
        canvas.drawPath(path, paint)
    }

    private fun shape(colour: Int, style: Paint.Style, width: Float = 0f) {
        paint.color = colour
        paint.style = style
        paint.strokeWidth = width
        paint.strokeJoin = Paint.Join.ROUND
    }

    private fun polygon(points: FloatArray, sx: Float, sy: Float) {
        path.reset()
        path.moveTo(bounds.left + points[0] * sx, bounds.top + points[1] * sy)
        for (i in 2 until points.size step 2) {
            path.lineTo(bounds.left + points[i] * sx, bounds.top + points[i + 1] * sy)
        }
        path.close()
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        val PANEL = Color.parseColor("#141820")
        val INNER = Color.parseColor("#1C2029")
        val RED = Color.parseColor("#C4182F")
        val GREY = Color.parseColor("#3A404D")
        val OUTER = floatArrayOf(
            140f, 48f, 326f, 48f, 418f, 140f, 398f, 233f, 418f, 326f,
            288f, 418f, 178f, 418f, 48f, 326f, 68f, 233f, 48f, 140f
        )
        val DETAIL = floatArrayOf(
            148f, 68f, 318f, 68f, 398f, 148f, 378f, 233f, 398f, 318f,
            279f, 398f, 187f, 398f, 68f, 318f, 88f, 233f, 68f, 148f
        )
    }
}
