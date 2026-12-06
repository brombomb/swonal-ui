package com.swonal.kiosk.ui.history

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import androidx.appcompat.content.res.AppCompatResources
import com.swonal.kiosk.R
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import java.util.Random
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The PR celebration (docs/history-design.md §14): a trophy pops in, confetti bursts in the lifter's
 * accent color and a card shows "New PR! Bench Press · 110 lb × 8 · +10 lb"; about 3 s, then it fades.
 * A "first time" set gets only a small note card.
 *
 * Safety (AGENTS.md §2): it plays right after a set is logged, while the weight may still be on, so
 * it must never cover or block the WEIGHT OFF dial:
 *  - **Touch-through.** It is not clickable and never consumes a touch: on a down event it dismisses
 *    itself and returns false, so the same touch goes on to the view beneath (the dial, the rest
 *    timer, Complete Set). A tap anywhere "dismisses early" without being swallowed.
 *  - **Keeps clear of the dial.** Every frame it reads where the [keepClear] views are (the load dial
 *    and the rest timer on it, wherever a layout put them) and clips them out of its drawing, so
 *    nothing is ever painted over WEIGHT OFF. The trophy and card are placed in the free band above
 *    (or below) the dial.
 *  - **Never modal.** No dialog, no window, no focus: it can't hold up the rest timer or the next set,
 *    and nothing about it depends on weight state.
 *
 * Built-in animation only (one [ValueAnimator], API 23 safe). Drawing is allocation-free per frame:
 * particle state is in preallocated arrays and all paints/rects are reused.
 */
@SuppressLint("ViewConstructor")
class PrCelebrationOverlay(
    context: Context,
    private val keepClear: List<View>
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var event: PrCelebration.Event? = null
    private var durationMs: Long = PrCelebration.CELEBRATE_DURATION_MS
    private var animator: ValueAnimator? = null
    private var elapsedMs: Float = 0f

    private var accent: Int = Color.CYAN
    private var cardFill: Int = Color.BLACK
    private var cardText: Int = Color.WHITE
    private var cardMuted: Int = Color.LTGRAY

    // Text, laid out once per show (ellipsized to the card width).
    private val headlinePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val detailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private var headlineText: CharSequence = ""
    private var detailText: CharSequence = ""

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val confettiPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardRect = RectF()
    private val clearRect = RectF()
    private val overlayLoc = IntArray(2)
    private val viewLoc = IntArray(2)

    private val trophy: Drawable? = AppCompatResources.getDrawable(context, R.drawable.ic_trophy)?.mutate()

    // Confetti, preallocated.
    private val random = Random()
    private val pX = FloatArray(PARTICLES)
    private val pY = FloatArray(PARTICLES)
    private val pVx = FloatArray(PARTICLES)
    private val pVy = FloatArray(PARTICLES)
    private val pSpin = FloatArray(PARTICLES)
    private val pW = FloatArray(PARTICLES)
    private val pH = FloatArray(PARTICLES)
    private val pWobble = FloatArray(PARTICLES)
    private val pColor = IntArray(PARTICLES)
    private var burstX = 0f
    private var burstY = 0f
    private var trophyCx = 0f
    private var trophyCy = 0f

    private val pop = OvershootInterpolator(2.2f)

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Adds the overlay to [root] full-size, just below [below] (e.g. the auth-lock scrim), or on top. */
    fun attachTo(root: ViewGroup, below: View?) {
        val lp = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val idx = below?.let { root.indexOfChild(it) }?.takeIf { it >= 0 } ?: root.childCount
        root.addView(this, idx, lp)
    }

    /**
     * Plays [event] now; a newer one replaces one still playing (every PR in a workout celebrates).
     * [lifterAccent] is the accent to use when the event carries none.
     */
    fun show(event: PrCelebration.Event, palette: SwonalPalette, lifterAccent: Int) {
        animator?.cancel()
        this.event = event
        accent = lifterAccent
        cardFill = palette.bgDialog
        cardText = palette.textPrimary
        cardMuted = palette.textMuted
        headlinePaint.typeface = SwonalFonts.interBlack(context)
        detailPaint.typeface = SwonalFonts.interBold(context)
        durationMs = when (event) {
            is PrCelebration.Celebrate -> PrCelebration.CELEBRATE_DURATION_MS
            is PrCelebration.FirstTime -> PrCelebration.FIRST_TIME_DURATION_MS
        }
        trophy?.setTint(accent)
        visibility = VISIBLE
        announceForAccessibility(event.announcement)
        if (width == 0 || height == 0) {
            post { if (this.event === event) startAnimation(event) }
        } else {
            startAnimation(event)
        }
    }

    fun dismiss() {
        animator?.cancel()
        animator = null
        event = null
        visibility = GONE
    }

    private fun startAnimation(event: PrCelebration.Event) {
        layoutFor(event)
        seedConfetti()
        elapsedMs = 0f
        animator = ValueAnimator.ofFloat(0f, durationMs.toFloat()).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsedMs = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { canceled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!canceled && animator === animation) dismiss()
                }
            })
            start()
        }
    }

    /** Places the trophy and card in the largest free band above or below the keep-clear views. */
    private fun layoutFor(event: PrCelebration.Event) {
        val w = width.toFloat()
        val h = height.toFloat()
        var clearTop = h
        var clearBottom = 0f
        getLocationInWindow(overlayLoc)
        for (v in keepClear) {
            if (!v.isShown || v.width == 0) continue
            v.getLocationInWindow(viewLoc)
            val top = (viewLoc[1] - overlayLoc[1]).toFloat()
            clearTop = min(clearTop, top)
            clearBottom = max(clearBottom, top + v.height)
        }
        val (bandTop, bandBottom) = when {
            clearBottom <= clearTop -> 0f to h
            clearTop >= h - clearBottom -> 0f to clearTop
            else -> clearBottom to h
        }
        val isPr = event is PrCelebration.Celebrate
        headlinePaint.textSize = dp(if (isPr) 40f else 22f)
        detailPaint.textSize = dp(22f)
        val cardWidth = min(w - dp(48f), dp(if (isPr) 640f else 460f))
        val textWidth = cardWidth - dp(40f)
        when (event) {
            is PrCelebration.Celebrate -> {
                headlineText = TextUtils.ellipsize(event.headline, headlinePaint, textWidth, TextUtils.TruncateAt.END)
                detailText = TextUtils.ellipsize(event.detail, detailPaint, textWidth, TextUtils.TruncateAt.END)
            }
            is PrCelebration.FirstTime -> {
                headlineText = TextUtils.ellipsize(event.note, headlinePaint, textWidth, TextUtils.TruncateAt.END)
                detailText = ""
            }
        }
        val cardHeight = if (isPr) dp(124f) else dp(64f)
        val trophySize = if (isPr) dp(TROPHY_DP) else 0f
        val gap = if (isPr) dp(16f) else 0f
        val block = trophySize + gap + cardHeight
        val centerY = (bandTop + bandBottom) / 2f
        val blockTop = max(bandTop + dp(8f), centerY - block / 2f)
        trophyCx = w / 2f
        trophyCy = blockTop + trophySize / 2f
        val cardTop = blockTop + trophySize + gap
        cardRect.set((w - cardWidth) / 2f, cardTop, (w + cardWidth) / 2f, cardTop + cardHeight)
        burstX = trophyCx
        burstY = if (isPr) trophyCy else cardRect.centerY()
    }

    private fun seedConfetti() {
        val shades = intArrayOf(accent, blend(accent, Color.WHITE, 0.45f), blend(accent, Color.BLACK, 0.3f), GOLD, Color.WHITE)
        for (i in 0 until PARTICLES) {
            pX[i] = burstX
            pY[i] = burstY
            pVx[i] = dp(-520f + random.nextFloat() * 1040f)
            pVy[i] = dp(-980f + random.nextFloat() * 620f)
            pSpin[i] = -540f + random.nextFloat() * 1080f
            pW[i] = dp(7f + random.nextFloat() * 7f)
            pH[i] = dp(4f + random.nextFloat() * 4f)
            pWobble[i] = random.nextFloat() * 6.28f
            // Mostly the accent and its shades; a little gold and white for sparkle.
            pColor[i] = shades[if (i % 5 == 0) 3 + (i / 5) % 2 else i % 3]
        }
    }

    // Touch-through: a down event only ends the celebration early; returning false passes the touch on
    // to whatever is beneath (the WEIGHT OFF dial included), so nothing is ever swallowed.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && event != null) dismiss()
        return false
    }

    override fun onDetachedFromWindow() {
        dismiss()
        super.onDetachedFromWindow()
    }

    @Suppress("DEPRECATION") // Region.Op.DIFFERENCE is allowed on every API level (only expanding ops are not).
    override fun onDraw(canvas: Canvas) {
        val ev = event ?: return
        val t = elapsedMs
        val fadeStart = durationMs - FADE_MS
        val alpha = if (t <= fadeStart) 1f else max(0f, 1f - (t - fadeStart) / FADE_MS)

        canvas.save()
        // Never paint over the dial / WEIGHT OFF or the rest timer, wherever they sit now.
        getLocationInWindow(overlayLoc)
        for (v in keepClear) {
            if (!v.isShown || v.width == 0) continue
            v.getLocationInWindow(viewLoc)
            val left = (viewLoc[0] - overlayLoc[0]).toFloat()
            val top = (viewLoc[1] - overlayLoc[1]).toFloat()
            clearRect.set(left - KEEP_CLEAR_MARGIN_PX, top - KEEP_CLEAR_MARGIN_PX,
                left + v.width + KEEP_CLEAR_MARGIN_PX, top + v.height + KEEP_CLEAR_MARGIN_PX)
            canvas.clipRect(clearRect, Region.Op.DIFFERENCE)
        }

        if (ev is PrCelebration.Celebrate) {
            drawConfetti(canvas, t, alpha)
            drawTrophy(canvas, t, alpha)
        }
        drawCard(canvas, t, alpha, ev is PrCelebration.Celebrate)
        canvas.restore()
    }

    private fun drawConfetti(canvas: Canvas, t: Float, alpha: Float) {
        val sec = (t - CONFETTI_DELAY_MS) / 1000f
        if (sec <= 0f) return
        val gravity = dp(1500f)
        for (i in 0 until PARTICLES) {
            val x = pX[i] + pVx[i] * sec + sin(pWobble[i] + sec * 7f) * dp(10f)
            val y = pY[i] + pVy[i] * sec + 0.5f * gravity * sec * sec
            if (y > height + dp(20f) || x < -dp(20f) || x > width + dp(20f)) continue
            confettiPaint.color = withAlpha(pColor[i], alpha)
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(pSpin[i] * sec)
            // Flip on its long axis as it falls, like paper.
            val flip = sin(pWobble[i] + sec * 9f)
            canvas.drawRect(-pW[i] / 2f, -pH[i] * flip / 2f, pW[i] / 2f, pH[i] * flip / 2f, confettiPaint)
            canvas.restore()
        }
    }

    private fun drawTrophy(canvas: Canvas, t: Float, alpha: Float) {
        val d = trophy ?: return
        val popT = min(1f, t / TROPHY_POP_MS)
        val scale = pop.getInterpolation(popT)
        if (scale <= 0f) return
        val half = dp(TROPHY_DP) / 2f
        canvas.save()
        canvas.translate(trophyCx, trophyCy)
        canvas.scale(scale, scale)
        d.setBounds(-half.toInt(), -half.toInt(), half.toInt(), half.toInt())
        d.alpha = (255 * alpha * min(1f, popT * 2f)).toInt()
        d.draw(canvas)
        canvas.restore()
    }

    private fun drawCard(canvas: Canvas, t: Float, alpha: Float, isPr: Boolean) {
        val start = if (isPr) CARD_DELAY_MS else 0f
        val inT = min(1f, max(0f, (t - start) / CARD_FADE_IN_MS))
        val a = alpha * inT
        if (a <= 0f) return
        val radius = dp(20f)
        cardPaint.color = withAlpha(cardFill, a * 0.94f)
        canvas.drawRoundRect(cardRect, radius, radius, cardPaint)
        cardStroke.strokeWidth = dp(2.5f)
        cardStroke.color = withAlpha(accent, a)
        canvas.drawRoundRect(cardRect, radius, radius, cardStroke)
        val cx = cardRect.centerX()
        if (isPr) {
            headlinePaint.color = withAlpha(accent, a)
            canvas.drawText(headlineText, 0, headlineText.length, cx, cardRect.top + dp(54f), headlinePaint)
            detailPaint.color = withAlpha(cardText, a)
            canvas.drawText(detailText, 0, detailText.length, cx, cardRect.top + dp(96f), detailPaint)
        } else {
            headlinePaint.color = withAlpha(cardText, a)
            val baseline = cardRect.centerY() - (headlinePaint.descent() + headlinePaint.ascent()) / 2f
            canvas.drawText(headlineText, 0, headlineText.length, cx, baseline, headlinePaint)
        }
    }

    private fun withAlpha(color: Int, alpha: Float): Int =
        (((Color.alpha(color) * alpha).toInt().coerceIn(0, 255)) shl 24) or (color and 0x00FFFFFF)

    private fun blend(a: Int, b: Int, f: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * f).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * f).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).toInt()
    )

    private companion object {
        const val PARTICLES = 72
        const val TROPHY_DP = 96f
        const val TROPHY_POP_MS = 450f
        const val CONFETTI_DELAY_MS = 180f
        const val CARD_DELAY_MS = 220f
        const val CARD_FADE_IN_MS = 220f
        const val FADE_MS = 400f
        const val KEEP_CLEAR_MARGIN_PX = 8f
        val GOLD = Color.rgb(255, 201, 77)
    }
}
