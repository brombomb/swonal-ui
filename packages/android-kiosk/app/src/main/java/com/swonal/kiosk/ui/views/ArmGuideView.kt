package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.swonal.kiosk.model.ArmGuide
import com.swonal.kiosk.model.ArmGuideArm
import com.swonal.kiosk.model.ArmGuideState
import com.swonal.kiosk.model.ArmGuideVisibility
import com.swonal.kiosk.model.ArmPartStatus
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * One arm's setup guide, in the empty space outside its cable bar: a dot per rotation that locks, angle step and
 * height notch. The lit dots are where the exercise wants the arm, the pointer is where the arm is; both turn
 * green once they meet. A hollow pointer is an unlocked arm. With no exercise no dot is lit, and the pointer is plain.
 *
 * It runs from just below the row above the dial to the weight buttons, draws straight on the background,
 * takes no touches and never reaches the load dial.
 * [com.swonal.kiosk.model.ArmGuideVisibility] decides when it is up.
 */
class ArmGuideView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** The left arm's guide; the right arm's is its mirror image. */
    var isLeft: Boolean = true

    /** Room beside the cable bar in px: a bigger dial leaves less, and the guide shrinks to fit. */
    var availableWidth: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private var palette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    private var state: ArmGuideState? = null
    private var phase = ArmGuideVisibility.Phase.HIDDEN
    private var moving = false

    private val density = context.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.8f
    }
    // Unhinted: the canvas is scaled, so hinting at the design size would space the letters unevenly
    private val label = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = SwonalFonts.interSemiBold(context)
        letterSpacing = 0.05f
        textSize = 11.3f
    }
    private val pointer = Path()
    private val hideWhenFaded = Runnable { if (phase == ArmGuideVisibility.Phase.SET) visibility = INVISIBLE }

    fun applyPalette(newPalette: SwonalPalette) {
        palette = newPalette
        invalidate()
    }

    /** [armMoving]: draw this arm even if the exercise doesn't use it. */
    fun update(newState: ArmGuideState, armMoving: Boolean) {
        if (newState == state && armMoving == moving) return
        state = newState
        moving = armMoving
        contentDescription = ArmGuide.describe(newState, isLeft, armMoving)
        invalidate()
    }

    /** Fades in when an arm moves or has to, and out once it is set; weight on hides it at once. */
    fun show(newPhase: ArmGuideVisibility.Phase) {
        if (newPhase == phase) return
        phase = newPhase
        animate().cancel()
        when (newPhase) {
            ArmGuideVisibility.Phase.HIDDEN -> visibility = INVISIBLE
            ArmGuideVisibility.Phase.SHOWN -> {
                if (visibility != VISIBLE) alpha = 0f
                visibility = VISIBLE
                animate().alpha(1f).setStartDelay(0L).setDuration(FADE_IN_MS)
            }
            ArmGuideVisibility.Phase.SET ->
                animate().alpha(0f).setStartDelay(SET_HOLD_MS).setDuration(FADE_OUT_MS).withEndAction(hideWhenFaded)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val s = state ?: return
        val arm = if (isLeft) s.left else s.right
        if (!(arm.used || moving) || width <= 0 || height <= 0) return
        val room = if (availableWidth > 0) min(availableWidth, width) else width
        // Everything below is in design units (1 = 1dp at full size), scaled to the space there is.
        val scale = fitScale(room.toFloat(), height.toFloat(), density)
        canvas.save()
        canvas.translate(if (isLeft) 0f else width - DESIGN_W * scale, topOffset(height.toFloat(), scale, density))
        canvas.scale(scale, scale)
        drawRotation(canvas, s, arm)
        drawAngle(canvas, s, arm)
        drawHeight(canvas, s, arm)
        canvas.restore()
    }

    /**
     * Seen from above, the wall at the top: 2 is nearest the wall, 6 swings furthest out. A stored arm (1) is on
     * none of them: no pointer.
     */
    private fun drawRotation(canvas: Canvas, s: ArmGuideState, arm: ArmGuideArm) {
        drawLabel(canvas, "ROTATION", 10.5f, arm.rotationStatus)
        for (n in ArmPositionSets.ROTATION_LOCKS) {
            val a = rotationAngle(n)
            drawDot(canvas, arcX(ROT_CX, ROT_R, a), arcY(ROT_CY, ROT_R, a), n in s.rotations, arm.rotationStatus)
        }
        if (arm.stored) {
            drawWarning(canvas, "UNLATCHED", 104f)
            return
        }
        val a = rotationAngle(arm.rotation)
        drawPointer(canvas, arcX(ROT_CX, ROT_R, a), arcY(ROT_CY, ROT_R, a), a, arm.rotationStatus, arm.unlocked)
    }

    /** Seen from the front: 5 (up) at the top, 1 (down) at the bottom, folded just below it. */
    private fun drawAngle(canvas: Canvas, s: ArmGuideState, arm: ArmGuideArm) {
        drawLabel(canvas, "ANGLE", 126f, arm.angleStatus)
        for (n in 1..ANGLES) {
            val a = tiltAngle(n)
            drawDot(canvas, arcX(ANG_CX, ANG_R, a), arcY(ANG_CY, ANG_R, a), n in s.angles, arm.angleStatus)
        }
        val a = tiltAngle(arm.angle)
        drawPointer(canvas, arcX(ANG_CX, ANG_R, a), arcY(ANG_CY, ANG_R, a), a, arm.angleStatus, arm.unlocked)
    }

    private fun drawHeight(canvas: Canvas, s: ArmGuideState, arm: ArmGuideArm) {
        drawLabel(canvas, "HEIGHT", 252f, arm.heightStatus)
        val step = (RAIL_BOTTOM - RAIL_TOP) / (s.railTop - 1)
        for (n in 1..s.railTop) drawDot(canvas, RAIL_X, RAIL_BOTTOM - (n - 1) * step, n in s.heights, arm.heightStatus)
        val y = RAIL_BOTTOM - (arm.height.coerceIn(1, s.railTop) - 1) * step
        drawPointer(canvas, RAIL_X, y, 180f, arm.heightStatus, arm.unlocked)
        if (arm.needsLock) drawWarning(canvas, "LOCK ARM", DESIGN_H - 3f)
    }

    private fun drawLabel(canvas: Canvas, text: String, y: Float, status: ArmPartStatus) {
        label.color = if (status == ArmPartStatus.IN_SET) setColor() else ColorMath.withAlpha(palette.textPrimary, 0.72f)
        canvas.drawText(text, side(LABEL_X), y, label)
    }

    private fun drawWarning(canvas: Canvas, text: String, y: Float) {
        label.color = adjustColor()
        canvas.drawText(text, side(LABEL_X), y, label)
    }

    private fun drawDot(canvas: Canvas, x: Float, y: Float, target: Boolean, status: ArmPartStatus) {
        val lit = target && status != ArmPartStatus.IDLE
        fill.color = when {
            !lit -> ColorMath.withAlpha(palette.textPrimary, 0.28f)
            status == ArmPartStatus.IN_SET -> setColor()
            else -> palette.accentInk
        }
        canvas.drawCircle(side(x), y, if (lit) 5.6f else 3.9f, fill)
    }

    /** A triangle inside the arc, its tip aimed along [angle] at the dot at ([x], [y]). */
    private fun drawPointer(canvas: Canvas, x: Float, y: Float, angle: Float, status: ArmPartStatus, hollow: Boolean) {
        val a = Math.toRadians(angle.toDouble())
        val dx = cos(a).toFloat()
        val dy = sin(a).toFloat()
        val tipX = x - dx * POINTER_GAP
        val tipY = y - dy * POINTER_GAP
        val baseX = tipX - dx * POINTER_LEN
        val baseY = tipY - dy * POINTER_LEN
        pointer.rewind()
        pointer.moveTo(side(tipX), tipY)
        pointer.lineTo(side(baseX - dy * POINTER_HALF_W), baseY + dx * POINTER_HALF_W)
        pointer.lineTo(side(baseX + dy * POINTER_HALF_W), baseY - dx * POINTER_HALF_W)
        pointer.close()
        val color = when {
            status == ArmPartStatus.IDLE -> palette.textPrimary
            status == ArmPartStatus.IN_SET && !hollow -> setColor()
            else -> adjustColor()
        }
        stroke.color = color
        canvas.drawPath(pointer, stroke)
        if (!hollow) {
            fill.color = color
            canvas.drawPath(pointer, fill)
        }
    }

    /** Geometry is written for the left arm; the right arm mirrors x. */
    private fun side(x: Float) = if (isLeft) x else DESIGN_W - x

    private fun setColor() = if (palette.isDark) 0xFF34D399.toInt() else 0xFF059669.toInt()
    private fun adjustColor() = if (palette.isDark) 0xFFFBBF24.toInt() else 0xFFD97706.toInt()

    companion object {
        /** Size at full scale, in dp. */
        const val DESIGN_W = 78f
        const val DESIGN_H = 427f

        /** Clear space kept above the guide, in dp: a short dial (program strip showing) leaves none of its own. */
        internal const val TOP_GAP = 16f

        private const val ANGLES = 5
        private const val LABEL_X = 37f
        private const val ROT_CX = 59f
        private const val ROT_CY = 27f
        private const val ROT_R = 54f
        private const val ANG_CX = 62f
        private const val ANG_CY = 182f
        private const val ANG_R = 47f
        private const val RAIL_X = 27f
        private const val RAIL_TOP = 269f
        private const val RAIL_BOTTOM = 401f
        private const val POINTER_GAP = 11.5f
        private const val POINTER_LEN = 13f
        private const val POINTER_HALF_W = 4.6f

        private const val FADE_IN_MS = 250L
        private const val SET_HOLD_MS = 1000L
        private const val FADE_OUT_MS = 500L

        /** Pixels per design unit in [room] x [height] px: full size, or less to fit below [TOP_GAP]. */
        internal fun fitScale(room: Float, height: Float, density: Float): Float =
            min(density, min(room / DESIGN_W, (height - TOP_GAP * density) / DESIGN_H)).coerceAtLeast(0f)

        /** Px above the guide: centered in the height, never closer to the top than [TOP_GAP]. */
        internal fun topOffset(height: Float, scale: Float, density: Float): Float =
            max(TOP_GAP * density, (height - DESIGN_H * scale) * 0.5f)

        /** Canvas angle (clockwise from +x) of [rotation]; readings past 6 stay on the arc. */
        internal fun rotationAngle(rotation: Int): Float =
            176f - (rotation.coerceIn(ArmPositionSets.ROTATION_LOCKS) - 2) * 23f

        /** Canvas angle of arm step [angle]: 0 (folded) sits one step below 1 (down). */
        internal fun tiltAngle(angle: Int): Float = 180f - (3 - angle.coerceIn(0, ANGLES)) * 26f

        internal fun arcX(cx: Float, r: Float, angle: Float) = cx + r * cos(Math.toRadians(angle.toDouble())).toFloat()
        internal fun arcY(cy: Float, r: Float, angle: Float) = cy + r * sin(Math.toRadians(angle.toDouble())).toFloat()
    }
}
