package com.swonal.kiosk.ui.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.RepBar
import com.swonal.kiosk.model.RepBarColors
import com.swonal.kiosk.model.RepBarsState
import com.swonal.kiosk.model.RepHalf
import com.swonal.kiosk.theme.ThemeContrast
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The optional "Rep bars" card: on the left "REP POWER", the newest rep's watts and how far it is under the
 * best; on the right one slot per rep up to the goal, each with a left and a right half
 * ([RepBarsState.half]), so each arm reads on its own.
 * Lighter reps are hollow and dashed, the dashed line is the tallest bar. It only draws [RepBarsState]; its
 * height is fixed ([R.dimen.kiosk_rep_bars_height]), so the screen doesn't move as reps arrive.
 */
class RepBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var palette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    private var state = RepBarsState.EMPTY

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private fun textPaint(sizeDp: Float, align: Paint.Align = Paint.Align.LEFT) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(sizeDp)
        textAlign = align
    }
    private val titlePaint = textPaint(12f)
    private val wattsPaint = textPaint(30f)
    private val unitPaint = textPaint(14f)
    private val notePaint = textPaint(12f)
    private val labelPaint = textPaint(12f)
    private val countPaint = textPaint(12f, Paint.Align.RIGHT)
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val hollowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val bestPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(4f)), 0f)
    }
    private val rect = RectF()
    private val barPath = Path()
    private val bestPath = Path()

    private var leftColor = 0
    private var rightColor = 0

    // Worked out in update(), so onDraw allocates nothing
    private var wattsText: String? = null
    private var noteText = "Ready"
    private var noteWarns = false
    private var countText = ""
    private var scale = 0.0

    private var grow = 1f
    private val growAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = GROW_MS
        addUpdateListener {
            grow = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        applyPalette(palette)
    }

    fun applyPalette(newPalette: SwonalPalette) {
        palette = newPalette
        // The strip is see-through: the colours have to show over either end of the canvas gradient
        val strip = intArrayOf(newPalette.bgCanvas, newPalette.bgCanvasCenter)
            .map { ThemeContrast.composite(newPalette.recessedStripFill, it) }.toIntArray()
        leftColor = RepBarColors.first(newPalette.accentInk, strip, newPalette.textPrimary)
        rightColor = RepBarColors.second(
            leftColor, strip,
            intArrayOf(newPalette.historyLoadLevel(2), newPalette.historyLoadLevel(4), newPalette.textPrimary)
        )
        titlePaint.typeface = SwonalFonts.interExtraBold(context)
        labelPaint.typeface = SwonalFonts.interExtraBold(context)
        wattsPaint.typeface = SwonalFonts.monoExtraBold(context)
        unitPaint.typeface = SwonalFonts.monoBold(context)
        notePaint.typeface = SwonalFonts.monoBold(context)
        countPaint.typeface = SwonalFonts.monoBold(context)
        background = newPalette.recessedStripDrawable(density, 18f)
        invalidate()
    }

    fun update(newState: RepBarsState) {
        if (newState == state) return
        val before = state.reps.size
        val after = newState.reps.size
        state = newState
        scale = newState.scaleWatts
        wattsText = newState.shownWatts?.roundToInt()?.toString()
        val drop = newState.dropPct
        noteText = when {
            newState.isEmpty -> "Ready"
            newState.lastRep?.lighter == true -> "lighter rep"
            drop == null -> "no reading"
            else -> "-$drop% vs best"
        }
        noteWarns = drop != null && drop >= WARN_DROP_PCT
        countText = countText(newState)
        contentDescription = newState.description()
        if (after == before + 1 && isShown) growAnimator.start() else {
            growAnimator.cancel()
            grow = 1f
        }
        invalidate()
    }

    private fun countText(s: RepBarsState): String {
        val assisted = s.assist
        if (s.lighterReps > 0 && assisted != null) return "${s.reps.size - s.lighterReps} +${s.lighterReps} ${ModeCombos.label(assisted)}"
        return s.goal?.let { "${s.reps.size} / $it" } ?: s.reps.size.toString()
    }

    override fun onDraw(canvas: Canvas) {
        val p = palette
        val left = dp(PAD_H)
        val right = width - dp(PAD_H)
        val infoW = dp(INFO_W)
        if (right - left <= infoW) return

        titlePaint.color = p.textPrimary
        canvas.drawText(TITLE, left, dp(TITLE_Y), titlePaint)
        val watts = wattsText
        if (watts != null) {
            wattsPaint.color = p.textPrimary
            canvas.drawText(watts, left, dp(WATTS_Y), wattsPaint)
            unitPaint.color = p.textMuted
            canvas.drawText("W", left + wattsPaint.measureText(watts) + dp(4f), dp(WATTS_Y), unitPaint)
        }
        notePaint.color = if (noteWarns) p.warningText else p.textMuted
        canvas.drawText(noteText, left, dp(NOTE_Y), notePaint)
        barPaint.color = p.borderSubtle
        canvas.drawRect(left + infoW - dp(12f), dp(PAD_V), left + infoW - dp(11f), height - dp(PAD_V), barPaint)

        drawReps(canvas, left + infoW, right)
    }

    private fun drawReps(canvas: Canvas, left: Float, right: Float) {
        val labelY = dp(TITLE_Y)
        drawLabel(canvas, RIGHT_LABEL, rightColor, drawLabel(canvas, LEFT_LABEL, leftColor, left, labelY), labelY)
        countPaint.color = palette.textPrimary
        canvas.drawText(countText, right, labelY, countPaint)

        val top = dp(BARS_TOP)
        val bottom = height - dp(PAD_V)
        if (scale > 0.0) {
            bestPaint.color = palette.textMuted
            bestPath.reset()
            bestPath.moveTo(left, top)
            bestPath.lineTo(right, top)
            canvas.drawPath(bestPath, bestPaint)
        }

        val slots = state.slots(DEFAULT_SLOTS)
        val slotW = (right - left) / slots
        val barsW = slotW * if (slots > 1) BAR_FILL else 0.5f
        val between = min(dp(2f), barsW * 0.1f)
        val w = (barsW - between) / 2f
        val radius = dp(3f)
        val slotOf = state.slotOf
        val lastSlot = slotOf.maxOrNull() ?: -1
        for (i in lastSlot + 1 until slots) {
            val x = left + slotW * i + (slotW - barsW) / 2f
            barPaint.color = ColorMath.withAlpha(palette.textMuted, 0.3f)
            rect.set(x, bottom - dp(4f), x + barsW, bottom)
            canvas.drawRoundRect(rect, dp(2f), dp(2f), barPaint)
        }
        for (i in state.reps.indices) {
            val rep = state.reps[i]
            val x = left + slotW * slotOf[i] + (slotW - barsW) / 2f
            val growth = if (i == state.reps.lastIndex) grow else 1f
            if (state.half(rep, true) != RepHalf.EMPTY) {
                drawBar(canvas, rep, rep.leftWatts, leftColor, x, x + w, top, bottom, scale, growth, radius)
            }
            if (state.half(rep, false) != RepHalf.EMPTY) {
                drawBar(canvas, rep, rep.rightWatts, rightColor, x + w + between, x + barsW, top, bottom, scale, growth, radius)
            }
        }
    }

    /** A dot in the arm's colour, then its name in the text colour (the bar colours are too faint for text). Returns where the next one starts. */
    private fun drawLabel(canvas: Canvas, text: String, color: Int, x: Float, y: Float): Float {
        barPaint.color = color
        canvas.drawCircle(x + dp(DOT_R), y - dp(DOT_R), dp(DOT_R), barPaint)
        labelPaint.color = palette.textPrimary
        val textX = x + dp(DOT_R * 2f + 4f)
        canvas.drawText(text, textX, y, labelPaint)
        return textX + labelPaint.measureText(text) + dp(10f)
    }

    private fun drawBar(
        canvas: Canvas, rep: RepBar, watts: Double?, color: Int, left: Float, right: Float,
        top: Float, bottom: Float, scale: Double, growth: Float, radius: Float
    ) {
        val full = if (watts == null || scale <= 0.0) 0f else ((watts / scale) * (bottom - top)).toFloat()
        // No data: the least bar, drawn as an outline, never a made-up height
        val barTop = bottom - max(dp(MIN_BAR), full * growth)
        rect.set(left, barTop, right, bottom)
        if (watts == null) {
            outlinePaint.color = color
            canvas.drawRoundRect(rect, dp(2f), dp(2f), outlinePaint)
        } else if (rep.lighter) {
            hollowPaint.color = color
            barPath.reset()
            barPath.addRoundRect(rect, radius, radius, Path.Direction.CW)
            canvas.drawPath(barPath, hollowPaint)
        } else {
            barPaint.color = color
            canvas.drawRoundRect(rect, radius, radius, barPaint)
        }
    }

    private companion object {
        const val TITLE = "REP POWER"
        const val LEFT_LABEL = "LEFT"
        const val RIGHT_LABEL = "RIGHT"
        const val PAD_H = 16f
        const val PAD_V = 10f
        const val INFO_W = 130f
        const val TITLE_Y = 22f
        const val WATTS_Y = 66f
        const val NOTE_Y = 96f
        const val BARS_TOP = 34f
        const val MIN_BAR = 7f
        const val DOT_R = 4f
        const val BAR_FILL = 0.68f
        const val DEFAULT_SLOTS = 10
        const val WARN_DROP_PCT = 20
        const val GROW_MS = 180L
    }
}
