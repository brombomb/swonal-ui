package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.MoveProgress
import com.swonal.kiosk.model.RoutineProgress
import com.swonal.kiosk.model.StepMark
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import kotlin.math.max
import kotlin.math.min

/**
 * The optional routine progress card: a header ("BLOCK 2 OF 3 · CIRCUIT" and "ROUND 2 OF 3"), a
 * whole-workout bar split by block with the step count, and the current block's moves as chips, each
 * with one marker per set (✔ logged, ● current, ○ left, – skipped, and a plain grey dot for a step passed while the set
 * logs aren't known yet). The current move's chip is highlighted. [compact] draws one line instead:
 * the whole-workout bar and a short text. Everything comes from [RoutineProgress]; this view only
 * draws it. Its height ([preferredHeightPx]) depends on [compact] alone, so the screen doesn't jump.
 */
class RoutineProgressStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var palette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    private var progress: RoutineProgress? = null
    private var names: List<String> = emptyList()
    private var compact = false

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = SwonalFonts.interExtraBold(context)
        textSize = sp(HEADER_SP)
        letterSpacing = 0.05f
    }
    private val roundPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = SwonalFonts.monoExtraBold(context)
        textSize = sp(ROUND_SP)
        textAlign = Paint.Align.RIGHT
    }
    private val stepPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = SwonalFonts.monoBold(context)
        textSize = sp(STEP_SP)
        textAlign = Paint.Align.RIGHT
    }
    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = SwonalFonts.interBold(context)
        textSize = sp(NAME_SP)
    }
    private val metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = SwonalFonts.monoBold(context)
        textSize = sp(META_SP)
        textAlign = Paint.Align.RIGHT
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private val checkPath = Path()

    /** The strip's own height: header, bar and one row of chips, or just the bar's line. */
    val preferredHeightPx: Int
        get() = dp(
            if (compact) COMPACT_PAD_V * 2 + BAR_ROW_H else PAD_V * 2 + HEADER_H + GAP + BAR_ROW_H + GAP + CHIP_H
        ).toInt()

    fun applyPalette(newPalette: SwonalPalette) {
        palette = newPalette
        // The theme pack can change the fonts
        headerPaint.typeface = SwonalFonts.interExtraBold(context)
        roundPaint.typeface = SwonalFonts.monoExtraBold(context)
        stepPaint.typeface = SwonalFonts.monoBold(context)
        namePaint.typeface = SwonalFonts.interBold(context)
        metaPaint.typeface = SwonalFonts.monoBold(context)
        background = newPalette.surfaceCardDrawable(density, 18f)
        invalidate()
    }

    /** Shows [newProgress]; [moveNames] holds each of its moves' display names, in [RoutineProgress.moves] order. */
    fun update(newProgress: RoutineProgress, moveNames: List<String>, newCompact: Boolean) {
        if (newProgress == progress && moveNames == names && newCompact == compact) return
        if (newCompact != compact) requestLayout()
        progress = newProgress
        names = moveNames
        compact = newCompact
        contentDescription = newProgress.description(moveNames, withMoves = !newCompact)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(preferredHeightPx, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val pr = progress ?: return
        val p = palette
        val left = dp(PAD_H)
        val right = width - dp(PAD_H)
        val contentW = right - left
        if (contentW <= 0f) return
        if (compact) {
            drawCompact(canvas, pr, left, right)
            return
        }

        // 1. Header: block and type on the left, round (or set) on the right.
        val headerBase = dp(PAD_V) + dp(HEADER_H) * 0.5f - (headerPaint.descent() + headerPaint.ascent()) * 0.5f
        val roundText = pr.roundLabel
        roundPaint.color = p.accentInk
        canvas.drawText(roundText, right, headerBase, roundPaint)
        val headerRoom = contentW - roundPaint.measureText(roundText) - dp(16f)
        val blockPart = "BLOCK ${pr.blockNumber} OF ${pr.blockCount}"
        val typePart = "  ·  " + RoutineProgress.blockTypeLabel(pr.blockType)
        headerPaint.color = p.textPrimary
        val blockW = headerPaint.measureText(blockPart)
        if (blockW <= headerRoom) {
            canvas.drawText(blockPart, left, headerBase, headerPaint)
            headerPaint.color = p.accentInk
            val typeShown = TextUtils.ellipsize(typePart, headerPaint, headerRoom - blockW, TextUtils.TruncateAt.END)
            canvas.drawText(typeShown, 0, typeShown.length, left + blockW, headerBase, headerPaint)
        } else {
            val shown = TextUtils.ellipsize(blockPart, headerPaint, max(0f, headerRoom), TextUtils.TruncateAt.END)
            canvas.drawText(shown, 0, shown.length, left, headerBase, headerPaint)
        }

        // 2. Whole-workout bar, one segment per block, then "STEP n / N".
        val barTop = dp(PAD_V + HEADER_H + GAP)
        val barMid = barTop + dp(BAR_ROW_H) * 0.5f
        val stepText = "STEP ${pr.stepNumber} / ${pr.stepCount}" + if (pr.isLastStep) "  LAST" else ""
        stepPaint.color = if (pr.isLastStep) p.accentInk else p.textMuted
        val stepBase = barMid - (stepPaint.descent() + stepPaint.ascent()) * 0.5f
        canvas.drawText(stepText, right, stepBase, stepPaint)
        val barRight = right - stepPaint.measureText(stepText) - dp(14f)
        drawBlockBar(canvas, pr, left, barRight, barMid)

        // 3. The current block's moves.
        val chipTop = barTop + dp(BAR_ROW_H + GAP)
        drawChips(canvas, pr, left, right, chipTop, chipTop + dp(CHIP_H))
    }

    private fun drawCompact(canvas: Canvas, pr: RoutineProgress, left: Float, right: Float) {
        val midY = height * 0.5f
        stepPaint.color = palette.textPrimary
        val text = pr.compactLabel
        canvas.drawText(text, right, midY - (stepPaint.descent() + stepPaint.ascent()) * 0.5f, stepPaint)
        drawBlockBar(canvas, pr, left, right - stepPaint.measureText(text) - dp(14f), midY)
    }

    private fun drawBlockBar(canvas: Canvas, pr: RoutineProgress, left: Float, right: Float, midY: Float) {
        val p = palette
        val blocks = pr.blocks
        val n = blocks.size
        val gap = dp(5f)
        val avail = right - left - gap * (n - 1)
        if (avail <= 0f) return
        val minW = min(dp(14f), avail / n)
        val spare = avail - minW * n
        val h = dp(BAR_H)
        val r = h * 0.5f
        val track = ColorMath.withAlpha(p.textPrimary, if (p.isDark) 0.12f else 0.10f)
        val currentTrack = ColorMath.withAlpha(p.accentPrimary, 0.22f)
        val doneFill = ColorMath.withAlpha(p.accentPrimary, 0.55f)
        var x = left
        blocks.forEach { b ->
            val w = minW + spare * b.stepCount / pr.stepCount
            rect.set(x, midY - r, x + w, midY + r)
            fillPaint.color = when {
                b.isCurrent -> currentTrack
                b.stepsBefore == b.stepCount -> doneFill
                else -> track
            }
            canvas.drawRoundRect(rect, r, r, fillPaint)
            if (b.isCurrent) {
                // Steps of this block behind the lifter, plus the current one, in full accent.
                val frac = (b.stepsBefore + 1).toFloat() / b.stepCount
                rect.set(x, midY - r, x + max(h, w * frac), midY + r)
                fillPaint.color = p.accentPrimary
                canvas.drawRoundRect(rect, r, r, fillPaint)
            }
            x += w + gap
        }
    }

    private fun drawChips(canvas: Canvas, pr: RoutineProgress, left: Float, right: Float, top: Float, bottom: Float) {
        val p = palette
        val moves = pr.moves
        if (moves.isEmpty()) return
        val gap = dp(CHIP_GAP)
        val totalW = right - left
        val minChip = dp(MIN_CHIP_W)
        // How many chips fit; if not all, show a window around the current move and a "+n" at the cut ends.
        val fit = ((totalW + gap) / (minChip + gap)).toInt()
        val moreW = dp(MORE_W)
        val fitWithMore = (((totalW - 2 * (moreW + gap)) + gap) / (minChip + gap)).toInt()
        val window = RoutineProgress.moveWindow(moves.size, moves.indexOfFirst { it.isCurrent }, fit, fitWithMore)
        val first = window.first
        val count = window.count()
        val hiddenBefore = first
        val hiddenAfter = moves.size - first - count
        var x0 = left
        var x1 = right
        if (hiddenBefore > 0) {
            drawMore(canvas, "+$hiddenBefore", x0, top, x0 + moreW, bottom)
            x0 += moreW + gap
        }
        if (hiddenAfter > 0) {
            drawMore(canvas, "+$hiddenAfter", x1 - moreW, top, x1, bottom)
            x1 -= moreW + gap
        }
        val chipW = (x1 - x0 - gap * (count - 1)) / count
        for (k in 0 until count) {
            val i = first + k
            val cx = x0 + k * (chipW + gap)
            drawChip(canvas, moves[i], names.getOrNull(i) ?: "", cx, top, cx + chipW, bottom)
        }
    }

    private fun drawMore(canvas: Canvas, text: String, l: Float, t: Float, r: Float, b: Float) {
        val p = palette
        rect.set(l, t, r, b)
        fillPaint.color = ColorMath.withAlpha(p.textPrimary, if (p.isDark) 0.05f else 0.06f)
        canvas.drawRoundRect(rect, dp(12f), dp(12f), fillPaint)
        metaPaint.color = p.textMuted
        metaPaint.textAlign = Paint.Align.CENTER
        val base = (t + b) * 0.5f - (metaPaint.descent() + metaPaint.ascent()) * 0.5f
        canvas.drawText(text, (l + r) * 0.5f, base, metaPaint)
        metaPaint.textAlign = Paint.Align.RIGHT
    }

    private fun drawChip(canvas: Canvas, move: MoveProgress, name: String, l: Float, t: Float, r: Float, b: Float) {
        val p = palette
        val radius = dp(12f)
        rect.set(l, t, r, b)
        if (move.isCurrent) {
            fillPaint.color = ColorMath.withAlpha(p.accentPrimary, if (p.isDark) 0.16f else 0.12f)
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
            strokePaint.color = p.accentPrimary
            strokePaint.strokeWidth = dp(2f)
            rect.inset(dp(1f), dp(1f))
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
        } else {
            fillPaint.color = ColorMath.withAlpha(p.textPrimary, if (p.isDark) 0.05f else 0.06f)
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
        }

        val padX = dp(12f)
        val innerL = l + padX
        val innerR = r - padX
        val innerW = innerR - innerL
        if (innerW <= 0f) return

        // Name (one line, ellipsized). Finished moves step back.
        namePaint.color = if (move.isFinished) p.textMuted else p.textPrimary
        namePaint.typeface = if (move.isCurrent) SwonalFonts.interExtraBold(context) else SwonalFonts.interBold(context)
        val nameBase = t + dp(CHIP_PAD_TOP) - namePaint.ascent()
        val shown = TextUtils.ellipsize(name, namePaint, innerW, TextUtils.TruncateAt.END)
        canvas.drawText(shown, 0, shown.length, innerL, nameBase, namePaint)

        // Markers, one per set, then "3×10" on the right if it fits.
        val rowMid = b - dp(CHIP_PAD_BOTTOM) - dp(MARKER_D) * 0.5f
        val meta = "${move.sets}×${move.targetReps}"
        metaPaint.color = p.textMuted
        val metaW = metaPaint.measureText(meta)
        val n = move.marks.size
        val markerGap = dp(7f)
        val fullD = dp(MARKER_D)
        val markersFull = n * fullD + (n - 1) * markerGap
        val showMeta = markersFull + dp(10f) + metaW <= innerW
        val room = if (showMeta) innerW - metaW - dp(10f) else innerW
        val d = min(fullD, (room - (n - 1) * markerGap) / n)
        if (d >= dp(MIN_MARKER_D)) {
            var mx = innerL + d * 0.5f
            move.marks.forEach { mark ->
                drawMarker(canvas, mark, mx, rowMid, d * 0.5f)
                mx += d + markerGap
            }
        } else {
            // Too many sets to draw: "done / total" instead, or just the count while the logs aren't known.
            val done = move.marks.count { it == StepMark.DONE }
            val summary = if (StepMark.PASSED in move.marks) "$n SETS" else "$done / $n DONE"
            metaPaint.textAlign = Paint.Align.LEFT
            metaPaint.color = p.textPrimary
            val base = rowMid - (metaPaint.descent() + metaPaint.ascent()) * 0.5f
            canvas.drawText(summary, innerL, base, metaPaint)
            metaPaint.textAlign = Paint.Align.RIGHT
            metaPaint.color = p.textMuted
        }
        if (showMeta) {
            val base = rowMid - (metaPaint.descent() + metaPaint.ascent()) * 0.5f
            canvas.drawText(meta, innerR, base, metaPaint)
        }
    }

    private fun drawMarker(canvas: Canvas, mark: StepMark, cx: Float, cy: Float, r: Float) {
        val p = palette
        when (mark) {
            StepMark.DONE -> {
                fillPaint.color = p.accentPrimary
                canvas.drawCircle(cx, cy, r, fillPaint)
                strokePaint.color = p.accentTextColor
                strokePaint.strokeWidth = max(dp(1.5f), r * 0.24f)
                checkPath.reset()
                checkPath.moveTo(cx - r * 0.45f, cy + r * 0.02f)
                checkPath.lineTo(cx - r * 0.12f, cy + r * 0.36f)
                checkPath.lineTo(cx + r * 0.48f, cy - r * 0.34f)
                canvas.drawPath(checkPath, strokePaint)
            }
            StepMark.CURRENT -> {
                strokePaint.color = p.accentPrimary
                strokePaint.strokeWidth = max(dp(1.5f), r * 0.22f)
                canvas.drawCircle(cx, cy, r - strokePaint.strokeWidth * 0.5f, strokePaint)
                fillPaint.color = p.accentPrimary
                canvas.drawCircle(cx, cy, r * 0.45f, fillPaint)
            }
            StepMark.PASSED -> {
                fillPaint.color = ColorMath.withAlpha(p.textMuted, 0.55f)
                canvas.drawCircle(cx, cy, r * 0.6f, fillPaint)
            }
            StepMark.UPCOMING -> {
                strokePaint.color = ColorMath.withAlpha(p.textMuted, 0.75f)
                strokePaint.strokeWidth = max(dp(1.5f), r * 0.16f)
                canvas.drawCircle(cx, cy, r - strokePaint.strokeWidth * 0.5f, strokePaint)
            }
            StepMark.SKIPPED -> {
                strokePaint.color = ColorMath.withAlpha(p.textMuted, 0.75f)
                strokePaint.strokeWidth = max(dp(1.5f), r * 0.16f)
                canvas.drawCircle(cx, cy, r - strokePaint.strokeWidth * 0.5f, strokePaint)
                strokePaint.strokeWidth = max(dp(2f), r * 0.22f)
                canvas.drawLine(cx - r * 0.45f, cy, cx + r * 0.45f, cy, strokePaint)
            }
        }
    }

    private companion object {
        // dp
        const val PAD_H = 18f
        const val PAD_V = 12f
        const val COMPACT_PAD_V = 9f
        const val HEADER_H = 24f
        const val GAP = 8f
        const val BAR_ROW_H = 18f
        const val BAR_H = 9f
        const val CHIP_H = 68f
        const val CHIP_GAP = 10f
        const val CHIP_PAD_TOP = 9f
        const val CHIP_PAD_BOTTOM = 10f
        const val MIN_CHIP_W = 150f
        const val MORE_W = 46f
        const val MARKER_D = 20f
        const val MIN_MARKER_D = 9f

        // sp
        const val HEADER_SP = 17f
        const val ROUND_SP = 19f
        const val STEP_SP = 14f
        const val NAME_SP = 17f
        const val META_SP = 14f
    }
}
