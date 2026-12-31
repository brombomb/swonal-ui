package com.swonal.kiosk.ui.look

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.MoveProgress
import com.swonal.kiosk.model.RoutineProgress
import com.swonal.kiosk.model.StepMark
import com.swonal.kiosk.theme.SwonalFonts
import kotlin.math.min

/**
 * The moves of the routine's current block, side by side above the dial, each with a dot per set: the new look's
 * drawing of the classic screen's routine progress card. What is done, skipped or left comes from [RoutineProgress].
 */
internal class LookMoves(private val k: LookKit) : View(k.ctx) {
    private var progress: RoutineProgress? = null
    private var names: List<String> = emptyList()
    private val c = k.c
    private val name = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = k.s * 13f }
    private val small = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = k.s * 11.5f
        typeface = SwonalFonts.sansSemiBold(k.ctx)
    }
    private val semi = SwonalFonts.sansSemiBold(k.ctx)
    private val bold = SwonalFonts.sansExtraBold(k.ctx)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = k.s * 1.4f
    }
    private val rect = RectF()
    private val check = Path()

    fun show(next: RoutineProgress, moveNames: List<String>) {
        if (next == progress && moveNames == names) return
        progress = next
        names = moveNames
        contentDescription = next.description(moveNames, withMoves = true)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val moves = progress?.moves.orEmpty()
        if (moves.isEmpty()) return
        val gap = k.s * 6f
        val minW = k.s * 92f
        val moreW = k.s * 30f
        val fit = ((width + gap) / (minW + gap)).toInt()
        val fitMore = ((width - 2 * (moreW + gap) + gap) / (minW + gap)).toInt()
        val shown = RoutineProgress.moveWindow(moves.size, moves.indexOfFirst { it.isCurrent }, fit, fitMore)
        var from = 0f
        var to = width.toFloat()
        if (shown.first > 0) {
            more(canvas, shown.first, from, moreW)
            from += moreW + gap
        }
        val after = moves.lastIndex - shown.last
        if (after > 0) {
            more(canvas, after, to - moreW, moreW)
            to -= moreW + gap
        }
        val w = (to - from - gap * (shown.count() - 1)) / shown.count()
        shown.forEachIndexed { at, i -> move(canvas, moves[i], names.getOrElse(i) { "" }, from + at * (w + gap), w) }
    }

    private fun box(canvas: Canvas, x: Float, w: Float, current: Boolean) {
        val r = k.s * 11f
        rect.set(x, 0f, x + w, height.toFloat())
        fill.color = c.at(0.36f) // Solid under the tint: the clip plays behind
        canvas.drawRoundRect(rect, r, r, fill)
        fill.color = if (current) ColorMath.withAlpha(c.accent, 0.18f) else c.over(0.08f)
        canvas.drawRoundRect(rect, r, r, fill)
        if (!current) return
        val half = line.strokeWidth / 2f
        rect.inset(half, half)
        line.color = c.accentInk
        canvas.drawRoundRect(rect, r, r, line)
    }

    private fun more(canvas: Canvas, count: Int, x: Float, w: Float) {
        box(canvas, x, w, current = false)
        val text = "+$count"
        small.color = c.soft
        canvas.drawText(text, x + (w - small.measureText(text)) / 2f, height / 2f - (small.ascent() + small.descent()) / 2f, small)
    }

    private fun move(canvas: Canvas, m: MoveProgress, label: String, x: Float, w: Float) {
        box(canvas, x, w, m.isCurrent)
        val pad = k.s * if (w < k.s * 120f) 7f else 10f
        val left = x + pad
        val room = w - 2 * pad
        name.typeface = if (m.isCurrent) bold else semi
        name.color = if (m.isFinished) c.muted else c.text
        // A long name gets smaller before it is cut
        var size = 13f
        name.textSize = k.s * size
        while (size > 10.5f && name.measureText(label) > room) {
            size -= 0.25f
            name.textSize = k.s * size
        }
        val text = TextUtils.ellipsize(label, name, room, TextUtils.TruncateAt.END)
        canvas.drawText(text, 0, text.length, left, k.s * 17f, name)

        val y = height - k.s * 11f
        val gap = k.s * 4.5f
        val meta = "${m.sets} × ${m.targetReps}"
        val metaW = small.measureText(meta)
        val dots = min(k.s * 11f, (room - gap * (m.sets - 1)) / m.sets)
        if (dots < k.s * 5f) {
            small.color = c.soft
            val done = m.marks.count { it == StepMark.DONE }
            canvas.drawText(if (StepMark.PASSED in m.marks) "${m.sets} sets" else "$done of ${m.sets} sets", left, y - (small.ascent() + small.descent()) / 2f, small)
            return
        }
        m.marks.forEachIndexed { i, mark -> dot(canvas, mark, left + dots / 2f + i * (dots + gap), y, dots / 2f) }
        if (m.sets * (dots + gap) + metaW + gap <= room) {
            small.color = c.muted
            canvas.drawText(meta, left + room - metaW, y - (small.ascent() + small.descent()) / 2f, small)
        }
    }

    private fun dot(canvas: Canvas, mark: StepMark, x: Float, y: Float, r: Float) {
        val ring = r - line.strokeWidth / 2f
        when (mark) {
            StepMark.DONE -> {
                fill.color = c.accent
                canvas.drawCircle(x, y, r, fill)
                line.color = c.onAccent
                check.reset()
                check.moveTo(x - r * 0.45f, y + r * 0.02f)
                check.lineTo(x - r * 0.12f, y + r * 0.36f)
                check.lineTo(x + r * 0.48f, y - r * 0.34f)
                canvas.drawPath(check, line)
            }
            StepMark.CURRENT -> {
                line.color = c.accentInk
                canvas.drawCircle(x, y, ring, line)
                fill.color = c.accentInk
                canvas.drawCircle(x, y, r * 0.42f, fill)
            }
            StepMark.PASSED -> {
                fill.color = ColorMath.withAlpha(c.muted, 0.55f)
                canvas.drawCircle(x, y, r * 0.6f, fill)
            }
            StepMark.UPCOMING, StepMark.SKIPPED -> {
                line.color = ColorMath.withAlpha(c.muted, 0.75f)
                canvas.drawCircle(x, y, ring, line)
                if (mark == StepMark.SKIPPED) canvas.drawLine(x - r * 0.45f, y, x + r * 0.45f, y, line)
            }
        }
    }
}
