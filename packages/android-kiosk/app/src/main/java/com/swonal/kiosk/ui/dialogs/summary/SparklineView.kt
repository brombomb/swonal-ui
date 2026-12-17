package com.swonal.kiosk.ui.dialogs.summary

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * The Strength tile's trend line: [levels] (0 = lowest .. 1 = highest, oldest first, see
 * [sparklineLevels]) as a line with a soft fill under it and a dot on the latest point. Paints and paths
 * are made once; the paths are rebuilt only when the size changes, never while drawing.
 */
internal class SparklineView(
    context: Context,
    private val levels: FloatArray,
    lineColor: Int,
    fillColor: Int
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private val strokePx = STROKE_DP * density
    private val dotRadiusPx = DOT_RADIUS_DP * density

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = lineColor
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = lineColor
    }
    private val line = Path()
    private val area = Path()
    private var lastX = 0f
    private var lastY = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        line.reset()
        area.reset()
        if (levels.size < 2 || w <= 0 || h <= 0) return
        // Inset by the dot so the ends and the latest point are never clipped.
        val inset = dotRadiusPx + strokePx / 2f
        val left = inset
        val right = w - inset
        val top = inset
        val bottom = h - inset
        val step = (right - left) / (levels.size - 1)
        levels.forEachIndexed { i, level ->
            val x = left + i * step
            val y = bottom - level * (bottom - top)
            if (i == 0) {
                line.moveTo(x, y)
                area.moveTo(x, h.toFloat())
            }
            line.lineTo(x, y)
            area.lineTo(x, y)
            lastX = x
            lastY = y
        }
        area.lineTo(lastX, h.toFloat())
        area.close()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (levels.size < 2) return
        canvas.drawPath(area, fillPaint)
        canvas.drawPath(line, linePaint)
        canvas.drawCircle(lastX, lastY, dotRadiusPx, dotPaint)
    }

    private companion object {
        const val STROKE_DP = 2f
        const val DOT_RADIUS_DP = 3f
    }
}
