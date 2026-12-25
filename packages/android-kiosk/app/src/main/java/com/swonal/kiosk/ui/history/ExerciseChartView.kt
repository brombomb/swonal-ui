package com.swonal.kiosk.ui.history

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.db.history.ExerciseChartPoint
import com.swonal.kiosk.db.history.ExerciseChartRules
import com.swonal.kiosk.db.history.ExerciseHistoryRules
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** Pure scale math for [ExerciseChartView], kept apart from the View so it can be unit-tested. */
object ExerciseChartMath {
    /**
     * [points] of a Smart Bar move with their weights as bar totals ([BarWeight]): best set, estimated 1RM and
     * its set. Volume and reps unchanged.
     */
    fun barTotals(points: List<ExerciseChartPoint>): List<ExerciseChartPoint> = points.map { pt ->
        pt.copy(
            best = pt.best.copy(weightLb = BarWeight.shownLb(pt.best.weightLb, true)),
            estimated1RmLb = BarWeight.shownLb(pt.estimated1RmLb, true),
            estimated1RmSet = pt.estimated1RmSet.copy(weightLb = BarWeight.shownLb(pt.estimated1RmSet.weightLb, true))
        )
    }

    /** A value axis from [lo] to [hi] with a gridline every [step]. */
    data class Scale(val lo: Double, val hi: Double, val step: Double) {
        val ticks: List<Double>
            get() {
                val n = Math.round((hi - lo) / step).toInt()
                return (0..n).map { lo + it * step }
            }
    }

    /** A "nice" step (1, 2, 2.5 or 5 × 10ⁿ) that splits [span] into about [targetTicks] parts. */
    fun niceStep(span: Double, targetTicks: Int): Double {
        val raw = span / targetTicks.coerceAtLeast(1)
        if (raw <= 0.0 || raw.isNaN() || raw.isInfinite()) return 1.0
        val magnitude = 10.0.pow(floor(log10(raw)))
        val fraction = raw / magnitude
        val nice = when {
            fraction <= 1.0 -> 1.0
            fraction <= 2.0 -> 2.0
            fraction <= 2.5 -> 2.5
            fraction <= 5.0 -> 5.0
            else -> 10.0
        }
        return nice * magnitude
    }

    /**
     * An axis that covers [min]..[max] on step boundaries, never below 0. A flat series (one point, or
     * the same value every time) gets room above and below so it sits mid-chart instead of on an edge.
     * Whole-number data (reps, volume) never gets a fractional step; no step is finer than [minStep], so two
     * close weights never spread across an axis of meaningless hundredths.
     */
    fun scale(
        min: Double,
        max: Double,
        targetTicks: Int = 4,
        wholeNumbers: Boolean = false,
        minStep: Double = WEIGHT_MIN_STEP
    ): Scale {
        var lo = min.coerceAtLeast(0.0)
        var hi = max.coerceAtLeast(lo)
        if (hi - lo < 1e-9) {
            val pad = if (hi == 0.0) 1.0 else hi * 0.1
            lo = (lo - pad).coerceAtLeast(0.0)
            hi += pad
        }
        var step = niceStep(hi - lo, targetTicks).coerceAtLeast(minStep)
        if (wholeNumbers) step = ceil(step).coerceAtLeast(1.0)
        return Scale(floor(lo / step) * step, ceil(hi / step) * step, step)
    }

    /** 0 at the bottom of the axis, 1 at the top. */
    fun yFraction(value: Double, scale: Scale): Float {
        val span = scale.hi - scale.lo
        return if (span <= 0.0) 0.5f else ((value - scale.lo) / span).toFloat()
    }

    /** Where [t] sits between [startMs] and [endMs]; a single moment is centered. */
    fun xFraction(t: Long, startMs: Long, endMs: Long): Float =
        if (endMs <= startMs) 0.5f else ((t - startMs).toDouble() / (endMs - startMs)).toFloat().coerceIn(0f, 1f)

    /** Index of the x in [xs] closest to [x], or -1 when [count] is 0. */
    fun nearestIndex(xs: FloatArray, count: Int, x: Float): Int {
        var best = -1
        var bestDist = Float.MAX_VALUE
        for (i in 0 until count) {
            val d = abs(xs[i] - x)
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }

    /** The finest step the axis uses for weights: half a pound or kilogram. */
    const val WEIGHT_MIN_STEP = 0.5

    /** Decimal places that show every multiple of [step] exactly (0 for 5, 1 for 2.5, 2 for 0.25), at most 3. */
    fun decimalsFor(step: Double): Int {
        for (d in 0..2) {
            val scaled = step * 10.0.pow(d)
            if (abs(scaled - Math.round(scaled)) < 1e-6) return d
        }
        return 3
    }

    /**
     * The caption for a selected workout: "Nov 28, 2026 · 105 lb × 8 · Eccentric · PR". [date] is the
     * workout's formatted date; weights are shown in [unit]. The mode is that of the set the value came from.
     * Volume is a whole number with thousands separators and the set count, with no mode since it adds
     * up sets of any mode: "Nov 28, 2026 · 3,450 lb · 4 sets".
     */
    fun caption(pt: ExerciseChartPoint, metric: ExerciseChartRules.Metric, unit: String, date: String, bar: Boolean = false): String {
        // Weights of a Smart Bar move are bar totals ([barTotals]); its volume stays per arm.
        val unitLabel = if (Units.isKg(unit)) "kg" else "lb"
        val weightLabel = BarWeight.unitWord(unit, bar)
        fun w(lb: Double) = Units.formatCompactWeight(lb, unit, exact = true)
        val parts = ArrayList<String>()
        parts += date
        parts += when (metric) {
            ExerciseChartRules.Metric.REPS -> "${pt.maxReps} reps"
            ExerciseChartRules.Metric.BEST_WEIGHT -> "${w(pt.best.weightLb)} $weightLabel × ${pt.best.reps}"
            ExerciseChartRules.Metric.ESTIMATED_1RM ->
                "Est. 1RM ${w(pt.estimated1RmLb)} $weightLabel (${w(pt.estimated1RmSet.weightLb)} × ${pt.estimated1RmSet.reps})"
            ExerciseChartRules.Metric.VOLUME -> {
                val sets = if (pt.setCount == 1) "set" else "sets"
                "${WorkoutDetailFormat.formatVolume(pt.volumeLb, unit)} $unitLabel · ${pt.setCount} $sets"
            }
        }
        val mode = when (metric) {
            ExerciseChartRules.Metric.BEST_WEIGHT -> pt.bestMode
            ExerciseChartRules.Metric.ESTIMATED_1RM -> pt.estimated1RmMode
            ExerciseChartRules.Metric.REPS -> null // bodyweight reps are mode-free
            ExerciseChartRules.Metric.VOLUME -> null // adds up sets of any mode
        }
        if (mode != null && !ExerciseHistoryRules.isStandardMode(mode)) parts += ExerciseHistoryRules.modeLabel(mode)
        if (pt.hadPr) parts += "PR"
        return parts.joinToString(" · ")
    }

    /**
     * A tick label with as many decimals as [step] needs, so adjacent labels always differ, and thousands
     * separators so volume stays readable: "105", "47.5", "0.25", "12,500".
     */
    fun tickLabel(value: Double, step: Double): String {
        val decimals = decimalsFor(step)
        return if (decimals == 0) String.format(Locale.US, "%,d", Math.round(value))
        else String.format(Locale.US, "%,.${decimals}f", value)
    }
}

/**
 * How a touch on the chart is classified, apart from the View so the rules are unit-tested. The chart holds
 * the gesture from touch-down: a ScrollView intercepts on the first MOVE whose vertical distance passes the
 * slop, before the chart sees it, so a fast horizontal drag would otherwise scroll the page.
 */
internal class ChartGesture(private val touchSlop: Float) {
    var scrubbing = false
        private set
    private var moved = false
    private var downX = 0f
    private var downY = 0f

    /** A new touch. Returns true: the chart holds it (no ancestor may intercept) until it's classified. */
    fun down(x: Float, y: Float): Boolean {
        downX = x
        downY = y
        scrubbing = false
        moved = false
        return true
    }

    /**
     * A move. Past the slop, a horizontal drag keeps the gesture (a scrub) and a vertical one hands it
     * back, so a ScrollView that can scroll takes it on the next MOVE. The first classification holds for
     * the rest of the touch: a vertical drag that later turns sideways (on a page that can't scroll) never
     * becomes a scrub. Returns whether ancestors must stay out, or null when that doesn't change.
     */
    fun move(x: Float, y: Float): Boolean? {
        if (moved) return null
        val dx = abs(x - downX)
        val dy = abs(y - downY)
        if (dx <= touchSlop && dy <= touchSlop) return null
        moved = true
        scrubbing = dx > dy
        return scrubbing
    }

    /** UP or CANCEL: the gesture is over and ancestors may intercept again. Returns whether it was a tap. */
    fun end(): Boolean {
        val tap = !moved
        scrubbing = false
        return tap
    }
}

/**
 * The progress chart: one dot per point on a time axis (a workout on the exercise page, a day on the Strength
 * tab), joined by a line; PR points get a larger ringed dot. Drawn by hand on a Canvas (minSdk 23 rules out
 * chart libraries). Every Paint and Path is allocated once; [setData] does the per-point math, so onDraw allocates nothing.
 * Tapping picks the nearest workout and reports it through [onSelect].
 *
 * The selected point gets a full-height line and a ring; with [quietSelection] (the Strength chart) the line
 * is a faint dashed one drawn behind the data, and the ring sits outside a PR dot's ring. That ring reaches
 * further than the plot's usual margins, so the plot then keeps [QUIET_ROOM_DP] more from the top and from the
 * date labels, and the points sit [QUIET_INSET_X_DP] inside its left and right edges: the ring stays inside
 * the view and clear of the labels.
 */
@SuppressLint("ViewConstructor")
class ExerciseChartView(
    context: Context,
    private val palette: SwonalPalette,
    private val quietSelection: Boolean = false
) : View(context) {
    private val density = resources.displayMetrics.density
    private fun px(dp: Float) = dp * density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.gridLineColor
        strokeWidth = px(1f)
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.textMuted
        textSize = px(12f)
        typeface = SwonalFonts.monoMedium(context)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.accentPrimary
        strokeWidth = px(2.5f)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.accentPrimary
        style = Paint.Style.FILL
    }
    private val prRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.accentInk
        strokeWidth = px(2.5f)
        style = Paint.Style.STROKE
    }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.textPrimary
        strokeWidth = px(1.5f)
        style = Paint.Style.STROKE
    }
    private val quietLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorMath.withAlpha(palette.textMuted, QUIET_LINE_ALPHA)
        strokeWidth = px(1f)
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(px(QUIET_DASH_DP), px(QUIET_GAP_DP)), 0f)
    }
    private val quietRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorMath.withAlpha(palette.textPrimary, QUIET_RING_ALPHA)
        strokeWidth = px(1.5f)
        style = Paint.Style.STROKE
    }
    private val path = Path()

    /** The quiet selection line, drawn as a path: before API 28 a hardware canvas ignores dashes on drawLine. */
    private val quietLinePath = Path()

    /** Extra room above the plot and between it and the date labels for the quiet ring; 0 without it. */
    private val quietRoom = if (quietSelection) px(QUIET_ROOM_DP) else 0f

    /** How far the points sit inside the plot's left and right edges for the quiet ring; 0 without it. */
    private val quietInsetX = if (quietSelection) px(QUIET_INSET_X_DP) else 0f

    // Data in chart units (set by setData), and the pixel positions derived from it (set by layoutPoints).
    private var times = LongArray(0)
    private var values = DoubleArray(0)
    private var prs = BooleanArray(0)
    private var count = 0
    private var startMs = 0L
    private var endMs = 0L
    private var scale = ExerciseChartMath.Scale(0.0, 1.0, 1.0)
    private var tickLabels: List<String> = emptyList()
    /** Width of the widest tick label (never narrower than [MIN_LABEL_TEXT]), measured in [setData]. */
    private var labelWidth = labelPaint.measureText(MIN_LABEL_TEXT)
    private var tickYs = FloatArray(0)
    private var xs = FloatArray(0)
    private var ys = FloatArray(0)
    private var startLabel = ""
    private var endLabel = ""
    private var selected = -1

    // Touch: a tap selects; a drag selects only once it is clearly horizontal, so a page scroll that
    // starts on the chart never moves the selection.
    private val gesture = ChartGesture(ViewConfiguration.get(context).scaledTouchSlop.toFloat())

    /** Called with the tapped point's index into the last [setData] list. */
    var onSelect: ((Int) -> Unit)? = null

    init {
        minimumHeight = px(220f).toInt()
        isClickable = true
        contentDescription = "Exercise progress chart"
    }

    /**
     * Shows [values] (already in display units) at [times], over [startMs]..[endMs]. [selectedIndex]
     * starts highlighted (usually the latest workout).
     */
    fun setData(
        times: LongArray,
        values: DoubleArray,
        prs: BooleanArray,
        startMs: Long,
        endMs: Long,
        startLabel: String,
        endLabel: String,
        wholeNumbers: Boolean,
        selectedIndex: Int
    ) {
        this.times = times
        this.values = values
        this.prs = prs
        count = minOf(times.size, values.size, prs.size)
        this.startMs = startMs
        this.endMs = endMs
        this.startLabel = startLabel
        this.endLabel = endLabel
        var lo = Double.MAX_VALUE
        var hi = 0.0
        for (i in 0 until count) {
            if (values[i] < lo) lo = values[i]
            if (values[i] > hi) hi = values[i]
        }
        if (count == 0) lo = 0.0
        scale = ExerciseChartMath.scale(lo, hi, wholeNumbers = wholeNumbers)
        val ticks = scale.ticks
        tickLabels = ticks.map { ExerciseChartMath.tickLabel(it, scale.step) }
        labelWidth = tickLabels.fold(labelPaint.measureText(MIN_LABEL_TEXT)) { widest, label ->
            maxOf(widest, labelPaint.measureText(label))
        }
        tickYs = FloatArray(ticks.size)
        xs = FloatArray(count)
        ys = FloatArray(count)
        selected = if (selectedIndex in 0 until count) selectedIndex else -1
        layoutPoints()
        invalidate()
    }

    private val left get() = paddingLeft + labelWidth + px(8f)
    private val right get() = width - paddingRight - px(10f)
    private val top get() = paddingTop + px(10f) + quietRoom
    private val bottom get() = height - paddingBottom - px(26f) - quietRoom

    private fun layoutPoints() {
        if (width == 0 || height == 0) return
        val l = left
        val r = right
        val t = top
        val b = bottom
        val ticks = scale.ticks
        for (i in tickYs.indices) tickYs[i] = b - ExerciseChartMath.yFraction(ticks[i], scale) * (b - t)
        path.rewind()
        for (i in 0 until count) {
            xs[i] = l + quietInsetX + ExerciseChartMath.xFraction(times[i], startMs, endMs) * (r - l - 2 * quietInsetX)
            ys[i] = b - ExerciseChartMath.yFraction(values[i], scale) * (b - t)
            if (i == 0) path.moveTo(xs[i], ys[i]) else path.lineTo(xs[i], ys[i])
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutPoints()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(px(240f).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val l = left
        val r = right
        val b = bottom
        val textOffset = labelPaint.textSize * 0.35f
        for (i in tickYs.indices) {
            canvas.drawLine(l, tickYs[i], r, tickYs[i], gridPaint)
            val label = tickLabels[i]
            canvas.drawText(label, l - px(8f) - labelPaint.measureText(label), tickYs[i] + textOffset, labelPaint)
        }
        val dateY = b + px(20f) + quietRoom
        canvas.drawText(startLabel, l, dateY, labelPaint)
        canvas.drawText(endLabel, r - labelPaint.measureText(endLabel), dateY, labelPaint)

        val hasSelection = selected in 0 until count
        if (quietSelection && hasSelection) {
            quietLinePath.rewind()
            quietLinePath.moveTo(xs[selected], top)
            quietLinePath.lineTo(xs[selected], b)
            canvas.drawPath(quietLinePath, quietLinePaint)
        }
        if (count > 1) canvas.drawPath(path, linePaint)
        val dot = px(4.5f)
        val prDot = px(7f)
        for (i in 0 until count) {
            if (prs[i]) {
                canvas.drawCircle(xs[i], ys[i], prDot, dotPaint)
                canvas.drawCircle(xs[i], ys[i], prDot + px(3f), prRingPaint)
            } else {
                canvas.drawCircle(xs[i], ys[i], dot, dotPaint)
            }
        }
        if (hasSelection) {
            if (quietSelection) {
                canvas.drawCircle(xs[selected], ys[selected], px(QUIET_RING_DP), quietRingPaint)
            } else {
                canvas.drawLine(xs[selected], top, xs[selected], b, selectedPaint)
                canvas.drawCircle(xs[selected], ys[selected], px(11f), selectedPaint)
            }
        }
    }

    private var touchClickInProgress = false

    init {
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (count > 1) {
            if (selected > 0) info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            if (selected in 0 until count - 1) info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> return stepSelection(1)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> return stepSelection(-1)
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (stepSelection(-1)) return true
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (stepSelection(1)) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    fun stepSelection(delta: Int): Boolean {
        if (count <= 0) return false
        val current = if (selected in 0 until count) selected else count - 1
        val next = (current + delta).coerceIn(0, count - 1)
        if (next == selected) return false
        selected = next
        invalidate()
        onSelect?.invoke(next)
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
        return true
    }

    override fun performClick(): Boolean {
        val handled = super.performClick()
        if (!touchClickInProgress && count > 1) {
            val next = if (selected in 0 until count) (selected + 1) % count else count - 1
            if (next != selected) {
                selected = next
                invalidate()
                onSelect?.invoke(next)
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
            }
            return true
        }
        return handled
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (count == 0) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(gesture.down(event.x, event.y))
            MotionEvent.ACTION_MOVE -> {
                gesture.move(event.x, event.y)?.let { parent?.requestDisallowInterceptTouchEvent(it) }
                if (gesture.scrubbing) select(event.x)
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (gesture.end()) {
                    select(event.x)
                    touchClickInProgress = true
                    try {
                        performClick()
                    } finally {
                        touchClickInProgress = false
                    }
                }
            }
            // A vertical drag: the ScrollView took the gesture, so nothing is selected.
            MotionEvent.ACTION_CANCEL -> {
                gesture.end()
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun select(x: Float) {
        val i = ExerciseChartMath.nearestIndex(xs, count, x)
        if (i >= 0 && i != selected) {
            selected = i
            invalidate()
            onSelect?.invoke(i)
        }
    }

    private companion object {
        /** The narrowest the value-label column gets, so the plot doesn't shift between short axes. */
        const val MIN_LABEL_TEXT = "0000.0"

        /** The quiet selection's dashes and gaps along its line (dp), and the line's opacity. */
        const val QUIET_DASH_DP = 3f
        const val QUIET_GAP_DP = 4f
        const val QUIET_LINE_ALPHA = 0.55f

        /** The quiet selection's ring (dp from the point's center): outside a PR dot's ring. And its opacity. */
        const val QUIET_RING_DP = 14f
        const val QUIET_RING_ALPHA = 0.85f

        /**
         * The room the quiet ring needs (dp). It reaches 14.75dp from its point (radius plus half its 1.5dp stroke):
         * 5dp more than the 10dp top margin, and past the date labels' tops; and the points sit 15dp in from the
         * plot's sides, so a ring on the first or last point clears the value labels and the view's edge.
         */
        const val QUIET_ROOM_DP = 5f
        const val QUIET_INSET_X_DP = 15f
    }
}

/**
 * The exercise page's chart section: metric toggle (best set / estimated 1RM / volume; reps only for bodyweight),
 * range toggle (3 months / 1 year / All), a caption for the selected workout, and the chart.
 */
internal object ExerciseChartSection {
    /** The viewer's choices, kept by the page so Back from a workout returns to the same chart. */
    data class State(val range: ExerciseChartRules.Range, val metric: ExerciseChartRules.Metric)

    /**
     * The choices the chart opens with: [saved] when the page kept some, Volume included (bodyweight
     * always charts reps), else the shortest range with a workout and Best set. Published at once, so
     * Back restores exactly this.
     */
    fun initialState(
        points: List<ExerciseChartPoint>,
        bodyweight: Boolean,
        saved: State?,
        nowMs: Long,
        tz: TimeZone
    ): State {
        val range = saved?.range ?: ExerciseChartRules.defaultRange(points, nowMs, tz)
        val metric = when {
            bodyweight -> ExerciseChartRules.Metric.REPS
            saved != null && saved.metric != ExerciseChartRules.Metric.REPS -> saved.metric
            else -> ExerciseChartRules.Metric.BEST_WEIGHT
        }
        return State(range, metric)
    }

    /**
     * [initial] restores earlier choices (null: the shortest range with a workout, Best set);
     * [onState] hears every change.
     */
    fun build(
        host: HistoryHost,
        storedPoints: List<ExerciseChartPoint>,
        bodyweight: Boolean,
        unit: String,
        initial: State? = null,
        onState: (State) -> Unit = {},
        bar: Boolean = false
    ): View {
        val points = if (bar) ExerciseChartMath.barTotals(storedPoints) else storedPoints
        val ctx = host.context
        val p = host.palette
        val tz = TimeZone.getDefault()
        val nowMs = System.currentTimeMillis()
        val kg = Units.isKg(unit)
        val start = initialState(points, bodyweight, initial, nowMs, tz)
        var range = start.range
        var metric = start.metric
        var shown: List<ExerciseChartPoint> = emptyList()

        val metricRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val rangeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, host.dp(8), 0, 0)
        }
        val caption = TextView(ctx).apply {
            textSize = 15f
            typeface = SwonalFonts.interBold(ctx)
            setTextColor(p.textPrimary)
            setPadding(0, host.dp(12), 0, host.dp(4))
        }
        val empty = ExerciseUi.message(host, "")
        val chart = ExerciseChartView(ctx, p).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, host.dp(240))
        }

        fun display(lb: Double): Double = if (kg) Units.lbToKgExact(lb) else lb

        fun showCaption(pt: ExerciseChartPoint) {
            caption.text = ExerciseChartMath.caption(pt, metric, unit, ExerciseUi.date(pt.startMs), bar)
            // TalkBack reads the selected workout, not just "chart".
            chart.contentDescription = "Exercise progress chart. Selected: ${caption.text}"
        }

        lateinit var render: () -> Unit

        fun renderToggles() {
            metricRow.removeAllViews()
            if (!bodyweight) {
                listOf(
                    ExerciseChartRules.Metric.BEST_WEIGHT to "Best set",
                    ExerciseChartRules.Metric.ESTIMATED_1RM to "Est. 1RM",
                    ExerciseChartRules.Metric.VOLUME to "Volume"
                ).forEach { (m, label) ->
                    metricRow.addView(ExerciseUi.pill(host, label, active = m == metric) {
                        if (metric != m) {
                            metric = m
                            render()
                            onState(State(range, metric))
                        }
                    }.apply { layoutParams = pillParams(host) })
                }
            }
            rangeRow.removeAllViews()
            ExerciseChartRules.Range.values().forEach { r ->
                rangeRow.addView(ExerciseUi.pill(host, r.label, active = r == range) {
                    if (range != r) {
                        range = r
                        render()
                        onState(State(range, metric))
                    }
                }.apply { layoutParams = pillParams(host) })
            }
        }

        render = {
            renderToggles()
            shown = ExerciseChartRules.inRange(points, range, nowMs, tz)
            if (shown.isEmpty()) {
                chart.visibility = View.GONE
                caption.visibility = View.GONE
                empty.visibility = View.VISIBLE
                (empty as TextView).text = if (range == ExerciseChartRules.Range.ALL) "No workouts to chart yet."
                else "No workouts in the last ${range.label}."
            } else {
                chart.visibility = View.VISIBLE
                caption.visibility = View.VISIBLE
                empty.visibility = View.GONE
                val times = LongArray(shown.size) { shown[it].startMs }
                val values = DoubleArray(shown.size) {
                    val v = ExerciseChartRules.value(shown[it], metric)
                    if (metric == ExerciseChartRules.Metric.REPS) v else display(v)
                }
                val prs = BooleanArray(shown.size) { shown[it].hadPr }
                val start = ExerciseChartRules.rangeStartMs(range, nowMs, tz) ?: shown.first().startMs
                val end = maxOf(nowMs, shown.last().startMs)
                chart.setData(
                    times, values, prs, start, end,
                    startLabel = ExerciseUi.date(start),
                    endLabel = "Today",
                    // Reps are whole numbers, and volume is shown whole, as everywhere else in History.
                    wholeNumbers = metric == ExerciseChartRules.Metric.REPS || metric == ExerciseChartRules.Metric.VOLUME,
                    selectedIndex = shown.lastIndex
                )
                showCaption(shown.last())
            }
        }
        chart.onSelect = { i -> shown.getOrNull(i)?.let { showCaption(it) } }

        render()
        // Publish the starting choices too, so Back keeps them even if no toggle was touched.
        onState(start)
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(metricRow)
            addView(rangeRow)
            addView(caption)
            addView(empty)
            addView(chart)
            addView(TextView(ctx).apply {
                text = (if (bodyweight) "Most reps in one set per workout" else "Each dot is a workout") +
                    " · ringed dots are PRs · tap to see a workout"
                textSize = 12f
                setTextColor(p.textMuted)
                setPadding(0, host.dp(6), 0, 0)
            })
        }
    }

    /**
     * The section's height, reserved while it loads: metric pills (not for bodyweight) and range pills
     * (48dp + gaps each), caption, chart (240dp) and footnote.
     */
    fun reservedHeightDp(bodyweight: Boolean): Int = (if (bodyweight) 0 else 48) + 56 + 44 + 240 + 24

    private fun pillParams(host: HistoryHost) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48)).apply { marginEnd = host.dp(8) }
}
