package com.swonal.kiosk.ui.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.OffTonal
import com.swonal.kiosk.model.SideCue
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.DialLook
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 60fps zero-allocation custom Canvas Load Dial matching `KioskView.tsx` 620px dial:
 * - Precomputed major/minor tick FloatArrays (2 drawLines calls total)
 * - Continuous 60fps exponential LERP via SystemClock.uptimeMillis() + postInvalidateOnAnimation()
 * - Subtle pulsing `WEIGHT ON` pill while engaged
 * - Safety-first touch handling: when `weightEnabled == true`, ANY tap on the center disk disengages
 *   weight immediately (never accidentally opens the keypad during live load!).
 * - No motor status ([setMotorStatusUnknown]): no ON/OFF claimed from a stale frame, and ANY tap on the
 *   center disk is WEIGHT OFF ([onWeightOff]), never an engage or the keypad.
 * - A move done off the Tonal ([setOffTonalTarget]), while a frame reads the weight off: the centre shows the move's
 *   target (the weight to pick up, or the rep goal), an "OFF THE TONAL" badge stands where the WEIGHT OFF pill is,
 *   and a small line under it gives the motor's real state ("MOTOR 5 LB PER SIDE · WEIGHT OFF"). A tap anywhere on
 *   the disk is the usual toggle (the repository refuses Weight On there), never the keypad. Weight on or no motor
 *   status: the usual dial, so it never hides a load.
 */
class LoadDialView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onToggleWeight: (() -> Unit)? = null
    var onEditWeightClick: (() -> Unit)? = null
    /** A tap while the motor status is unknown ([setMotorStatusUnknown]): always WEIGHT OFF. */
    var onWeightOff: (() -> Unit)? = null

    private var palette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    private var weightEnabled: Boolean = false
    private var targetWeightLb: Double = 25.0
    private var appliedResistanceLb: Double = 0.0
    private var activeUnit: String = "LB"
    /** A Smart Bar move: the number is the bar total, twice the per-arm weight the motor gets ([BarWeight]). */
    private var barTotal: Boolean = false
    /** The motor software isn't answering: the last frame's weight state is shown as unknown. */
    private var statusUnknown: Boolean = false

    /** The move shown is done off the Tonal: its target ([setOffTonalTarget]); null on the Tonal. */
    private var offTonalTarget: OffTonal.DialTarget? = null

    /**
     * Whether the dial shows the off-Tonal look: an off-Tonal move, a frame reading the weight off and a known
     * status. Weight on (another app, the board's own engage on a handle press) or no status: the usual dial.
     */
    private val offTonalLook: Boolean
        get() = offTonalTarget != null && !weightEnabled && !statusUnknown

    /** Whether the dial looks engaged: telemetry says so and the status is known. */
    private val engagedLook: Boolean
        get() = weightEnabled && !statusUnknown

    /** The side note asked for ([setSideNote]) and the one drawn now ([SideCue.shownNote]). */
    private var sideNote: String? = null
    private var shownSideNote: String? = null

    private var maxWeightLb: Double = Units.MAX_WEIGHT_LB
    private var targetProgress: Float = 0.125f
    private var animatedProgress: Float = 0.125f
    private var lastFrameMs: Long = 0L

    private var engagedFactor: Float = 0f
    private var engageAnimator: ValueAnimator? = null
    private var pressed: Boolean = false
    private var downOnWeightNumber: Boolean = false
    /** The press began while the dial showed no motor status ("TAP: WEIGHT OFF"): it stays WEIGHT OFF. */
    private var downForWeightOff: Boolean = false

    // Cached text strings & metrics (zero allocations in onDraw)
    private var cachedWeightStr: String = "25"
    private var cachedUnitLabel: String = "TARGET LB PER SIDE"
    private var cachedPillLabel: String = "WEIGHT OFF"
    /** The off-Tonal look's motor line ([OffTonal.motorLine]), and the motor weight and unit it was made for. */
    private var cachedMotorLine: String = ""
    private var cachedMotorLb: Double = Double.NaN
    private var cachedMotorUnit: String = ""
    private var cachedNumHalfW: Float = 60f
    private val pillFm = Paint.FontMetrics()

    private val arcRect = RectF()
    private val pillRect = RectF()
    private val weightTextHitRect = RectF()

    private var cachedCx = 0f
    private var cachedCy = 0f
    private var cachedDialRadius = 0f
    private var cachedDiskRadius = 0f
    private var cachedScale = 1f

    // Precomputed major (12 * 4) and minor (48 * 4) tick segments
    private val majorTickPts = FloatArray(12 * 4)
    private val minorTickPts = FloatArray(48 * 4)

    // Pre-allocated Paints
    private val spotlightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val diskFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val diskRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val diskBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val diskGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // The dial's text is fixed Inter / JetBrains Mono in every theme pack (SwonalFonts.inter*, never
    // sans*): the weight, unit and WEIGHT ON / OFF pill read the same whatever font a pack picks.
    private val weightTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = SwonalFonts.monoExtraBold(context)
        fontFeatureSettings = "tnum"
    }
    private val unitLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = SwonalFonts.interExtraBold(context)
        letterSpacing = 0.22f
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = SwonalFonts.interBlack(context)
        letterSpacing = 0.14f
    }

    // The off-Tonal badge and motor line. No theme pack sets their colors either: the badge is the lifter's accent
    // (muted fill, accent ink), the motor line the unit label's color.
    private val motorLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = SwonalFonts.interExtraBold(context)
        letterSpacing = 0.12f
    }

    // Which side of a one-side move comes now, above the weight number (the accent's ink).
    private val sideNotePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = SwonalFonts.interBlack(context)
        letterSpacing = 0.08f
    }

    private var lastShaderEngaged: Boolean? = null

    fun applyPalette(newPalette: SwonalPalette) {
        palette = newPalette
        lastShaderEngaged = null
        rebuildShaders()
        invalidate()
    }

    fun updateTelemetry(
        enabled: Boolean,
        targetLb: Double,
        appliedLb: Double,
        unit: String,
        maxLb: Double = Units.MAX_WEIGHT_LB,
        barTotal: Boolean = false
    ) {
        val lookBefore = engagedLook
        weightEnabled = enabled
        targetWeightLb = targetLb
        appliedResistanceLb = appliedLb
        activeUnit = unit
        maxWeightLb = maxLb
        this.barTotal = barTotal

        refreshLabels()
        if (engagedLook != lookBefore) animateEngagedLook()

        if (lastFrameMs == 0L) lastFrameMs = SystemClock.uptimeMillis()
        invalidate()
    }

    /**
     * While [unknown] (the motor software isn't answering), the dial claims neither WEIGHT ON nor
     * WEIGHT OFF from the last frame: it shows no weight, "STATUS UNKNOWN", and a "TAP: WEIGHT OFF"
     * pill in warning colors, and any tap on the disk is [onWeightOff]. Called on changes only.
     */
    fun setMotorStatusUnknown(unknown: Boolean) {
        if (unknown == statusUnknown) return
        val lookBefore = engagedLook
        statusUnknown = unknown
        refreshLabels()
        if (engagedLook != lookBefore) animateEngagedLook()
        invalidate()
    }

    /**
     * Which side of a one-side move comes now ([SideCue.dialNote]), or null. Drawn above the number, only while
     * the weight reads off; it moves nothing else on the dial. Does nothing unless it changed.
     */
    fun setSideNote(note: String?) {
        if (note == sideNote) return
        sideNote = note
        refreshSideNote()
        invalidate()
    }

    private fun refreshSideNote() {
        val shown = SideCue.shownNote(sideNote, weightEnabled, statusUnknown)
        if (shown == shownSideNote) return
        shownSideNote = shown
        contentDescription = shown
        recomputeWeightTextMetrics()
    }

    /**
     * The move shown is done off the Tonal: [target] is what the centre shows while the weight is off (null: a
     * Tonal move, the usual dial). Called on UI state changes; does nothing unless it changed.
     */
    fun setOffTonalTarget(target: OffTonal.DialTarget?) {
        if (target == offTonalTarget) return
        offTonalTarget = target
        refreshLabels()
        invalidate()
    }

    /** Ring fill, weight number, unit label and pill text for the current telemetry and status. */
    private fun refreshLabels() {
        refreshSideNote()
        val enabled = weightEnabled
        val shown = if (enabled) appliedResistanceLb else targetWeightLb
        // A full ring is the top of the range you can dial (the daemon's cap when it reports one).
        targetProgress = if (statusUnknown) {
            MIN_PROGRESS
        } else {
            (shown / maxWeightLb.coerceAtLeast(1.0)).coerceIn(MIN_PROGRESS.toDouble(), 1.0).toFloat()
        }

        val offTonal = offTonalTarget?.takeIf { offTonalLook }
        // Off the Tonal (weight off): the move's target, never the motor's load, which goes on the motor line.
        // On a motor move, the ring is a fraction of the per-arm range; the number is the bar total on a bar move.
        val newWeightStr = when {
            statusUnknown -> UNKNOWN_WEIGHT
            offTonal != null -> offTonal.value
            else -> Units.formatDialWeightString(BarWeight.shownLb(shown, barTotal), activeUnit, exact = enabled)
        }
        // An action, not a state, while the status is unknown: "WEIGHT OFF" there would read as "the weight is off".
        val newPillLabel = when {
            statusUnknown -> UNKNOWN_STATUS_PILL
            enabled -> "WEIGHT ON"
            offTonal != null -> OffTonal.DIAL_BADGE
            else -> "WEIGHT OFF"
        }
        // Rebuilt only when the motor's weight or unit changes (no allocation on an unchanged frame); NaN: no line.
        val newMotorLb = if (offTonal != null) targetWeightLb else Double.NaN
        val motorChanged = newMotorLb.compareTo(cachedMotorLb) != 0 || (offTonal != null && activeUnit != cachedMotorUnit)
        if (motorChanged) {
            cachedMotorLb = newMotorLb
            cachedMotorUnit = activeUnit
            cachedMotorLine = if (offTonal != null) OffTonal.motorLine(targetWeightLb, activeUnit) else ""
        }
        if (newWeightStr != cachedWeightStr || newPillLabel != cachedPillLabel || motorChanged) {
            cachedWeightStr = newWeightStr
            cachedPillLabel = newPillLabel
            recomputeWeightTextMetrics()
        }
        // "TARGET LB PER SIDE", or "TARGET LB TOTAL" on a bar move ([dialUnitLabel]).
        cachedUnitLabel = when {
            statusUnknown -> UNKNOWN_STATUS_LABEL
            offTonal != null -> offTonal.label
            else -> dialUnitLabel(enabled, activeUnit, barTotal)
        }
    }

    private fun animateEngagedLook() {
        val engaged = engagedLook
        engageAnimator?.cancel()
        engageAnimator = ValueAnimator.ofFloat(engagedFactor, if (engaged) 1f else 0f).apply {
            duration = 280L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                engagedFactor = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        lastShaderEngaged = null
        rebuildShaders()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        engageAnimator?.cancel()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxDialPx = resources.getDimensionPixelSize(com.swonal.kiosk.R.dimen.kiosk_dial_size)
        val availW = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            maxDialPx
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val availH = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            maxDialPx
        } else {
            MeasureSpec.getSize(heightMeasureSpec)
        }
        val side = min(maxDialPx, min(availW, availH)).coerceAtLeast((180f * resources.displayMetrics.density).toInt())
        setMeasuredDimension(side, side)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedCx = w * 0.5f
        cachedCy = h * 0.5f
        val minDim = min(w, h).toFloat()
        cachedDialRadius = minDim * 0.445f
        cachedDiskRadius = cachedDialRadius * 0.768f
        cachedScale = cachedDialRadius / 276f
        arcRect.set(
            cachedCx - cachedDialRadius,
            cachedCy - cachedDialRadius,
            cachedCx + cachedDialRadius,
            cachedCy + cachedDialRadius
        )
        rebuildTickGeometry()
        recomputeWeightTextMetrics()
        lastShaderEngaged = null
        rebuildShaders()
    }

    private fun rebuildTickGeometry() {
        val rOuter = 250f * cachedScale
        val rMajorInner = 238f * cachedScale
        val rMinorInner = 243f * cachedScale
        var majIdx = 0
        var minIdx = 0
        for (i in 0 until 60) {
            val rad = (i * 6.0 - 90.0) * PI / 180.0
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            if (i % 5 == 0) {
                majorTickPts[majIdx++] = cachedCx + rMajorInner * c
                majorTickPts[majIdx++] = cachedCy + rMajorInner * s
                majorTickPts[majIdx++] = cachedCx + rOuter * c
                majorTickPts[majIdx++] = cachedCy + rOuter * s
            } else {
                minorTickPts[minIdx++] = cachedCx + rMinorInner * c
                minorTickPts[minIdx++] = cachedCy + rMinorInner * s
                minorTickPts[minIdx++] = cachedCx + rOuter * c
                minorTickPts[minIdx++] = cachedCy + rOuter * s
            }
        }
    }

    private fun recomputeWeightTextMetrics() {
        if (cachedScale <= 0f) return
        weightTextPaint.textSize = (if (cachedWeightStr.length >= 4) 114f else 140f) * cachedScale
        cachedNumHalfW = (weightTextPaint.measureText(cachedWeightStr) * 0.52f).coerceAtLeast(52f * cachedScale)
        pillTextPaint.textSize = 18f * cachedScale
        // A longer label (UNKNOWN_STATUS_PILL) shrinks to fit inside the pill.
        val maxPillTextW = PILL_TEXT_MAX_W * cachedScale
        val pillTextW = pillTextPaint.measureText(cachedPillLabel)
        if (pillTextW > maxPillTextW) pillTextPaint.textSize *= maxPillTextW / pillTextW
        pillTextPaint.getFontMetrics(pillFm)
        sideNotePaint.textSize = 40f * cachedScale
        shownSideNote?.let {
            val maxNoteW = SIDE_NOTE_MAX_W * cachedScale
            val noteW = sideNotePaint.measureText(it)
            if (noteW > maxNoteW) sideNotePaint.textSize *= maxNoteW / noteW
        }
        // The off-Tonal motor line shrinks to fit the disk's lower edge.
        motorLinePaint.textSize = 15f * cachedScale
        if (cachedMotorLine.isNotEmpty()) {
            val maxMotorW = MOTOR_LINE_MAX_W * cachedScale
            val motorW = motorLinePaint.measureText(cachedMotorLine)
            if (motorW > maxMotorW) motorLinePaint.textSize *= maxMotorW / motorW
        }
    }

    private fun rebuildShaders() {
        if (cachedDialRadius <= 0f) return
        spotlightPaint.shader = RadialGradient(
            cachedCx,
            cachedCy,
            cachedDialRadius * 1.24f,
            intArrayOf(palette.accentGlow, Color.TRANSPARENT),
            floatArrayOf(0f, 0.70f),
            Shader.TileMode.CLAMP
        )

        diskGlowPaint.shader = RadialGradient(
            cachedCx,
            cachedCy,
            cachedDiskRadius * 1.18f,
            intArrayOf(palette.accentGlow, Color.TRANSPARENT),
            floatArrayOf(0.58f, 1f),
            Shader.TileMode.CLAMP
        )

        // Subtle inner top-rim highlight & bottom inner shadow for the idle disk
        diskRimPaint.shader = LinearGradient(
            cachedCx,
            cachedCy - cachedDiskRadius,
            cachedCx,
            cachedCy + cachedDiskRadius,
            if (palette.isDark) 0x1AFFFFFF else 0xCCFFFFFF.toInt(),
            if (palette.isDark) 0x59000000 else 0x1F0F172A,
            Shader.TileMode.CLAMP
        )

        rebuildDiskShader(engagedLook)
    }

    private fun rebuildDiskShader(engaged: Boolean) {
        if (cachedDiskRadius <= 0f || lastShaderEngaged == engaged) return
        lastShaderEngaged = engaged
        diskFillPaint.shader = if (engaged) {
            RadialGradient(
                cachedCx,
                cachedCy - cachedDiskRadius * 0.28f,
                cachedDiskRadius * 1.25f,
                DialLook.engagedDiskColors(palette),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        } else {
            RadialGradient(
                cachedCx,
                cachedCy - cachedDiskRadius * 0.34f,
                cachedDiskRadius * 1.28f,
                DialLook.idleDiskColors(palette),
                floatArrayOf(0f, 0.68f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (cachedDialRadius <= 0f) return
        val nowMs = SystemClock.uptimeMillis()
        val dtMs = if (lastFrameMs > 0L) (nowMs - lastFrameMs).coerceIn(1L, 64L) else 16L
        lastFrameMs = nowMs

        // Smooth 60fps exponential convergence (tau = 65ms)
        var needsNextFrame = false
        val diff = targetProgress - animatedProgress
        if (abs(diff) > 0.0015f) {
            val alphaStep = (1.0 - exp(-dtMs / 65.0)).toFloat()
            animatedProgress += diff * alphaStep
            needsNextFrame = true
        } else {
            animatedProgress = targetProgress
        }

        val engaged = engagedLook
        val cx = cachedCx
        val cy = cachedCy
        val r = cachedDialRadius
        val scale = cachedScale

        // 1. Continuous ambient radial spotlight (25% idle -> 95% engaged)
        val spotAlpha = (DialLook.SPOTLIGHT_IDLE_ALPHA + engagedFactor * DialLook.SPOTLIGHT_ENGAGED_GAIN).coerceIn(0f, 1f)
        val spotScale = 1f + engagedFactor * 0.05f
        spotlightPaint.alpha = (spotAlpha * 255f).toInt()
        canvas.save()
        canvas.scale(spotScale, spotScale, cx, cy)
        canvas.drawCircle(cx, cy, r * 1.24f, spotlightPaint)
        canvas.restore()

        // 2. Background track ring
        val ringStroke = 36f * scale
        trackPaint.strokeWidth = ringStroke
        trackPaint.color = palette.bgElevated
        canvas.drawCircle(cx, cy, r, trackPaint)

        // 3. 60-Tick concentric compass ring (2 batched drawLines calls)
        val baseTickColor = if (engaged) palette.accentPrimary else palette.textMuted
        majorTickPaint.strokeWidth = 2.2f * scale
        majorTickPaint.color = ColorMath.withAlpha(baseTickColor, if (engaged) 0.58f else DialLook.IDLE_MAJOR_TICK_ALPHA)
        canvas.drawLines(majorTickPts, majorTickPaint)

        minorTickPaint.strokeWidth = 1.1f * scale
        minorTickPaint.color = ColorMath.withAlpha(baseTickColor, DialLook.MINOR_TICK_ALPHA)
        canvas.drawLines(minorTickPts, minorTickPaint)

        // 4. Progress arc
        progressPaint.strokeWidth = ringStroke
        progressPaint.color = if (engaged) {
            palette.accentPrimary
        } else {
            ColorMath.withAlpha(palette.textMuted, 0.38f)
        }
        canvas.drawArc(arcRect, -90f, animatedProgress * 360f, false, progressPaint)

        // 5. Center interactive disk
        val diskScale = (1f + engagedFactor * 0.02f) * (if (pressed) 0.985f else 1f)
        canvas.save()
        canvas.scale(diskScale, diskScale, cx, cy)

        if (engagedFactor > 0.02f) {
            diskGlowPaint.alpha = (engagedFactor * DialLook.DISK_GLOW_MAX_ALPHA).toInt()
            canvas.drawCircle(cx, cy, cachedDiskRadius * 1.18f, diskGlowPaint)
        }

        rebuildDiskShader(engaged)
        canvas.drawCircle(cx, cy, cachedDiskRadius, diskFillPaint)

        // Inner bevel rim on idle disk
        if (!engaged) {
            diskRimPaint.strokeWidth = 3f * scale
            canvas.drawCircle(cx, cy, cachedDiskRadius - 2.5f * scale, diskRimPaint)
        }

        diskBorderPaint.strokeWidth = 4f * scale
        diskBorderPaint.color = if (engaged) palette.accentPrimary else palette.borderSubtle
        canvas.drawCircle(cx, cy, cachedDiskRadius, diskBorderPaint)

        shownSideNote?.let {
            sideNotePaint.color = palette.accentInk
            canvas.drawText(it, cx, cy - 122f * scale, sideNotePaint)
        }

        // 6. Center weight number
        weightTextPaint.color = palette.textPrimary
        val weightBaseline = cy + 12f * scale
        canvas.drawText(cachedWeightStr, cx, weightBaseline, weightTextPaint)

        // Tight hitbox scaled to screen coordinates (only active when weight is OFF)
        weightTextHitRect.set(
            cx - cachedNumHalfW * diskScale,
            cy + (weightBaseline - weightTextPaint.textSize * 0.80f - cy) * diskScale,
            cx + cachedNumHalfW * diskScale,
            cy + (weightBaseline + 8f * scale - cy) * diskScale
        )

        // 7. Unit label
        unitLabelPaint.textSize = 20f * scale
        unitLabelPaint.color = ColorMath.withAlpha(palette.textPrimary, DialLook.UNIT_LABEL_ALPHA)
        val unitBaseline = weightBaseline + 38f * scale
        canvas.drawText(cachedUnitLabel, cx, unitBaseline, unitLabelPaint)

        // 8. Status pill ("WEIGHT ON" pulses gently while engaged)
        val pillW = PILL_W * scale
        val pillH = 54f * scale
        val pillTop = unitBaseline + 24f * scale
        pillRect.set(cx - pillW * 0.5f, pillTop, cx + pillW * 0.5f, pillTop + pillH)

        val pillPulseAlpha = if (engaged) {
            needsNextFrame = true
            val phase = (nowMs % 1600L) / 1600.0 * 2.0 * PI
            (DialLook.PILL_PULSE_CENTER + DialLook.PILL_PULSE_AMPLITUDE * sin(phase)).toFloat()
        } else {
            1f
        }

        if (offTonalLook) {
            drawOffTonalBadge(canvas, pillH, scale)
        } else {
            // No theme pack sets the pill's colors: WEIGHT ON is the accent, WEIGHT OFF Classic's dialPillIdle* colors.
            pillBgPaint.color = DialLook.pillFill(palette, engaged, statusUnknown, pillPulseAlpha)
            canvas.drawRoundRect(pillRect, pillH * 0.5f, pillH * 0.5f, pillBgPaint)

            pillBorderPaint.strokeWidth = 2f * scale
            pillBorderPaint.color = DialLook.pillBorder(palette, engaged, statusUnknown)
            canvas.drawRoundRect(pillRect, pillH * 0.5f, pillH * 0.5f, pillBorderPaint)

            pillTextPaint.color = DialLook.pillText(palette, engaged, statusUnknown)
            val pillTextY = pillRect.centerY() - (pillFm.ascent + pillFm.descent) * 0.5f
            canvas.drawText(cachedPillLabel, cx, pillTextY, pillTextPaint)
        }

        canvas.restore()

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }

    /**
     * The off-Tonal look's badge in the pill's place ([pillRect]): a label, not a control (the lifter's accent as
     * a muted fill and ink, never the WEIGHT ON pill's solid pulsing accent), and under it the motor's real state.
     */
    private fun drawOffTonalBadge(canvas: Canvas, pillH: Float, scale: Float) {
        val radius = pillH * 0.5f
        pillBgPaint.color = palette.accentMuted
        canvas.drawRoundRect(pillRect, radius, radius, pillBgPaint)
        pillBorderPaint.strokeWidth = 2f * scale
        pillBorderPaint.color = palette.accentInk
        canvas.drawRoundRect(pillRect, radius, radius, pillBorderPaint)
        pillTextPaint.color = palette.accentInk
        val pillTextY = pillRect.centerY() - (pillFm.ascent + pillFm.descent) * 0.5f
        canvas.drawText(cachedPillLabel, pillRect.centerX(), pillTextY, pillTextPaint)

        motorLinePaint.color = ColorMath.withAlpha(palette.textPrimary, 0.80f)
        canvas.drawText(cachedMotorLine, pillRect.centerX(), pillRect.bottom + 30f * scale, motorLinePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val dist = hypot(event.x - cachedCx, event.y - cachedCy)
        val insideDisk = dist <= cachedDiskRadius * 1.05f
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!insideDisk) return false
                pressed = true
                // Safety-first: only allow keypad tap when weight is OFF (and known to be)!
                downOnWeightNumber = !weightEnabled && !statusUnknown && weightTextHitRect.contains(event.x, event.y)
                downForWeightOff = statusUnknown
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val startedOnNum = downOnWeightNumber
                val startedForWeightOff = downForWeightOff
                pressed = false
                downOnWeightNumber = false
                downForWeightOff = false
                invalidate()
                if (insideDisk) {
                    val editTap = startedOnNum && weightTextHitRect.contains(event.x, event.y)
                    when (dialTapAction(startedForWeightOff, statusUnknown, weightEnabled, editTap, offTonalLook)) {
                        DialTap.WEIGHT_OFF -> onWeightOff?.invoke()
                        DialTap.EDIT_WEIGHT -> onEditWeightClick?.invoke()
                        DialTap.TOGGLE -> onToggleWeight?.invoke()
                    }
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = false
                downOnWeightNumber = false
                downForWeightOff = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private companion object {
        /** The ring's smallest fill, so it never vanishes. */
        const val MIN_PROGRESS = 0.025f
        const val UNKNOWN_WEIGHT = "--"
        const val UNKNOWN_STATUS_LABEL = "STATUS UNKNOWN"
        const val UNKNOWN_STATUS_PILL = "TAP: WEIGHT OFF"
        /** The status pill's width, and the widest its label may be, in dial units (scaled by cachedScale). */
        const val PILL_W = 214f
        const val PILL_TEXT_MAX_W = 186f
        /** The widest the off-Tonal motor line may be, in dial units: inside the disk's lower edge. */
        const val MOTOR_LINE_MAX_W = 250f
        /** The widest the side note may be, in dial units: inside the disk above the number. */
        const val SIDE_NOTE_MAX_W = 280f
    }
}

/**
 * The line under the dial's number: "TARGET LB PER SIDE" / "APPLIED LB PER SIDE". The weight is what each cable
 * pulls (the motor board's base weight is per cable), on two-handed and one-arm moves alike; the LEFT/RIGHT panels
 * show no weight of their own, so the dial says it here. On a Smart Bar move ([bar]) the dial shows the bar's total
 * (twice the per-cable weight, [BarWeight]), so the line says "TARGET LB TOTAL" / "APPLIED LB TOTAL" instead.
 */
internal fun dialUnitLabel(enabled: Boolean, unit: String, bar: Boolean = false): String =
    "${if (enabled) "APPLIED" else "TARGET"} ${BarWeight.unitLabel(unit, bar)}${if (bar) "" else " PER SIDE"}"

/** What a finished tap on the load dial does. */
internal enum class DialTap { WEIGHT_OFF, EDIT_WEIGHT, TOGGLE }

/**
 * The action for a tap that ended inside the dial. With no motor status it is WEIGHT OFF, whatever
 * the last frame said; so is a press that began on "TAP: WEIGHT OFF" when frames came back before
 * it ended, so that press can never engage. [editTap]: it began and ended on the weight number.
 * [offTonal]: the dial shows an off-Tonal move's target, not the motor's weight, so the number isn't the keypad:
 * the tap is the toggle, which the repository refuses there with its message.
 */
internal fun dialTapAction(
    startedForWeightOff: Boolean,
    statusUnknown: Boolean,
    weightEnabled: Boolean,
    editTap: Boolean,
    offTonal: Boolean = false
): DialTap = when {
    startedForWeightOff || statusUnknown -> DialTap.WEIGHT_OFF
    !weightEnabled && editTap && !offTonal -> DialTap.EDIT_WEIGHT
    else -> DialTap.TOGGLE
}
