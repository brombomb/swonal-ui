package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import com.swonal.kiosk.model.ArmDiagramArm
import com.swonal.kiosk.model.ArmPartStatus
import com.swonal.kiosk.model.ArmSetupDiagram
import com.swonal.kiosk.model.ArmSetupDiagramState
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import kotlin.math.cos
import kotlin.math.sin

/**
 * Arm-setup diagram for the workout screen's setup card: a front view of the tower's two rails (carriage dot at the
 * arm's height, the arm tilted at its angle) in the middle, and on each arm's side a top-down rotation
 * fan with that arm's live numbers under it. Drawn at [DESIGN_W_DP] x [DESIGN_H_DP] and scaled up to fit a larger view.
 * Target = faint ghost, live arm = solid; each part is green inside the exercise's allowed set, amber
 * when not yet. All state and geometry come from [com.swonal.kiosk.model.ArmSetupDiagram]; this view
 * only draws it.
 */
class ArmSetupDiagramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var palette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    private var state: ArmSetupDiagramState? = null

    private val density = context.resources.displayMetrics.density
    /** How much larger than the design size the drawing is (set in onSizeChanged, never below 1). */
    private var drawScale = 1f
    private fun dp(v: Float) = v * density * drawScale
    private fun sp(v: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics) * drawScale

    // Layout (set in onSizeChanged)
    private var railLeftX = 0f
    private var railRightX = 0f
    private var railTopY = 0f
    private var railBottomY = 0f
    private var armLength = 0f
    private var wallY = 0f
    private var fanRadius = 0f
    private var fanLeftX = 0f
    private var fanRightX = 0f
    private var panelLeftCx = 0f
    private var panelRightCx = 0f
    private var headerY = 0f
    private var headerMaxWidth = 0f
    private var sideLabelY = 0f
    private var numbersY = 0f
    private val towerRect = RectF()
    private val arcRect = RectF()

    private var headerText: String = ""
    /** [headerText] shrunk (down to [HEADER_MIN_SP]) and then ellipsized to clear the info icon. */
    private var headerShown: CharSequence = ""

    private val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = SwonalFonts.monoExtraBold(context)
        fontFeatureSettings = "tnum"
        letterSpacing = 0.04f
    }
    private val sidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = SwonalFonts.monoBold(context)
        letterSpacing = 0.08f
    }
    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = SwonalFonts.monoExtraBold(context)
        fontFeatureSettings = "tnum"
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    fun applyPalette(newPalette: SwonalPalette) {
        palette = newPalette
        invalidate()
    }

    fun update(newState: ArmSetupDiagramState) {
        if (newState == state) return
        state = newState
        headerText = ArmSetupDiagram.headerText(newState, diagramShown = true)
        contentDescription = describe(newState)
        fitHeader()
        invalidate()
    }

    /** Long gapped targets ("H1,3,5,7 R2,4,6 A1,3,5") shrink first, then ellipsize, never under the icon. */
    private fun fitHeader() {
        if (headerMaxWidth <= 0f) return
        headerPaint.textSize = sp(HEADER_SP)
        val full = headerPaint.measureText(headerText)
        if (full > headerMaxWidth) {
            headerPaint.textSize = (sp(HEADER_SP) * headerMaxWidth / full).coerceAtLeast(sp(HEADER_MIN_SP))
        }
        headerShown = TextUtils.ellipsize(headerText, headerPaint, headerMaxWidth, TextUtils.TruncateAt.END)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        val cx = wf * 0.5f
        drawScale = minOf(wf / (DESIGN_W_DP * density), hf / (DESIGN_H_DP * density)).coerceIn(1f, MAX_DRAW_SCALE)
        sidePaint.textSize = sp(9.5f)
        numberPaint.textSize = sp(12f)
        headerY = dp(10f)
        // Centred header must clear the info icon (22dp) at the top right on both sides.
        headerMaxWidth = wf - dp(52f)
        armLength = dp(21f).coerceAtMost(wf * 0.10f)

        // Front view in the middle: two rails, room above the top notch for an arm pointing up and
        // below the bottom notch for one pointing down.
        val railHalfGap = dp(19f).coerceAtMost(wf * 0.09f)
        railLeftX = cx - railHalfGap
        railRightX = cx + railHalfGap
        railTopY = headerY + dp(6f) + armLength * 0.72f
        railBottomY = (hf - armLength * 0.81f - dp(6f)).coerceAtLeast(railTopY + dp(24f))
        towerRect.set(railLeftX + dp(5f), railTopY - dp(5f), railRightX - dp(5f), railBottomY + dp(5f))

        // A side panel per arm, outside the reach of an arm pointing straight out: fan, label, numbers.
        val panelW = (railLeftX - armLength - dp(3f)).coerceAtLeast(dp(40f))
        panelLeftCx = panelW * 0.5f
        panelRightCx = wf - panelW * 0.5f
        fanRadius = dp(17f).coerceAtMost(panelW * 0.26f)
        // The fan faces outward: it reaches R+3dp outward and ~6dp inward (wall stub): centre that span in the panel.
        val fanShift = (fanRadius + dp(3f) - dp(6f)) * 0.5f
        fanLeftX = panelLeftCx + fanShift
        fanRightX = panelRightCx - fanShift
        wallY = headerY + dp(22f)
        numbersY = hf - dp(10f)
        sideLabelY = if (ArmSetupDiagram.shouldShowNumericLabels(diagramShown = true)) {
            numbersY - dp(15f)
        } else {
            hf - dp(12f)
        }
        fitHeader()
    }

    override fun onDraw(canvas: Canvas) {
        val s = state ?: return
        if (armLength <= 0f) return
        val p = palette
        val hasTarget = s.target != null

        // Tower body between the rails (faint), so the front view reads as the machine.
        fillPaint.color = ColorMath.withAlpha(p.textPrimary, if (p.isDark) 0.05f else 0.06f)
        canvas.drawRoundRect(towerRect, dp(6f), dp(6f), fillPaint)

        headerPaint.color = when {
            !hasTarget -> p.textMuted
            s.allMatched -> partColor(ArmPartStatus.IN_SET)
            else -> ColorMath.withAlpha(p.textPrimary, 0.82f)
        }
        canvas.drawText(headerShown, 0, headerShown.length, width * 0.5f, headerY, headerPaint)

        drawArm(canvas, s, s.left, railLeftX, isLeft = true)
        drawArm(canvas, s, s.right, railRightX, isLeft = false)
    }

    private fun drawArm(canvas: Canvas, s: ArmSetupDiagramState, arm: ArmDiagramArm, railX: Float, isLeft: Boolean) {
        val p = palette
        val dim = if (arm.used) 1f else 0.32f
        val ghost = ColorMath.withAlpha(p.textPrimary, (if (p.isDark) 0.22f else 0.20f) * dim)
        val ghostFaint = ColorMath.withAlpha(p.textPrimary, (if (p.isDark) 0.09f else 0.08f) * dim)
        val railSpan = railBottomY - railTopY
        fun yFor(fraction: Float) = railBottomY - fraction * railSpan

        // Rail + one tick per notch.
        strokePaint.color = ColorMath.withAlpha(p.textMuted, 0.55f * dim)
        strokePaint.strokeWidth = dp(3f)
        canvas.drawLine(railX, railTopY, railX, railBottomY, strokePaint)
        strokePaint.strokeWidth = dp(1f)
        val notches = s.railTop
        for (n in 1..notches) {
            val y = yFor((n - 1).toFloat() / (notches - 1))
            canvas.drawLine(railX - dp(3.5f), y, railX + dp(3.5f), y, strokePaint)
        }

        val t = s.target
        if (t != null && arm.used) {
            // Allowed heights: faint bars across the rail.
            strokePaint.color = ghost
            strokePaint.strokeWidth = dp(4f)
            for (f in t.heightFractions) {
                val y = yFor(f)
                canvas.drawLine(railX - dp(8f), y, railX + dp(8f), y, strokePaint)
            }
            // Ghost arm at the recommended height + angle, faint wedge over the allowed angles.
            val gy = yFor(t.recommendedHeightFraction)
            val minA = t.angleDegs.minOrNull() ?: t.recommendedAngleDeg
            val maxA = t.angleDegs.maxOrNull() ?: t.recommendedAngleDeg
            if (maxA > minA) {
                fillPaint.color = ghostFaint
                arcRect.set(railX - armLength, gy - armLength, railX + armLength, gy + armLength)
                val start = if (isLeft) 90f + minA else 90f - maxA
                canvas.drawArc(arcRect, start, maxA - minA, true, fillPaint)
            }
            strokePaint.color = ghost
            strokePaint.strokeWidth = dp(8f)
            drawRay(canvas, railX, gy, frontAngle(t.recommendedAngleDeg, isLeft), armLength)
        }

        // Live arm: tilt line coloured by angle, carriage dot coloured by height.
        val cy = yFor(arm.heightFraction)
        strokePaint.color = ColorMath.withAlpha(partColor(arm.angleStatus), dim)
        strokePaint.strokeWidth = dp(6.5f)
        val len = if (arm.folded) armLength * 0.55f else armLength
        drawRay(canvas, railX, cy, frontAngle(arm.angleDeg, isLeft), len)
        drawCarriage(canvas, railX, cy, arm.heightStatus, hollow = arm.heightBetween || arm.unlocked, dim = dim)

        val fx = if (isLeft) fanLeftX else fanRightX
        // Top-down rotation fan on the arm's side: wall line, latch dots, allowed latches, live swing.
        strokePaint.color = ColorMath.withAlpha(p.textMuted, 0.55f * dim)
        strokePaint.strokeWidth = dp(2f)
        val outward = if (isLeft) -1f else 1f
        canvas.drawLine(fx - outward * dp(6f), wallY, fx + outward * (fanRadius + dp(4f)), wallY, strokePaint)
        fillPaint.color = ghostFaint
        arcRect.set(fx - fanRadius, wallY - fanRadius, fx + fanRadius, wallY + fanRadius)
        // Swing range 0..115 deg, from the outward wall direction down (see fanAngle).
        canvas.drawArc(arcRect, if (isLeft) 65f else 0f, 115f, true, fillPaint)
        fillPaint.color = ColorMath.withAlpha(p.textMuted, 0.7f * dim)
        for (r in 1..6) {
            val a = Math.toRadians(fanAngle(ArmSetupDiagram.rotationDegrees(r), isLeft).toDouble())
            canvas.drawCircle(
                fx + (fanRadius * cos(a)).toFloat(),
                wallY + (fanRadius * sin(a)).toFloat(),
                dp(1.6f),
                fillPaint
            )
        }
        if (t != null && arm.used) {
            strokePaint.color = ghost
            strokePaint.strokeWidth = dp(6f)
            for (deg in t.rotationDegs) drawRay(canvas, fx, wallY, fanAngle(deg, isLeft), fanRadius)
        }
        val swingAlpha = if (arm.rotationBetween) 0.5f else 1f
        strokePaint.color = ColorMath.withAlpha(partColor(arm.rotationStatus), dim * swingAlpha)
        strokePaint.strokeWidth = dp(4.5f)
        drawRay(canvas, fx, wallY, fanAngle(arm.rotationDeg, isLeft), fanRadius)
        fillPaint.color = ColorMath.withAlpha(p.textPrimary, 0.8f * dim)
        canvas.drawCircle(fx, wallY, dp(2.5f), fillPaint)

        drawLabels(canvas, arm, isLeft, dim)
    }

    /** Side label centred in the arm's side panel; H/R/A numeric codes stay hidden when the diagram is shown. */
    private fun drawLabels(canvas: Canvas, arm: ArmDiagramArm, isLeft: Boolean, dim: Float) {
        val p = palette
        val cx = if (isLeft) panelLeftCx else panelRightCx
        val side = if (isLeft) "L" else "R"
        val (sideText, sideColor) = when {
            !arm.used -> "$side IDLE" to p.textMuted
            arm.unlocked -> "$side UNLOCKED" to partColor(ArmPartStatus.ADJUST)
            arm.matched -> "$side SET" to partColor(ArmPartStatus.IN_SET)
            else -> side to p.textMuted
        }
        sidePaint.color = ColorMath.withAlpha(sideColor, if (arm.used) 1f else 0.7f)
        sidePaint.textAlign = Paint.Align.CENTER
        canvas.drawText(sideText, cx, sideLabelY, sidePaint)

        if (!ArmSetupDiagram.shouldShowNumericLabels(diagramShown = true)) return

        val h = "H${arm.height}"
        val r = "R${arm.rotation}"
        val a = "A${arm.angle}"
        val gap = numberPaint.measureText(" ")
        val total = numberPaint.measureText(h) + numberPaint.measureText(r) + numberPaint.measureText(a) + gap * 2
        numberPaint.textAlign = Paint.Align.LEFT
        var x = cx - total * 0.5f
        for ((text, status) in arrayOf(h to arm.heightStatus, r to arm.rotationStatus, a to arm.angleStatus)) {
            numberPaint.color = ColorMath.withAlpha(numberColor(status), if (arm.used) 1f else 0.55f)
            canvas.drawText(text, x, numbersY, numberPaint)
            x += numberPaint.measureText(text) + gap
        }
    }

    private fun drawCarriage(canvas: Canvas, x: Float, y: Float, status: ArmPartStatus, hollow: Boolean, dim: Float) {
        val color = ColorMath.withAlpha(partColor(status), dim)
        if (hollow) {
            strokePaint.color = color
            strokePaint.strokeWidth = dp(2.5f)
            canvas.drawCircle(x, y, dp(6.5f), strokePaint)
        } else {
            fillPaint.color = color
            canvas.drawCircle(x, y, dp(7.5f), fillPaint)
        }
    }

    private fun drawRay(canvas: Canvas, x: Float, y: Float, angleDeg: Float, length: Float) {
        val a = Math.toRadians(angleDeg.toDouble())
        canvas.drawLine(x, y, x + (length * cos(a)).toFloat(), y + (length * sin(a)).toFloat(), strokePaint)
    }

    /** Canvas angle (clockwise from +x) of an arm tilted [tiltDeg] from straight down, pointing outward. */
    private fun frontAngle(tiltDeg: Float, isLeft: Boolean) = if (isLeft) 90f + tiltDeg else 90f - tiltDeg

    /** Canvas angle of a swing [swingDeg] away from the wall (0 = stowed, along the wall toward the outside). */
    private fun fanAngle(swingDeg: Float, isLeft: Boolean) = ArmSetupDiagram.fanCanvasAngle(swingDeg, isLeft)

    private fun partColor(status: ArmPartStatus): Int = when (status) {
        ArmPartStatus.IN_SET -> if (palette.isDark) 0xFF34D399.toInt() else 0xFF059669.toInt()
        ArmPartStatus.ADJUST -> if (palette.isDark) 0xFFFBBF24.toInt() else 0xFFD97706.toInt()
        ArmPartStatus.NEUTRAL -> palette.textMuted
    }

    private fun numberColor(status: ArmPartStatus): Int =
        if (status == ArmPartStatus.NEUTRAL) palette.textPrimary else partColor(status)

    private companion object {
        const val DESIGN_W_DP = 228f
        const val DESIGN_H_DP = 90f
        const val MAX_DRAW_SCALE = 1.6f
        const val HEADER_SP = 10.5f
        const val HEADER_MIN_SP = 8.5f
    }

    private fun describe(s: ArmSetupDiagramState): String = buildString {
        append("Arm setup. ")
        append(s.target?.let { "Target ${it.text}. " } ?: "No movement selected. ")
        for ((name, arm) in listOf("Left" to s.left, "Right" to s.right)) {
            append("$name ${arm.label}")
            when {
                !arm.used -> append(", idle")
                arm.unlocked -> append(", unlocked")
                arm.matched -> append(", set")
                s.target != null -> {
                    val off = listOfNotNull(
                        "height".takeIf { arm.heightStatus == ArmPartStatus.ADJUST },
                        "rotation".takeIf { arm.rotationStatus == ArmPartStatus.ADJUST },
                        "angle".takeIf { arm.angleStatus == ArmPartStatus.ADJUST }
                    )
                    if (off.isNotEmpty()) append(", adjust ${off.joinToString(" and ")}")
                }
            }
            append(". ")
        }
    }.trim()
}
