package com.swonal.kiosk.ui.look

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** One graph of a set, both arms on one axis: how far each pulled, or how fast. No allocation while drawing. */
internal class LookGraphView(ctx: Context, private val s: Float, private val speed: Boolean, private val c: LookColors) : View(ctx) {
    private var trace: SetTrace? = null
    private val left = LookCurve()
    private val right = LookCurve()
    private val pts = FloatArray(SetTrace.CAP * 4)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f * s
        strokeCap = Paint.Cap.ROUND
    }
    private val rule = Paint().apply { strokeWidth = maxOf(1f, s * 0.5f) }

    fun show(next: SetTrace) {
        trace = next
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        rule.color = c.over(0.18f)
        canvas.drawLine(0f, h - rule.strokeWidth, w, h - rule.strokeWidth, rule)
        val t = trace ?: return
        if (!speed && t.peakRange > 0f) {
            var x = 0f
            while (x < w) {
                canvas.drawLine(x, PAD * s, x + 3f * s, PAD * s, rule)
                x += 8f * s
            }
        }
        if (t.size < 2) return
        val top = maxOf(
            left.draw(if (speed) t.leftSpeed else t.leftRange, t.size, t.perPoint, speed),
            right.draw(if (speed) t.rightSpeed else t.rightRange, t.size, t.perPoint, speed)
        )
        if (top <= 0f) return
        drawArm(canvas, right.line, t, top, c.right)
        drawArm(canvas, left.line, t, top, c.left)
    }

    private fun drawArm(canvas: Canvas, v: FloatArray, t: SetTrace, top: Float, color: Int) {
        val w = width.toFloat()
        val room = height - (PAD + 1.5f) * s
        val dx = w / (t.span - 1)
        val floor = height - 1.5f * s
        var n = 0
        for (i in 1 until t.size) {
            pts[n++] = (i - 1) * dx
            pts[n++] = floor - v[i - 1] / top * room
            pts[n++] = i * dx
            pts[n++] = floor - v[i] / top * room
        }
        line.color = color
        canvas.drawLines(pts, 0, n, line)
    }

    private companion object {
        const val PAD = 1.5f
    }
}
