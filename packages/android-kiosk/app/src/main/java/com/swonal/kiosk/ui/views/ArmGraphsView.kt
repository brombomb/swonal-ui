package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.swonal.kiosk.model.ArmCurve
import com.swonal.kiosk.model.ArmTrace
import com.swonal.kiosk.model.ArmsTogether
import com.swonal.kiosk.theme.SwonalPalette

/**
 * Two graphs of the set side by side: how far each arm pulled, and how fast. Left and right have a color each; where
 * the arms should match, one line in a third color stands for both as long as they do. Nothing is allocated while drawing.
 */
class ArmGraphsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val d = context.resources.displayMetrics.density
    private var trace: ArmTrace? = null
    private val left = ArmCurve()
    private val right = ArmCurve()
    private val together = BooleanArray(ArmTrace.CAP)
    private val pts = FloatArray(ArmTrace.CAP * 4)
    private var leftColor = 0
    private var rightColor = 0
    private var bothColor = 0
    private var titleColor = 0
    private var keyColor = 0
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f * d
        strokeCap = Paint.Cap.ROUND
    }
    private val rule = Paint().apply { strokeWidth = maxOf(1f, d * 0.5f) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * d }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        contentDescription = "Range and lifting speed of each arm in this set"
    }

    fun applyPalette(p: SwonalPalette) {
        leftColor = if (p.isDark) 0xFF39DFF2.toInt() else 0xFF0B7F93.toInt()
        rightColor = if (p.isDark) 0xFFFF8A5C.toInt() else 0xFFC2501F.toInt()
        bothColor = if (p.isDark) 0xFF4D8DFF.toInt() else 0xFF1D4ED8.toInt()
        titleColor = p.textPrimary
        keyColor = p.textMuted
        rule.color = p.borderSubtle
        invalidate()
    }

    fun setTypeface(typeface: Typeface) {
        label.typeface = typeface
        invalidate()
    }

    /** Draws [next] as it is now; call again when it changed. */
    fun show(next: ArmTrace) {
        trace = next
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val gap = 20f * d
        val w = (width - gap) / 2f
        if (w <= 0f) return
        drawGraph(canvas, 0f, w, speed = false)
        drawGraph(canvas, w + gap, w, speed = true)
    }

    private fun drawGraph(canvas: Canvas, x: Float, w: Float, speed: Boolean) {
        label.color = titleColor
        canvas.drawText(if (speed) "Lifting speed" else "Range", x, 12f * d, label)
        val t = trace
        if (!speed) drawKey(canvas, x + w, t?.even == true)
        val top = HEAD * d
        val floor = height - 1.5f * d
        canvas.drawLine(x, floor, x + w, floor, rule)
        if (t == null || t.size < 2) return
        val peak = maxOf(
            left.draw(if (speed) t.leftSpeed else t.leftRange, t.size, t.perPoint, speed),
            right.draw(if (speed) t.rightSpeed else t.rightRange, t.size, t.perPoint, speed)
        )
        if (peak <= 0f) return
        if (t.even) ArmsTogether.join(left.line, right.line, t.size, t.perPoint, peak, together) else together.fill(false)
        val dx = w / (t.span - 1)
        val dy = (floor - top) / peak
        drawArm(canvas, right.line, t.size, x, dx, floor, dy, rightColor, joined = false)
        drawArm(canvas, left.line, t.size, x, dx, floor, dy, leftColor, joined = false)
        if (t.even) drawArm(canvas, left.line, t.size, x, dx, floor, dy, bothColor, joined = true)
    }

    /** The parts of [v] where the arms are [joined], or the others. */
    private fun drawArm(canvas: Canvas, v: FloatArray, size: Int, x: Float, dx: Float, floor: Float, dy: Float, color: Int, joined: Boolean) {
        var n = 0
        for (i in 1 until size) {
            if ((together[i - 1] && together[i]) != joined) continue
            pts[n++] = x + (i - 1) * dx
            pts[n++] = floor - v[i - 1] * dy
            pts[n++] = x + i * dx
            pts[n++] = floor - v[i] * dy
        }
        if (n == 0) return
        line.color = color
        canvas.drawLines(pts, 0, n, line)
    }

    /** What the colors stand for, ending at [end]. */
    private fun drawKey(canvas: Canvas, end: Float, both: Boolean) {
        var x = drawKeyOf(canvas, end, "R", rightColor)
        x = drawKeyOf(canvas, x, "L", leftColor)
        if (both) drawKeyOf(canvas, x, "Both", bothColor)
    }

    private fun drawKeyOf(canvas: Canvas, end: Float, name: String, color: Int): Float {
        val textX = end - label.measureText(name)
        label.color = keyColor
        canvas.drawText(name, textX, 12f * d, label)
        dot.color = color
        canvas.drawCircle(textX - 8f * d, 8f * d, 3.5f * d, dot)
        return textX - 20f * d
    }

    private companion object {
        /** Room for the title and the key above a graph. */
        const val HEAD = 22f
    }
}
