package com.swonal.kiosk.ui.look

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.ColorUtils
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.OffTonal
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.theme.SwonalFonts
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * The new look's load dial: the centre turns the weight on and off, the ring is a wheel for the weight.
 *
 * - Weight on, or its status unknown: a finger touching the dial anywhere turns the weight OFF, at once.
 * - Weight off: only a tap that starts and ends on the centre asks for it on. The ring only ever sets the weight, once,
 *   as the finger lifts, and does nothing once the weight is on.
 * - It keeps looking on until telemetry says it is off. Warning colors only when the status is unknown.
 *
 * It never moves or changes size. Balance shows as a mark on a short curve just outside the ring.
 */
internal class LookDialView(ctx: Context, private val s: Float, private var c: LookColors) : View(ctx) {
    var onToggle: (() -> Unit)? = null
    var onWeightOff: (() -> Unit)? = null
    /** The weight shown was held: type it instead. */
    var onType: (() -> Unit)? = null
    /** The ring was let go on this weight, per arm; true when it was read as a bar's total. */
    var onPick: ((Double, Boolean) -> Unit)? = null

    private var on = false
    private var unknown = false
    private var offTonal: OffTonal.DialTarget? = null
    private var targetLb = 25.0
    private var appliedLb = 0.0
    private var unit = "LB"
    private var bar = false
    private var limits = WeightLimits.MACHINE_DEFAULT
    private var balance = Float.NaN

    private var number = ""
    private var label = ""
    private var action = ""
    private var progress = 0f

    private var drag: RingDrag? = null
    private var picked: Double? = null
    private var pickedAtMs = 0L
    private var centerPress = false
    private var pressed = false
    private var offAtMs = 0L

    private val mid = SIZE / 2f
    private val ringRect = RectF(mid - RING_R, mid - RING_R, mid + RING_R, mid + RING_R)
    private val arcRect = RectF(mid - ARC_R, mid - ARC_R, mid + ARC_R, mid + ARC_R)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val words = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply { textAlign = Paint.Align.CENTER }
    private var diskOn: Shader? = null
    private var diskOff: Shader? = null
    private var ringOn: Shader? = null
    private var glowOn: Shader? = null
    private val black = SwonalFonts.interExtraBold(ctx)
    private val bold = SwonalFonts.interBold(ctx)
    private val regular = SwonalFonts.interRegular(ctx)
    private val typeWeight = Runnable {
        if (centerPress && !on && !unknown && offTonal == null) {
            centerPress = false
            pressed = false
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            invalidate()
            onType?.invoke()
        }
    }

    init {
        isClickable = true
        isFocusable = true
        setColors(c)
        relabel()
    }

    fun setColors(next: LookColors) {
        c = next
        val light = ColorUtils.blendARGB(c.accent, 0xFFFFFFFF.toInt(), 0.35f)
        val deep = ColorUtils.blendARGB(c.accent, 0xFF000000.toInt(), 0.15f)
        val top = ColorUtils.blendARGB(c.bottom, c.text, if (c.dark) 0.16f else 0.02f)
        val low = ColorUtils.blendARGB(c.bottom, c.text, if (c.dark) 0.07f else 0.08f)
        val y = mid - DISK_R / 2f
        diskOn = RadialGradient(mid, y, DISK_R * 1.6f, light, deep, Shader.TileMode.CLAMP)
        diskOff = RadialGradient(mid, y, DISK_R * 1.6f, top, low, Shader.TileMode.CLAMP)
        ringOn = LinearGradient(0f, mid - RING_R, 0f, mid + RING_R, light, deep, Shader.TileMode.CLAMP)
        glowOn = RadialGradient(
            mid, mid, DISK_R + 28f,
            intArrayOf(ColorUtils.setAlphaComponent(c.accent, 150), ColorUtils.setAlphaComponent(c.accent, 150), ColorUtils.setAlphaComponent(c.accent, 0)),
            floatArrayOf(0f, DISK_R / (DISK_R + 28f), 1f), Shader.TileMode.CLAMP
        )
        invalidate()
    }

    fun update(weightOn: Boolean, targetPerArmLb: Double, appliedPerArmLb: Double, unit: String, bar: Boolean, limits: WeightLimits) {
        if (on && !weightOn) offAtMs = SystemClock.uptimeMillis()
        // Never a weight turned to on another move or in another unit.
        if (weightOn || bar != this.bar || unit != this.unit) drag = null
        val waited = picked != null && SystemClock.uptimeMillis() - pickedAtMs > PICK_WAIT_MS
        if (weightOn || waited || targetPerArmLb != targetLb) picked = null
        val shown = if (weightOn) appliedPerArmLb else targetPerArmLb
        val old = if (on) appliedLb else targetLb
        val same = weightOn == on && shown == old && unit == this.unit && bar == this.bar && limits == this.limits && !waited
        on = weightOn
        targetLb = targetPerArmLb
        appliedLb = appliedPerArmLb
        this.unit = unit
        this.bar = bar
        this.limits = limits
        if (!same) relabel()
    }

    /** The lifter or the exercise changed: a weight being turned to was for the one before. */
    fun dropDrag() {
        if (drag == null && picked == null) return
        drag = null
        picked = null
        relabel()
    }

    fun setUnknown(next: Boolean) {
        if (next == unknown) return
        unknown = next
        if (next) drag = null
        relabel()
    }

    fun setOffTonal(next: OffTonal.DialTarget?) {
        if (next == offTonal) return
        offTonal = next
        relabel()
    }

    /** Which arm is ahead, -1 (left) to 1 (right); NaN hides the curve. */
    fun setBalance(next: Float) {
        if (next.isNaN() && balance.isNaN() || kotlin.math.abs(next - balance) < 0.01f) return
        balance = next
        invalidate()
    }

    private fun shownMax(): Double =
        Units.formatDisplayWeight(BarWeight.shownLb(BarWeight.perArmLimits(limits, bar).maxLb, bar), unit)

    private fun relabel() {
        val off = offTonal.takeIf { !on && !unknown }
        val dragged = drag?.takeIf { it.moved }?.value ?: picked
        val lb = if (on) appliedLb else targetLb
        number = when {
            unknown -> "--"
            off != null -> off.value
            dragged != null -> trim(dragged)
            else -> Units.formatDialWeightString(BarWeight.shownLb(lb, bar), unit, exact = on)
        }
        val u = if (Units.isKg(unit)) "kg" else "lb"
        label = when {
            unknown -> "No word from the motor"
            off != null -> off.label.lowercase()
            bar -> "$u total"
            else -> "$u per arm"
        }
        action = when {
            unknown -> "Tap: weight off"
            on -> "Tap to turn off"
            off != null -> "Off the Tonal"
            else -> "Tap to turn on"
        }
        val top = shownMax().coerceAtLeast(1.0)
        val value = dragged ?: Units.formatDisplayWeight(BarWeight.shownLb(lb, bar), unit, exact = on)
        progress = if (unknown || off != null) 0f else (value / top).coerceIn(0.0, 1.0).toFloat()
        contentDescription = "$number $label. Weight ${if (unknown) "status unknown" else if (on) "on" else "off"}. $action"
        invalidate()
    }

    private fun trim(v: Double): String = String.format(java.util.Locale.US, "%.1f", v).removeSuffix(".0")

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.scale(s, s)
        ring.shader = null
        ring.strokeWidth = 14f
        ring.color = c.over(0.07f)
        canvas.drawCircle(mid, mid, RING_R, ring)
        val sweep = 360f * progress
        if (sweep > 0f) {
            ring.shader = if (on) ringOn else null
            ring.color = if (on) c.accent else ColorUtils.blendARGB(c.muted, c.bottom, 0.35f)
            canvas.drawArc(ringRect, -90f, sweep, false, ring)
            ring.shader = null
        }
        if (on && !unknown) {
            glow.shader = glowOn
            canvas.drawCircle(mid, mid, DISK_R + 28f, glow)
        }
        val r = if (pressed) DISK_R - 2f else DISK_R
        fill.shader = if (on && !unknown) diskOn else diskOff
        canvas.drawCircle(mid, mid, r, fill)
        fill.shader = null
        ring.strokeWidth = if (unknown) 3f else 1.5f
        ring.color = if (unknown) c.p.warningText else if (on) c.over(0.5f) else c.over(0.26f)
        canvas.drawCircle(mid, mid, r, ring)

        val ink = if (on && !unknown) c.onAccent else c.text
        words.color = ink
        words.typeface = black
        words.textSize = if (number.length >= 5) 44f else if (number.length == 4) 52f else 64f
        words.letterSpacing = -0.03f
        canvas.drawText(number, mid, mid + 12f, words)
        words.letterSpacing = 0f
        words.typeface = regular
        words.textSize = if (label.length > 14) 10.5f else 12.5f
        words.alpha = 195
        canvas.drawText(label, mid, mid + 30f, words)
        words.typeface = bold
        words.textSize = 13.5f
        words.color = if (unknown) c.p.warningText else if (on) c.onAccent else c.soft
        canvas.drawText(action, mid, mid + 51f, words)

        if (!on && !unknown && offTonal == null) {
            val a = Math.toRadians((sweep - 90f).toDouble())
            val x = mid + RING_R * cos(a).toFloat()
            val y = mid + RING_R * sin(a).toFloat()
            fill.color = c.bottom
            canvas.drawCircle(x, y, 17f, fill)
            fill.color = if (c.dark) c.text else c.accentInk
            canvas.drawCircle(x, y, if (drag?.moved == true) 15f else 13f, fill)
        }
        if (on && !balance.isNaN()) drawBalance(canvas)
        canvas.restore()
    }

    private fun drawBalance(canvas: Canvas) {
        ring.strokeWidth = 7f
        ring.color = c.over(0.14f)
        canvas.drawArc(arcRect, -90f - ARC_HALF, ARC_HALF * 2f, false, ring)
        ring.color = c.over(0.34f)
        canvas.drawArc(arcRect, -95f, 10f, false, ring)
        fill.color = c.bottom
        val a = balance.coerceIn(-1f, 1f) * ARC_HALF
        canvas.drawCircle(onArc(a), arcY(a), 9.5f, fill)
        fill.color = c.text
        canvas.drawCircle(onArc(a), arcY(a), 6.5f, fill)
        words.typeface = bold
        words.textSize = 13f
        words.color = c.left
        canvas.drawText("L", onArc(-LETTER), arcY(-LETTER) + 5f, words)
        words.color = c.right
        canvas.drawText("R", onArc(LETTER), arcY(LETTER) + 5f, words)
    }

    private fun onArc(deg: Float) = mid + ARC_R * sin(Math.toRadians(deg.toDouble())).toFloat()
    private fun arcY(deg: Float) = mid - ARC_R * cos(Math.toRadians(deg.toDouble())).toFloat()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val dx = event.x / s - mid
        val dy = event.y / s - mid
        val dist = hypot(dx, dy)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (DialTouch.zone(dist) == DialZone.OUTSIDE) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                if (DialTouch.offOnTouch(dist, on, unknown)) {
                    offAtMs = SystemClock.uptimeMillis()
                    pressed = true
                    centerPress = false
                    invalidate()
                    // WEIGHT OFF, never a toggle: a reading that came late can't make this turn it on.
                    onWeightOff?.invoke()
                    return true
                }
                when (DialTouch.zone(dist)) {
                    DialZone.CENTER -> {
                        centerPress = true
                        pressed = true
                        removeCallbacks(typeWeight)
                        postDelayed(typeWeight, HOLD_MS)
                    }
                    DialZone.RING -> if (offTonal == null) {
                        val range = BarWeight.perArmLimits(limits, bar)
                        drag = RingDrag(
                            startShown = Units.formatDisplayWeight(BarWeight.shownLb(targetLb, bar), unit),
                            min = Units.formatDisplayWeight(BarWeight.shownLb(range.minLb, bar), unit),
                            max = shownMax(),
                            step = if (Units.isKg(unit)) 0.5 else 1.0,
                            startAngle = RingDrag.angleOf(dx, dy)
                        )
                    }
                    else -> Unit
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (centerPress && DialTouch.zone(dist) != DialZone.CENTER) cancelCenter()
                val d = drag ?: return true
                if (d.moveTo(RingDrag.angleOf(dx, dy))) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    relabel()
                }
            }
            MotionEvent.ACTION_UP -> {
                val began = centerPress
                cancelCenter()
                val d = drag
                drag = null
                if (d != null && d.moved && !on && !unknown) {
                    picked = d.value
                    pickedAtMs = SystemClock.uptimeMillis()
                    relabel()
                    onPick?.invoke(BarWeight.perArmFromShown(d.value, unit, bar, limits), bar)
                } else if (DialTouch.engages(began, dist, unknown, SystemClock.uptimeMillis() - offAtMs)) {
                    performClick()
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelCenter()
                drag = null
                relabel()
            }
        }
        return true
    }

    private fun cancelCenter() {
        removeCallbacks(typeWeight)
        centerPress = false
        pressed = false
        invalidate()
    }

    /** The centre's action, for a finished tap and for accessibility services alike. */
    override fun performClick(): Boolean {
        super.performClick()
        if (unknown || on) onWeightOff?.invoke() else onToggle?.invoke()
        return true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(typeWeight)
    }

    companion object {
        /** The view's side in design units: the ring plus room for the balance curve. */
        const val SIZE = 290f
        const val RING_R = 108f
        const val DISK_R = 78f
        private const val ARC_R = 129f
        private const val ARC_HALF = 34f
        private const val LETTER = 41f
        private const val HOLD_MS = 650L
        /** How long the weight let go of stays shown while the motor's own answer is on its way. */
        private const val PICK_WAIT_MS = 1200L
    }
}
