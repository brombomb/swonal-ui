package com.swonal.kiosk.ui.history

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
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
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.AwardColors
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.ui.history.PrCelebration.Style
import com.swonal.kiosk.ui.history.PrCelebration.UpdateAction
import java.util.Random
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The PR celebration (docs/history-design.md §14). A PR: a filled trophy in the lifter's accent pops
 * in over a soft glow and bobs, 72 confetti fire from it and from the card's top corners, and the
 * card rises in: a "NEW PR" eyebrow, the exercise, the lift as a big number counting up from the old
 * best ("145 → 155 lb × 6"), a gain chip ("+10 lb") and "Best was 145 lb × 6"; one light sweep
 * crosses it. About 3 s, then it fades. A "first time" set gets only a small note card. Awards: a
 * gold medal pops with a quick shine over gold-leaning confetti and the card counts the score up (a
 * small award: just a short card); a PR that also earned an award gets a gold award line. Each kind
 * is a [PrCelebration.Style], decided once per show by [PrCelebration.styleOf]; an event whose key
 * matches the one playing updates it in place ([PrCelebration.updateAction]).
 *
 * Safety (AGENTS.md §2): it plays right after a set is logged, while the weight may still be on, so
 * it must never cover or block the WEIGHT OFF dial:
 *  - **Touch-through.** It is not clickable and never consumes a touch: on a down event it dismisses
 *    itself and returns false, so the same touch goes on to the view beneath (the dial, the rest
 *    timer, Complete Set). A tap anywhere "dismisses early" without being swallowed.
 *  - **Keeps clear of the dial.** Every frame it reads where the [keepClear] views are (the load dial
 *    and the rest timer on it, wherever a layout put them) and clips them out of its drawing, so
 *    nothing is ever painted over WEIGHT OFF. The trophy and card are placed in the free band above
 *    (or below) the dial, and the confetti fades out before it leaves that band.
 *  - **Never modal.** No dialog, no window, no focus: it can't hold up the rest timer or the next set.
 *    The overlay itself never reads weight state; the activity may hide it early with [dismiss]
 *    (for example on lock).
 *
 * Built-in animation only (one [ValueAnimator], API 23 safe). Drawing is allocation-free per frame:
 * particle state is in preallocated arrays, text is measured once per layout, counted numbers are
 * rewritten into one buffer only when they change, and all paints/rects are reused. No layers, blurs
 * or shadows: the card's halo is a second crisp stroke. The trophy and medal are rasterized once into
 * bitmaps at [PrCelebration.MEDAL_RASTER_SCALE] (at least the pop's peak) and only scaled down while
 * drawing; the trophy's accent is one colour filter chosen per show. The medal's shine and the card's
 * sweep are prebuilt, pre-slanted gradients moved by translating the canvas and drawn through the
 * disc's circle or the card's own rounded rectangle (no clip path, no per-frame shader change); the
 * glow is one radial gradient built per show.
 *
 * Reusable parts: [emitConfetti] (an emitter of the one confetti set, with [confettiDrag],
 * [confettiGravity] and shades per show, faded by [PrCelebration.bandFade]), [applyRise] (a card
 * rising in), [drawSweep] (a light sweep across a card) and [PrCelebration.writeTenths] /
 * [PrCelebration.countedTenths] (a decimal count-up).
 */
@SuppressLint("ViewConstructor")
class PrCelebrationOverlay(
    context: Context,
    private val keepClear: List<View>
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var event: PrCelebration.Event? = null
    private var style: Style = Style.PR
    /** Key of the last event shown (kept after it ends, so a late same-key update is dropped). */
    private var lastKey: String? = null
    /** A few keys shown before [lastKey], oldest first: late updates for them are dropped too. */
    private val earlierKeys = ArrayDeque<String>(EARLIER_KEYS)
    /** Bumped by every fresh show, so a deferred first start never plays a replaced event. */
    private var showGeneration = 0
    private var durationMs: Long = PrCelebration.CELEBRATE_DURATION_MS
    private var animator: ValueAnimator? = null
    private var elapsedMs: Float = 0f

    private var accent: Int = Color.CYAN
    /** The PR hero number and unit: the accent ink when it reads on the card, else the card's text ink. */
    private var heroInk: Int = Color.CYAN
    /** The gain chip's text and arrow: the accent ink when it reads on the chip, else the card's text ink. */
    private var chipInk: Int = Color.CYAN
    /** Text on an accent fill (the eyebrow pill): the dark or light ink that reads better on it. */
    private var onAccent: Int = Color.BLACK
    private var cardFill: Int = Color.BLACK
    private var cardText: Int = Color.WHITE
    private var cardMuted: Int = Color.LTGRAY
    /** Award gold for text and the card stroke: plain gold on dark, darkened for contrast on light. */
    private var goldInk: Int = AwardColors.GOLD

    // Text, laid out once per show (ellipsized to the card width).
    private val headlinePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val detailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val linePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private var headlineText: CharSequence = ""
    private var detailText: CharSequence = ""
    /** A PR card's award line ("" when none). */
    private var awardLineText: CharSequence = ""
    /** When the award line arrived (elapsed ms), so one added in place fades in. */
    private var awardLineAtMs = 0f

    // The PR card's parts, measured and placed once per layout (layoutPrCard).
    private var card: PrCelebration.PrCard? = null
    private val eyebrowPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        letterSpacing = EYEBROW_TRACKING
    }
    private val heroPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        fontFeatureSettings = TABULAR_FIGURES
        letterSpacing = HERO_TRACKING
    }
    private val unitPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val timesPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val chipTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var eyebrowText: CharSequence = ""
    private var unitText: String = ""
    private var chipText: CharSequence = ""
    private var bestText: CharSequence = ""
    private val pillRect = RectF()
    private val chipRect = RectF()
    private val strokeRect = RectF()
    private val ringRect = RectF()
    private var pillBaseline = 0f
    private var heroBaseline = 0f
    private var heroLeftEnd = 0f
    private var heroUnitX = 0f
    private var heroTimesX = 0f
    private var heroRightX = 0f
    private var chipTextX = 0f
    private var chipBaseline = 0f
    private var bestCx = 0f
    private var bestBaseline = 0f
    // The hero's numbers: the left one (weight, or a reps PR's reps) and the right one (reps). The
    // counting one is rewritten only when the shown number changes.
    private val leftChars = CharArray(PrCelebration.TENTHS_BUFFER_CHARS)
    private var leftStart = leftChars.size
    private val rightChars = CharArray(PrCelebration.TENTHS_BUFFER_CHARS)
    private var rightStart = rightChars.size
    private var countsLeft = true
    private var shownCount = Int.MIN_VALUE

    // The award card's counting score: rewritten into one buffer only when the shown number changes.
    private var scoreFrom = 0
    private var scoreTo = 0
    private val scoreChars = CharArray(PrCelebration.SCORE_BUFFER_CHARS)
    private var scoreStart = scoreChars.size
    private var shownScore = Int.MIN_VALUE
    /** When the count-up starts (elapsed ms): the card's fade-in, or the in-place update. */
    private var scoreCountFromMs = CARD_DELAY_MS

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val confettiPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardRect = RectF()
    private val clearRect = RectF()
    private val overlayLoc = IntArray(2)
    private val viewLoc = IntArray(2)

    // The trophy (grey body, tinted per show, and its white highlight) and the award medal,
    // rasterized once per size (never per frame or per show), the medal's shine and the card's sweep.
    private var trophyBitmap: Bitmap? = null
    private var trophyHighlight: Bitmap? = null
    private val trophyPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var medalBitmap: Bitmap? = null
    private val medalPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var shine: LinearGradient? = null
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Confetti: one preallocated set that every emitter of a show writes into.
    private val random = Random()
    private var confettiCount = 0
    /** Air drag (1/s) and gravity (px/s²) for this show's confetti. */
    private var confettiDrag = CONFETTI_DRAG
    private var confettiGravity = 0f
    private val confettiShades = IntArray(SHADE_SHARES.size + 1)
    private val pX0 = FloatArray(PARTICLES)
    private val pY0 = FloatArray(PARTICLES)
    private val pVx = FloatArray(PARTICLES)
    private val pVy = FloatArray(PARTICLES)
    private val pStartMs = FloatArray(PARTICLES)
    private val pSpin = FloatArray(PARTICLES)
    private val pW = FloatArray(PARTICLES)
    private val pH = FloatArray(PARTICLES)
    private val pWobble = FloatArray(PARTICLES)
    private val pColor = IntArray(PARTICLES)
    private val pDot = BooleanArray(PARTICLES)
    private var burstX = 0f
    private var burstY = 0f
    // Center of the trophy or medal.
    private var trophyCx = 0f
    private var trophyCy = 0f
    // The free band the celebration was laid out in (kept for in-place updates), and where confetti
    // starts fading at its top (only when the band sits below a keep-clear view).
    private var bandTop = 0f
    private var bandBottom = 0f
    private var fadeTop = Float.NEGATIVE_INFINITY

    private val pop = OvershootInterpolator(PrCelebration.POP_TENSION)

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
     * An event with the key and style of the one still playing updates it in place instead (the award
     * line joining a PR card); one whose same-key, same-style celebration already ended, or whose key
     * a newer celebration replaced, is dropped ([PrCelebration.updateAction]). [lifterAccent] is the
     * accent to use when the event carries none.
     */
    fun show(event: PrCelebration.Event, palette: SwonalPalette, lifterAccent: Int) {
        when (PrCelebration.updateAction(lastKey, isPlaying(), lastKey?.let { style }, event, earlierKeys)) {
            UpdateAction.DROP -> return
            UpdateAction.UPDATE_IN_PLACE -> {
                updateInPlace(event, palette, lifterAccent)
                return
            }
            UpdateAction.SHOW -> Unit
        }
        animator?.cancel()
        animator = null
        elapsedMs = 0f
        this.event = event
        lastKey = PrCelebration.rememberKey(earlierKeys, lastKey, event.key, EARLIER_KEYS)
        style = PrCelebration.styleOf(event)
        applyColors(palette, lifterAccent)
        durationMs = PrCelebration.durationOf(style)
        visibility = VISIBLE
        announceForAccessibility(event.announcement)
        val generation = ++showGeneration
        if (width == 0 || height == 0) {
            // First show: the overlay was GONE, so it has no size until this layout pass.
            post { if (generation == showGeneration && this.event != null) startAnimation() }
        } else {
            startAnimation()
        }
    }

    /** This show's colours: the text inks, the trophy's tint filter and the glow (never per frame). */
    private fun applyColors(palette: SwonalPalette, lifterAccent: Int) {
        // Opaque: an #AARRGGBB accent would draw every ink, fill and tint below translucent.
        accent = lifterAccent or Color.BLACK
        // The accent for text on the card: plain on dark, darkened for contrast on light.
        val accentInk = if (palette.isDark) accent else ColorMath.mixAccentInkLight(accent)
        cardFill = palette.bgDialog
        cardText = palette.textPrimary
        // Any hex can be a lifter's accent: check the PR card's accent text against the fill it sits on.
        val card = cardFill or Color.BLACK
        val chip = PrCelebration.over(accent, CHIP_FILL_ALPHA, card)
        heroInk = PrCelebration.readableInk(accentInk, card, cardText, PrCelebration.MIN_ACCENT_TEXT_CONTRAST)
        chipInk = PrCelebration.readableInk(accentInk, chip, cardText, PrCelebration.MIN_ACCENT_TEXT_CONTRAST)
        onAccent = PrCelebration.betterInk(accent, PrCelebration.DARK_ON_ACCENT, PrCelebration.LIGHT_ON_ACCENT)
        cardMuted = palette.textMuted
        goldInk = AwardColors.goldInk(palette.isDark)
        trophyPaint.colorFilter = PorterDuffColorFilter(accent, PorterDuff.Mode.MULTIPLY)
        prepareGlow()
    }

    /** The trophy's glow in the accent: a radial gradient around the origin, moved by the canvas. */
    private fun prepareGlow() {
        // The mockup's CSS circle gradient reaches the box's corner (√2 × its half-width); the circle drawn
        // stays GLOW_DP across and the gradient has faded out before its edge.
        glowPaint.shader = RadialGradient(
            0f, 0f, dp(GLOW_DP) / 2f * GLOW_CORNER_RATIO,
            intArrayOf(withAlpha(accent, GLOW_CORE_ALPHA), withAlpha(accent, GLOW_MID_ALPHA), withAlpha(accent, 0f)),
            floatArrayOf(0f, GLOW_MID_AT, GLOW_END_AT),
            Shader.TileMode.CLAMP
        )
    }

    /** On screen and not yet fading out (a deferred first start counts as playing). */
    private fun isPlaying(): Boolean =
        event != null && (animator == null || elapsedMs < durationMs - FADE_MS)

    /**
     * Same key, same style, still playing: swap the text in without restarting the animation. The card
     * grows downward and the trophy/medal stays put while the block still fits the free band (else it
     * is placed afresh, see [layoutFor]), and the card stays up long enough to read the new line.
     */
    private fun updateInPlace(event: PrCelebration.Event, palette: SwonalPalette, lifterAccent: Int) {
        if (event == this.event) return // Delivered twice: nothing new to show or say.
        this.event = event
        applyColors(palette, lifterAccent)
        announceForAccessibility(PrCelebration.updateAnnouncement(event))
        if (animator == null) return // Not started yet: the pending start lays the new event out.
        layoutFor(event, keepAnchor = true)
        awardLineAtMs = elapsedMs
        PrCelebration.extendedDurationMs(elapsedMs, durationMs, UPDATE_MIN_VISIBLE_MS, FADE_MS)?.let {
            durationMs = it
            runAnimator(from = elapsedMs)
        }
        invalidate()
    }

    fun dismiss() {
        animator?.cancel()
        animator = null
        event = null
        visibility = GONE
    }

    private fun startAnimation() {
        val event = event ?: return
        layoutFor(event, keepAnchor = false)
        seedConfetti()
        elapsedMs = 0f
        awardLineAtMs = 0f
        shownScore = Int.MIN_VALUE
        runAnimator(from = 0f)
    }

    /** Runs the clock from [from] to [durationMs]; the animator it replaces ends without dismissing. */
    private fun runAnimator(from: Float) {
        val previous = animator
        animator = ValueAnimator.ofFloat(from, durationMs.toFloat()).apply {
            duration = max(1L, durationMs - from.toLong())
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
        previous?.cancel()
    }

    /**
     * Places the trophy (or medal) and card in the largest free band above or below the keep-clear
     * views, the band read afresh each time. [keepAnchor] (an in-place update): keep the trophy and
     * the card's top where they are and grow the card downward while the block still fits in the band,
     * else place it afresh ([PrCelebration.blockTop]); either way the confetti keeps its burst point.
     */
    private fun layoutFor(event: PrCelebration.Event, keepAnchor: Boolean) {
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
        when {
            clearBottom <= clearTop -> { bandTop = 0f; bandBottom = h }
            clearTop >= h - clearBottom -> { bandTop = 0f; bandBottom = clearTop }
            else -> { bandTop = clearBottom; bandBottom = h }
        }
        val st = PrCelebration.styleOf(event)
        headlinePaint.typeface = when (st) {
            Style.PR -> SwonalFonts.interBold(context)
            Style.FIRST_TIME, Style.AWARD_BIG, Style.AWARD_SMALL -> SwonalFonts.interBlack(context)
        }
        detailPaint.typeface = when (st) {
            Style.PR -> SwonalFonts.interSemiBold(context)
            Style.FIRST_TIME, Style.AWARD_BIG, Style.AWARD_SMALL -> SwonalFonts.interBold(context)
        }
        linePaint.typeface = SwonalFonts.interBold(context)
        headlinePaint.textSize = dp(when (st) {
            Style.PR -> EXERCISE_DP
            Style.AWARD_BIG -> HEADLINE_AWARD_DP
            Style.FIRST_TIME, Style.AWARD_SMALL -> HEADLINE_SMALL_DP
        })
        detailPaint.textSize = dp(when (st) {
            Style.PR -> BEST_DP
            Style.AWARD_SMALL -> DETAIL_SMALL_DP
            Style.FIRST_TIME, Style.AWARD_BIG -> DETAIL_DP
        })
        linePaint.textSize = dp(LINE_DP)
        val cardWidth = min(w - dp(CARD_SIDE_MARGIN_DP), dp(when (st) {
            Style.PR -> CARD_PR_WIDE_DP
            Style.AWARD_BIG -> CARD_WIDE_DP
            Style.FIRST_TIME, Style.AWARD_SMALL -> CARD_NARROW_DP
        }))
        val textWidth = cardWidth - dp(when (st) {
            Style.PR -> PR_TEXT_INSET_DP
            Style.FIRST_TIME, Style.AWARD_BIG, Style.AWARD_SMALL -> CARD_TEXT_INSET_DP
        })
        awardLineText = ""
        when (event) {
            is PrCelebration.Celebrate -> {
                // The rest of the PR card is measured once the card is placed (layoutPrCard).
                event.award?.let {
                    awardLineText = fitTitle(PrCelebration.AWARD_LINE_PREFIX, it, linePaint, textWidth)
                }
            }
            is PrCelebration.FirstTime -> {
                headlineText = TextUtils.ellipsize(event.note, headlinePaint, textWidth, TextUtils.TruncateAt.END)
                detailText = ""
            }
            is PrCelebration.Award -> {
                headlineText = TextUtils.ellipsize(event.headline, headlinePaint, textWidth, TextUtils.TruncateAt.END)
                detailText = fitTitle("", event.summary, detailPaint, textWidth)
                if (keepAnchor && shownScore != Int.MIN_VALUE) {
                    // Updated in place: count on from the number on screen, starting now.
                    scoreFrom = shownScore
                    scoreCountFromMs = max(CARD_DELAY_MS, elapsedMs)
                } else {
                    scoreFrom = event.scoreFrom
                    scoreCountFromMs = CARD_DELAY_MS
                }
                scoreTo = event.scoreTo
            }
        }
        val cardHeight = dp(when (st) {
            Style.PR -> if (awardLineText.isEmpty()) CARD_PR_DP else CARD_PR_AWARD_DP
            Style.AWARD_BIG -> CARD_TALL_DP
            Style.FIRST_TIME -> CARD_NOTE_DP
            Style.AWARD_SMALL -> CARD_SMALL_DP
        })
        val iconSize = dp(when (st) {
            Style.PR -> TROPHY_DP
            Style.AWARD_BIG -> MEDAL_DP
            Style.FIRST_TIME, Style.AWARD_SMALL -> 0f
        })
        val gap = dp(when (st) {
            Style.PR -> TROPHY_GAP_DP
            Style.AWARD_BIG -> ICON_GAP_DP
            Style.FIRST_TIME, Style.AWARD_SMALL -> 0f
        })
        val left = (w - cardWidth) / 2f
        val block = iconSize + gap + cardHeight
        val anchorTop = if (keepAnchor) cardRect.top - iconSize - gap else null
        val blockTop = PrCelebration.blockTop(bandTop, bandBottom, dp(BAND_MARGIN_DP), block, anchorTop)
        trophyCx = w / 2f
        trophyCy = blockTop + iconSize / 2f
        val cardTop = blockTop + iconSize + gap
        cardRect.set(left, cardTop, left + cardWidth, cardTop + cardHeight)
        if (event is PrCelebration.Celebrate) layoutPrCard(event, textWidth)
        if (keepAnchor) return // The confetti keeps its burst point.
        fadeTop = if (bandTop > 0f) bandTop else Float.NEGATIVE_INFINITY
        burstX = trophyCx
        burstY = if (iconSize > 0f) trophyCy else cardRect.centerY()
    }

    /**
     * Measures and places the PR card's parts in [cardRect] once per layout, so a frame only draws:
     * the eyebrow pill (only a partner's name is shortened), the exercise (ellipsized), the hero line
     * (numbers never shortened: the whole line scales down to fit [textWidth] instead) and the chip
     * row (the old best is left out if it doesn't fit beside the gain). Without a [PrCelebration.PrCard]
     * the card shows the event's detail under the eyebrow.
     */
    private fun layoutPrCard(event: PrCelebration.Celebrate, textWidth: Float) {
        val c = event.card
        card = c
        val cx = cardRect.centerX()
        val top = cardRect.top
        eyebrowPaint.typeface = SwonalFonts.interBlack(context)
        eyebrowPaint.textSize = dp(EYEBROW_DP)
        val pad = dp(PILL_PAD_DP)
        val lead = c?.eyebrowLead ?: PrCelebration.PR_EYEBROW
        val name = c?.eyebrowName.orEmpty()
        val room = textWidth - 2f * pad - eyebrowPaint.measureText(lead)
        val shortName = if (name.isEmpty() || room <= 0f) "" else TextUtils.ellipsize(name, eyebrowPaint, room, TextUtils.TruncateAt.END)
        // No room for even an ellipsis: just "NEW PR", never a dangling separator.
        eyebrowText = if (shortName.isEmpty()) PrCelebration.PR_EYEBROW else lead + shortName
        val pillWidth = eyebrowPaint.measureText(eyebrowText, 0, eyebrowText.length) + 2f * pad
        pillRect.set(cx - pillWidth / 2f, top + dp(PILL_TOP_DP), cx + pillWidth / 2f, top + dp(PILL_TOP_DP + PILL_DP))
        pillBaseline = pillRect.centerY() - (eyebrowPaint.ascent() + eyebrowPaint.descent()) / 2f
        headlineText = TextUtils.ellipsize(c?.exercise ?: event.detail, headlinePaint, textWidth, TextUtils.TruncateAt.END)
        shownCount = Int.MIN_VALUE
        chipText = c?.gain.orEmpty()
        bestText = c?.best.orEmpty()
        if (c != null) layoutHero(c, cx, top + dp(HERO_BASELINE_DP), textWidth)
        // The chip row: the gain chip (arrow and text) and the old best, centered together.
        chipTextPaint.typeface = SwonalFonts.interExtraBold(context)
        chipTextPaint.textSize = dp(CHIP_TEXT_DP)
        arrowPaint.strokeWidth = dp(ARROW_DP) * ARROW_STROKE
        val chipWidth = if (chipText.isEmpty()) 0f
        else 2f * pad + dp(ARROW_DP + ARROW_GAP_DP) + chipTextPaint.measureText(chipText, 0, chipText.length)
        var bestWidth = if (bestText.isEmpty()) 0f else detailPaint.measureText(bestText, 0, bestText.length)
        var rowGap = if (chipWidth > 0f && bestWidth > 0f) dp(ROW_GAP_DP) else 0f
        if (chipWidth + rowGap + bestWidth > textWidth) {
            bestText = "" // Never shorten a number: leave the old best out instead.
            bestWidth = 0f
            rowGap = 0f
        }
        val rowLeft = cx - (chipWidth + rowGap + bestWidth) / 2f
        chipRect.set(rowLeft, top + dp(CHIP_TOP_DP), rowLeft + chipWidth, top + dp(CHIP_TOP_DP + CHIP_DP))
        chipTextX = chipRect.left + pad + dp(ARROW_DP + ARROW_GAP_DP)
        chipBaseline = chipRect.centerY() - (chipTextPaint.ascent() + chipTextPaint.descent()) / 2f
        bestCx = rowLeft + chipWidth + rowGap + bestWidth / 2f
        bestBaseline = chipRect.centerY() - (detailPaint.ascent() + detailPaint.descent()) / 2f
        // The halo is a second crisp stroke outside the card, never a blur.
        val stroke = dp(PR_STROKE_DP)
        strokeRect.set(cardRect)
        strokeRect.inset(stroke / 2f, stroke / 2f)
        val ring = dp(RING_DP)
        ringPaint.strokeWidth = ring
        ringRect.set(cardRect)
        ringRect.inset(-ring / 2f, -ring / 2f)
    }

    /**
     * The hero line: the weight (accent), its unit, "×" and the reps; a reps PR is its reps and "reps".
     * The counting number is drawn right-aligned (the weight) or left-aligned (the reps) at a fixed
     * place, so the line never moves while it counts. The line is centred on its final numbers; the
     * widest number the count shows is only used to fit the line (and to keep it inside the text area).
     */
    private fun layoutHero(c: PrCelebration.PrCard, cx: Float, baseline: Float, textWidth: Float) {
        heroPaint.typeface = SwonalFonts.interBlack(context)
        unitPaint.typeface = SwonalFonts.interExtraBold(context)
        timesPaint.typeface = SwonalFonts.interExtraBold(context)
        heroPaint.textSize = dp(HERO_DP)
        unitPaint.textSize = dp(UNIT_DP)
        timesPaint.textSize = dp(TIMES_DP)
        val weightHero = c.weightTenths != null
        countsLeft = !weightHero || c.counts != PrCelebration.Counts.REPS
        unitText = c.unitLabel
        leftStart = PrCelebration.writeTenths(c.weightTenths ?: (c.reps * PrCelebration.TENTHS), leftChars)
        var leftWidth = heroPaint.measureText(leftChars, leftStart, leftChars.size - leftStart)
        var rightWidth = 0f
        if (weightHero) {
            rightStart = PrCelebration.writeTenths(c.reps * PrCelebration.TENTHS, rightChars)
            rightWidth = heroPaint.measureText(rightChars, rightStart, rightChars.size - rightStart)
        }
        // The widest number the count shows (written over on the first frame), to fit the line.
        val widest = PrCelebration.widestCount(c.countFromTenths, c.countToTenths, c.countStepTenths)
        var countWidth = if (countsLeft) {
            leftStart = PrCelebration.writeTenths(widest, leftChars)
            max(leftWidth, heroPaint.measureText(leftChars, leftStart, leftChars.size - leftStart))
        } else {
            rightStart = PrCelebration.writeTenths(widest, rightChars)
            max(rightWidth, heroPaint.measureText(rightChars, rightStart, rightChars.size - rightStart))
        }
        var unitWidth = unitPaint.measureText(unitText)
        var timesWidth = if (weightHero) timesPaint.measureText(TIMES) else 0f
        var gap = dp(HERO_GAP_DP)
        val middle = gap + unitWidth + if (weightHero) 2f * gap + timesWidth else 0f
        val widestTotal = middle + countWidth + if (countsLeft) rightWidth else leftWidth
        if (widestTotal > textWidth) {
            val fit = textWidth / widestTotal
            heroPaint.textSize *= fit
            unitPaint.textSize *= fit
            timesPaint.textSize *= fit
            leftWidth *= fit
            rightWidth *= fit
            countWidth *= fit
            unitWidth *= fit
            timesWidth *= fit
            gap *= fit
        }
        val total = leftWidth + gap + unitWidth + if (weightHero) 2f * gap + timesWidth + rightWidth else 0f
        val half = textWidth / 2f
        var leftEnd = cx - total / 2f + leftWidth
        if (countsLeft) {
            // A wider in-between weight grows to the left: keep it inside the text area.
            leftEnd = max(leftEnd, cx - half + countWidth)
        } else {
            // A wider in-between reps count grows to the right: keep it inside the text area.
            val over = leftEnd + gap + unitWidth + gap + timesWidth + gap + countWidth - (cx + half)
            if (over > 0f) leftEnd -= over
        }
        heroBaseline = baseline
        heroLeftEnd = leftEnd
        heroUnitX = heroLeftEnd + gap
        heroTimesX = heroUnitX + unitWidth + gap
        heroRightX = heroTimesX + timesWidth + gap
    }

    /**
     * [prefix] + [award]'s icon + its title + its suffix in [width]: only the title is shortened, so the
     * icon, the points and "+K more" always show. If even those don't fit, the whole line is ellipsized.
     * The icon is drawn only: the announcement is the event's, without it.
     */
    private fun fitTitle(prefix: String, award: PrCelebration.AwardSummary, paint: TextPaint, width: Float): CharSequence {
        val lead = prefix + award.iconPrefix
        val room = width - paint.measureText(lead) - paint.measureText(award.suffix)
        if (room <= 0f) return TextUtils.ellipsize(lead + award.text, paint, width, TextUtils.TruncateAt.END)
        return lead + TextUtils.ellipsize(award.title, paint, room, TextUtils.TruncateAt.END) + award.suffix
    }

    /**
     * This show's confetti. A PR: [TROPHY_BURST] from the trophy and [CORNER_BURST] from each of the
     * card's top corners, fired inward and up; an award: one burst from the medal in gold. All drift
     * with [confettiDrag] and fall with [confettiGravity].
     */
    private fun seedConfetti() {
        confettiCount = 0
        confettiDrag = CONFETTI_DRAG
        confettiGravity = dp(CONFETTI_GRAVITY_DP)
        val gold = AwardColors.GOLD
        when (style) {
            Style.PR -> {
                setShades(accent, gold)
                emitConfetti(TROPHY_BURST, trophyCx, trophyCy, TROPHY_ANGLE_FROM, TROPHY_ANGLE_TO,
                    TROPHY_SPEED_FROM_DP, TROPHY_SPEED_TO_DP, TROPHY_BURST_AT_MS)
                val cornerY = cardRect.top + dp(CORNER_INSET_Y_DP)
                emitConfetti(CORNER_BURST, cardRect.left + dp(CORNER_INSET_X_DP), cornerY, CORNER_ANGLE_FROM,
                    CORNER_ANGLE_TO, CORNER_SPEED_FROM_DP, CORNER_SPEED_TO_DP, CORNER_BURST_AT_MS)
                // The right corner mirrors the left one.
                emitConfetti(CORNER_BURST, cardRect.right - dp(CORNER_INSET_X_DP), cornerY, -HALF_TURN - CORNER_ANGLE_TO,
                    -HALF_TURN - CORNER_ANGLE_FROM, CORNER_SPEED_FROM_DP, CORNER_SPEED_TO_DP, CORNER_BURST_AT_MS)
            }
            Style.AWARD_BIG -> {
                // Awards: mostly gold and its shades, a little of the lifter's accent and white.
                setShades(gold, accent)
                emitConfetti(PARTICLES, burstX, burstY, TROPHY_ANGLE_FROM, TROPHY_ANGLE_TO,
                    TROPHY_SPEED_FROM_DP, TROPHY_SPEED_TO_DP, CONFETTI_DELAY_MS)
            }
            Style.FIRST_TIME, Style.AWARD_SMALL -> Unit // No confetti.
        }
    }

    /** The shades confetti is coloured from: [base], its light and dark shades, a little [extra] and white. */
    private fun setShades(base: Int, extra: Int) {
        confettiShades[0] = base
        confettiShades[1] = blend(base, Color.WHITE, SHADE_LIGHT)
        confettiShades[2] = blend(base, Color.BLACK, SHADE_DARK)
        confettiShades[3] = extra
        confettiShades[4] = Color.WHITE
    }

    /**
     * Adds up to [count] pieces fired from ([x], [y]) at [atMs]: at an angle between [angleFrom] and
     * [angleTo] degrees (0 is right, -90 straight up) and [speedFromDp]..[speedToDp] dp/s. Writes into
     * the one preallocated set and never past [PARTICLES]. Every sixth piece is a streamer, every
     * other third a dot, the rest paper rectangles.
     */
    private fun emitConfetti(
        count: Int, x: Float, y: Float, angleFrom: Float, angleTo: Float,
        speedFromDp: Float, speedToDp: Float, atMs: Float
    ) {
        val end = min(PARTICLES, confettiCount + count)
        for (i in confettiCount until end) {
            val angle = Math.toRadians((angleFrom + (angleTo - angleFrom) * random.nextFloat()).toDouble())
            val speed = dp(speedFromDp + (speedToDp - speedFromDp) * random.nextFloat())
            pX0[i] = x
            pY0[i] = y
            pVx[i] = (cos(angle) * speed).toFloat()
            pVy[i] = (sin(angle) * speed).toFloat()
            pStartMs[i] = atMs
            pSpin[i] = -SPIN_DEG_PER_S + 2f * SPIN_DEG_PER_S * random.nextFloat()
            pWobble[i] = random.nextFloat() * FULL_TURN_RAD
            pDot[i] = i % STREAMER_EVERY != 0 && i % DOT_EVERY == 0
            when {
                i % STREAMER_EVERY == 0 -> { pW[i] = dp(STREAMER_W_DP); pH[i] = dp(STREAMER_H_DP) }
                pDot[i] -> { pW[i] = dp(DOT_DP); pH[i] = dp(DOT_DP) }
                else -> {
                    pW[i] = dp(PAPER_W_DP + PAPER_W_SPREAD_DP * random.nextFloat())
                    pH[i] = dp(PAPER_H_DP + PAPER_H_SPREAD_DP * random.nextFloat())
                }
            }
            val share = random.nextFloat()
            var shade = SHADE_SHARES.size
            for (s in SHADE_SHARES.indices) if (share < SHADE_SHARES[s]) { shade = s; break }
            pColor[i] = confettiShades[shade]
        }
        confettiCount = end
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prepareMedal()
        prepareTrophy()
        prepareSweep()
    }

    /** [d] drawn once into a [px]-square bitmap, or null if there is no memory for it (the card still shows). */
    private fun rasterize(d: Drawable, px: Int): Bitmap? {
        val bmp = try {
            Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            return null
        }
        return try {
            // Drawing a vector can allocate too: no bitmap unless it is drawn whole.
            d.setBounds(0, 0, px, px)
            d.draw(Canvas(bmp))
            bmp.prepareToDraw()
            bmp
        } catch (e: OutOfMemoryError) {
            bmp.recycle()
            null
        }
    }

    /**
     * Rasterizes the medal once into a bitmap at [PrCelebration.MEDAL_RASTER_SCALE] (again only if its
     * pixel size changes), so a frame only scales a bitmap down, and builds the shine for that size.
     * The medal's size depends only on the screen density, so attaching is enough. The vector is drawn
     * in greys and multiplied by [AwardColors.GOLD]: the gold is defined once, in the theme layer.
     */
    private fun prepareMedal() {
        val px = ceil(dp(MEDAL_DP) * PrCelebration.MEDAL_RASTER_SCALE).toInt()
        if (px <= 0 || medalBitmap?.width == px) return
        // A local, not a field: the vector keeps its own cache bitmap for as long as it is held.
        val d = AppCompatResources.getDrawable(context, R.drawable.ic_award_medal) ?: return
        d.setTint(AwardColors.GOLD)
        d.setTintMode(PorterDuff.Mode.MULTIPLY)
        val bmp = rasterize(d, px) ?: return
        medalBitmap = bmp
        // A band across x at the origin, slanted once here; a frame only translates the canvas.
        val band = px * SHINE_BAND
        val gradient = LinearGradient(
            -band / 2f, 0f, band / 2f, 0f,
            intArrayOf(Color.TRANSPARENT, AwardColors.SHINE, Color.TRANSPARENT),
            floatArrayOf(0f, SHINE_PEAK_AT, 1f),
            Shader.TileMode.CLAMP
        )
        gradient.setLocalMatrix(Matrix().apply { setRotate(SHINE_ANGLE) })
        // Set after the matrix: before API 26 setLocalMatrix replaces the native shader a paint holds.
        shinePaint.shader = gradient
        shine = gradient
    }

    /**
     * Rasterizes the trophy like the medal: its body in greys (multiplied by the lifter's accent per
     * show through [trophyPaint]'s filter, so white is the accent and each grey a darker shade) and,
     * untinted on top, its white highlight and star.
     */
    private fun prepareTrophy() {
        val px = ceil(dp(TROPHY_DP) * PrCelebration.MEDAL_RASTER_SCALE).toInt()
        // Both parts at this size, else try again (a highlight that once had no memory is retried too).
        if (px <= 0 || (trophyBitmap?.width == px && trophyHighlight?.width == px)) return
        val body = AppCompatResources.getDrawable(context, R.drawable.ic_trophy_pr)?.let { rasterize(it, px) } ?: return
        trophyHighlight = AppCompatResources.getDrawable(context, R.drawable.ic_trophy_highlight)?.let { rasterize(it, px) }
        trophyBitmap = body
    }

    /** The card's light sweep: a white band across x at the origin, slanted once; a frame only moves it. */
    private fun prepareSweep() {
        if (sweepPaint.shader != null) return
        val band = dp(SWEEP_DP)
        val sweep = LinearGradient(
            -band / 2f, 0f, band / 2f, 0f,
            // Clear white, not clear black, at the ends: the fade never passes through grey.
            intArrayOf(withAlpha(Color.WHITE, 0f), withAlpha(Color.WHITE, SWEEP_ALPHA), withAlpha(Color.WHITE, 0f)),
            null,
            Shader.TileMode.CLAMP
        )
        sweep.setLocalMatrix(Matrix().apply { setSkew(SWEEP_SKEW, 0f) })
        // Set after the matrix: before API 26 setLocalMatrix replaces the native shader a paint holds.
        sweepPaint.shader = sweep
    }

    @Suppress("DEPRECATION") // Region.Op.DIFFERENCE is allowed on every API level (only expanding ops are not).
    override fun onDraw(canvas: Canvas) {
        if (event == null) return
        val t = elapsedMs
        val fadeStart = durationMs - FADE_MS
        val alpha = if (t <= fadeStart) 1f else max(0f, 1f - (t - fadeStart) / FADE_MS)

        canvas.save()
        // Never paint over the dial / WEIGHT OFF or the rest timer, wherever they sit now.
        getLocationInWindow(overlayLoc)
        for (i in keepClear.indices) { // Indexed: no iterator allocated per frame.
            val v = keepClear[i]
            if (!v.isShown || v.width == 0) continue
            v.getLocationInWindow(viewLoc)
            val left = (viewLoc[0] - overlayLoc[0]).toFloat()
            val top = (viewLoc[1] - overlayLoc[1]).toFloat()
            clearRect.set(left - KEEP_CLEAR_MARGIN_PX, top - KEEP_CLEAR_MARGIN_PX,
                left + v.width + KEEP_CLEAR_MARGIN_PX, top + v.height + KEEP_CLEAR_MARGIN_PX)
            canvas.clipRect(clearRect, Region.Op.DIFFERENCE)
        }

        val st = style
        when (st) {
            Style.PR -> {
                drawGlow(canvas, t, alpha)
                drawConfetti(canvas, t, alpha)
                drawTrophy(canvas, t, alpha)
                drawPrCard(canvas, t, alpha)
            }
            Style.AWARD_BIG -> {
                drawConfetti(canvas, t, alpha)
                drawMedal(canvas, t, alpha)
                drawCard(canvas, t, alpha, st)
            }
            Style.FIRST_TIME, Style.AWARD_SMALL -> drawCard(canvas, t, alpha, st)
        }
        canvas.restore()
    }

    /** The confetti: drifts out against air drag, falls, sways, flips, and fades out in its band. */
    private fun drawConfetti(canvas: Canvas, t: Float, alpha: Float) {
        val k = confettiDrag
        val g = confettiGravity
        val sway = dp(CONFETTI_SWAY_DP)
        val margin = dp(CONFETTI_MARGIN_DP)
        for (i in 0 until confettiCount) {
            val sec = (t - pStartMs[i]) / MS_PER_S
            if (sec <= 0f) continue
            val e = 1f - exp(-k * sec)
            val x = pX0[i] + pVx[i] / k * e + sin(pWobble[i] + sec * SWAY_RATE) * sway * (1f - exp(-SWAY_SETTLE * sec))
            val y = pY0[i] + g / k * sec + (pVy[i] - g / k) / k * e
            val inBand = PrCelebration.bandFade(y, fadeTop, bandBottom, dp(CONFETTI_FADE_DP))
            if (inBand <= 0f || x < -margin || x > width + margin) continue
            confettiPaint.color = withAlpha(pColor[i], alpha * inBand)
            // Flip on its long axis as it falls, like paper.
            val flip = abs(sin(pWobble[i] + sec * FLIP_RATE))
            canvas.save()
            canvas.translate(x, y)
            if (pDot[i]) {
                // A fixed-size oval squeezed by the canvas, so its shape is the same every frame.
                canvas.scale(max(flip, DOT_MIN_FLIP), 1f)
                canvas.drawOval(-pW[i] / 2f, -pH[i] / 2f, pW[i] / 2f, pH[i] / 2f, confettiPaint)
            } else {
                canvas.rotate(pSpin[i] * sec)
                canvas.drawRect(-pW[i] / 2f, -pH[i] * flip / 2f, pW[i] / 2f, pH[i] * flip / 2f, confettiPaint)
            }
            canvas.restore()
        }
    }

    /** How far a pop of [popMs] is (0..1) at [t] ms. */
    private fun popProgress(t: Float, popMs: Float): Float = min(1f, t / popMs)

    /** The trophy / medal's 0..255 alpha: fades in over the first half of the pop, then follows [alpha]. */
    private fun popAlpha(popT: Float, alpha: Float): Int = (OPAQUE * alpha * min(1f, popT * POP_FADE_IN_RATE)).toInt()

    /** The accent glow behind the trophy: grows with the pop, then pulses gently. */
    private fun drawGlow(canvas: Canvas, t: Float, alpha: Float) {
        val popT = popProgress(t, TROPHY_POP_MS)
        if (popT <= 0f) return
        val scale = GLOW_START_SCALE + (1f - GLOW_START_SCALE) * min(1f, pop.getInterpolation(popT))
        val pulse = 1f - GLOW_PULSE + GLOW_PULSE * sin(t / GLOW_PULSE_MS)
        glowPaint.alpha = (OPAQUE * alpha * min(1f, popT * POP_FADE_IN_RATE) * pulse).toInt()
        canvas.save()
        canvas.translate(trophyCx, trophyCy)
        canvas.scale(scale, scale)
        canvas.drawCircle(0f, 0f, dp(GLOW_DP) / 2f, glowPaint)
        canvas.restore()
    }

    /** The trophy pops in tilted and straightens (scaled bitmaps, never re-rasterized), then bobs. */
    private fun drawTrophy(canvas: Canvas, t: Float, alpha: Float) {
        val bmp = trophyBitmap ?: return
        val popT = popProgress(t, TROPHY_POP_MS)
        val scale = pop.getInterpolation(popT)
        if (scale <= 0f) return
        val s = scale / PrCelebration.MEDAL_RASTER_SCALE
        val bob = if (popT >= 1f) sin((t - TROPHY_POP_MS) / BOB_PERIOD_MS) * dp(BOB_DP) else 0f
        val half = bmp.width / 2f
        val a = popAlpha(popT, alpha)
        canvas.save()
        canvas.translate(trophyCx, trophyCy + bob)
        canvas.rotate((1f - popT) * TROPHY_TILT_DEG)
        canvas.scale(s, s)
        trophyPaint.alpha = a
        canvas.drawBitmap(bmp, -half, -half, trophyPaint)
        val highlight = trophyHighlight
        if (highlight != null) {
            highlightPaint.alpha = a
            canvas.drawBitmap(highlight, -half, -half, highlightPaint)
        }
        canvas.restore()
    }

    /** The medal pops like the trophy (scaled bitmap, never re-rasterized), then a shine sweeps it. */
    private fun drawMedal(canvas: Canvas, t: Float, alpha: Float) {
        val bmp = medalBitmap ?: return
        val popT = popProgress(t, MEDAL_POP_MS)
        val scale = pop.getInterpolation(popT)
        if (scale <= 0f) return
        val s = scale / PrCelebration.MEDAL_RASTER_SCALE
        val size = bmp.width.toFloat()
        canvas.save()
        canvas.translate(trophyCx, trophyCy)
        canvas.scale(s, s)
        medalPaint.alpha = popAlpha(popT, alpha)
        canvas.drawBitmap(bmp, -size / 2f, -size / 2f, medalPaint)
        drawShine(canvas, t, alpha, size)
        canvas.restore()
    }

    /**
     * A light band sweeping once across the disc: the canvas is moved to the band's position and the
     * prebuilt gradient drawn through a circle the size of the disc's face, so nothing needs clipping
     * and the shader never changes per frame. [size] is the bitmap's width; the canvas is centered on
     * the bitmap and in its pixels.
     */
    private fun drawShine(canvas: Canvas, t: Float, alpha: Float, size: Float) {
        if (shine == null) return
        val sweep = (t - SHINE_START_MS) / SHINE_MS
        if (sweep <= 0f || sweep >= 1f) return
        // The canvas is centered on the bitmap: offset the disc's center from the middle.
        val cx = (DISC_CX - HALF) * size
        val cy = (DISC_CY - HALF) * size
        val r = DISC_R * size
        val band = size * SHINE_BAND
        val bandX = cx - r - band + (2f * (r + band)) * sweep
        shinePaint.alpha = (OPAQUE * alpha).toInt()
        canvas.save()
        canvas.translate(bandX, cy)
        canvas.drawCircle(cx - bandX, 0f, r, shinePaint)
        canvas.restore()
    }

    /**
     * Moves the canvas for a card rising in from [startMs]: up [CARD_RISE_DP] and from
     * [CARD_START_SCALE] to full size with a small overshoot, around [cardRect]'s center. Returns how
     * far it has faded in (0..1). The caller has saved the canvas and restores it.
     */
    private fun applyRise(canvas: Canvas, t: Float, startMs: Float): Float {
        val p = min(1f, max(0f, (t - startMs) / CARD_RISE_MS))
        val eased = PrCelebration.backOut(p)
        val scale = CARD_START_SCALE + (1f - CARD_START_SCALE) * eased
        canvas.translate(0f, (1f - eased) * dp(CARD_RISE_DP))
        canvas.scale(scale, scale, cardRect.centerX(), cardRect.centerY())
        return min(1f, p * CARD_FADE_IN_RATE)
    }

    /**
     * One light band crossing the card once: the prebuilt slanted gradient, moved by the canvas and
     * drawn through the card's own rounded rectangle, so it never shows outside the card.
     */
    private fun drawSweep(canvas: Canvas, t: Float, a: Float, radius: Float) {
        val p = (t - SWEEP_AT_MS) / SWEEP_MS
        if (p <= 0f || p >= 1f) return
        val x = cardRect.left - dp(SWEEP_FROM_DP) + (cardRect.width() + dp(SWEEP_EXTRA_TRAVEL_DP)) * p
        val y = cardRect.centerY()
        sweepPaint.alpha = (OPAQUE * a).toInt()
        canvas.save()
        canvas.translate(x, y)
        canvas.drawRoundRect(cardRect.left - x, cardRect.top - y, cardRect.right - x, cardRect.bottom - y,
            radius, radius, sweepPaint)
        canvas.restore()
    }

    /** The PR card, as laid out by [layoutPrCard]: it rises in, then the count, the sweep and the chip play. */
    private fun drawPrCard(canvas: Canvas, t: Float, alpha: Float) {
        canvas.save()
        val a = alpha * applyRise(canvas, t, CARD_RISE_AT_MS)
        if (a <= 0f) {
            canvas.restore()
            return
        }
        val radius = dp(CARD_PR_RADIUS_DP)
        cardPaint.color = withAlpha(cardFill or Color.BLACK, a * CARD_PR_FILL_ALPHA)
        canvas.drawRoundRect(cardRect, radius, radius, cardPaint)
        ringPaint.color = withAlpha(accent, a * RING_ALPHA)
        val ringRadius = radius + ringPaint.strokeWidth / 2f
        canvas.drawRoundRect(ringRect, ringRadius, ringRadius, ringPaint)
        cardStroke.strokeWidth = dp(PR_STROKE_DP)
        cardStroke.color = withAlpha(accent, a * PR_STROKE_ALPHA)
        val strokeRadius = radius - cardStroke.strokeWidth / 2f
        canvas.drawRoundRect(strokeRect, strokeRadius, strokeRadius, cardStroke)
        drawSweep(canvas, t, a, radius)
        val cx = cardRect.centerX()
        // Eyebrow pill and the exercise.
        pillPaint.color = withAlpha(accent, a)
        val pillRadius = pillRect.height() / 2f
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillPaint)
        eyebrowPaint.color = withAlpha(onAccent, a)
        canvas.drawText(eyebrowText, 0, eyebrowText.length, cx, pillBaseline, eyebrowPaint)
        headlinePaint.color = withAlpha(cardText, a)
        canvas.drawText(headlineText, 0, headlineText.length, cx, cardRect.top + dp(EXERCISE_BASELINE_DP), headlinePaint)
        val c = card
        if (c != null) {
            val counted = PrCelebration.countedTenths(c.countFromTenths, c.countToTenths, c.countStepTenths,
                (t - COUNT_AT_MS) / COUNT_MS)
            if (counted != shownCount) {
                shownCount = counted
                if (countsLeft) {
                    leftStart = PrCelebration.writeTenths(counted, leftChars)
                } else {
                    rightStart = PrCelebration.writeTenths(counted, rightChars)
                }
            }
            heroPaint.textAlign = Paint.Align.RIGHT
            heroPaint.color = withAlpha(heroInk, a)
            canvas.drawText(leftChars, leftStart, leftChars.size - leftStart, heroLeftEnd, heroBaseline, heroPaint)
            unitPaint.color = withAlpha(heroInk, a)
            canvas.drawText(unitText, heroUnitX, heroBaseline, unitPaint)
            if (c.weightTenths != null) {
                timesPaint.color = withAlpha(cardMuted, a)
                canvas.drawText(TIMES, heroTimesX, heroBaseline, timesPaint)
                heroPaint.textAlign = Paint.Align.LEFT
                heroPaint.color = withAlpha(cardText, a)
                canvas.drawText(rightChars, rightStart, rightChars.size - rightStart, heroRightX, heroBaseline, heroPaint)
            }
        }
        drawChip(canvas, t, a)
        if (bestText.isNotEmpty()) {
            detailPaint.color = withAlpha(cardMuted, a)
            canvas.drawText(bestText, 0, bestText.length, bestCx, bestBaseline, detailPaint)
        }
        if (awardLineText.isNotEmpty()) {
            val lineIn = min(1f, max(0f, (t - awardLineAtMs) / CARD_FADE_IN_MS))
            linePaint.color = withAlpha(goldInk, a * lineIn)
            canvas.drawText(awardLineText, 0, awardLineText.length, cx, cardRect.top + dp(PR_AWARD_BASELINE_DP), linePaint)
        }
        canvas.restore()
    }

    /** The gain chip pops in (an up arrow and "+10 lb" on a soft accent fill). */
    private fun drawChip(canvas: Canvas, t: Float, a: Float) {
        if (chipText.isEmpty()) return
        val p = min(1f, max(0f, (t - CHIP_AT_MS) / CHIP_MS))
        if (p <= 0f) return
        val scale = CHIP_START_SCALE + (1f - CHIP_START_SCALE) * PrCelebration.backOut(p)
        val ca = a * p
        canvas.save()
        canvas.scale(scale, scale, chipRect.centerX(), chipRect.centerY())
        chipPaint.color = withAlpha(accent, ca * CHIP_FILL_ALPHA)
        val r = chipRect.height() / 2f
        canvas.drawRoundRect(chipRect, r, r, chipPaint)
        // The arrow in its 24-unit icon box: a stem and two wings meeting at the tip.
        val u = dp(ARROW_DP) / ARROW_BOX
        val ax = chipRect.left + dp(PILL_PAD_DP)
        val ay = chipRect.centerY() - dp(ARROW_DP) / 2f
        val tipX = ax + ARROW_MID * u
        val tipY = ay + ARROW_TIP * u
        arrowPaint.color = withAlpha(chipInk, ca)
        canvas.drawLine(tipX, ay + ARROW_TAIL * u, tipX, tipY, arrowPaint)
        canvas.drawLine(tipX - ARROW_WING * u, ay + ARROW_MID * u, tipX, tipY, arrowPaint)
        canvas.drawLine(tipX + ARROW_WING * u, ay + ARROW_MID * u, tipX, tipY, arrowPaint)
        chipTextPaint.color = withAlpha(chipInk, ca)
        canvas.drawText(chipText, 0, chipText.length, chipTextX, chipBaseline, chipTextPaint)
        canvas.restore()
    }

    private fun drawCard(canvas: Canvas, t: Float, alpha: Float, st: Style) {
        val start = when (st) {
            Style.PR, Style.AWARD_BIG -> CARD_DELAY_MS
            Style.FIRST_TIME, Style.AWARD_SMALL -> 0f
        }
        val inT = min(1f, max(0f, (t - start) / CARD_FADE_IN_MS))
        val a = alpha * inT
        if (a <= 0f) return
        val radius = dp(CARD_RADIUS_DP)
        cardPaint.color = withAlpha(cardFill, a * CARD_FILL_ALPHA)
        canvas.drawRoundRect(cardRect, radius, radius, cardPaint)
        cardStroke.strokeWidth = dp(CARD_STROKE_DP)
        cardStroke.color = withAlpha(when (st) {
            Style.PR, Style.FIRST_TIME -> accent
            Style.AWARD_BIG, Style.AWARD_SMALL -> goldInk
        }, a)
        canvas.drawRoundRect(cardRect, radius, radius, cardStroke)
        val cx = cardRect.centerX()
        when (st) {
            Style.PR -> Unit // Never reached: onDraw sends a PR to drawPrCard (kept for exhaustiveness).
            Style.FIRST_TIME -> {
                headlinePaint.color = withAlpha(cardText, a)
                val baseline = cardRect.centerY() - (headlinePaint.descent() + headlinePaint.ascent()) / 2f
                canvas.drawText(headlineText, 0, headlineText.length, cx, baseline, headlinePaint)
            }
            Style.AWARD_BIG -> {
                headlinePaint.color = withAlpha(goldInk, a)
                canvas.drawText(headlineText, 0, headlineText.length, cx, cardRect.top + dp(BASELINE_AWARD_HEADLINE_DP), headlinePaint)
                detailPaint.color = withAlpha(cardText, a)
                canvas.drawText(detailText, 0, detailText.length, cx, cardRect.top + dp(BASELINE_AWARD_DETAIL_DP), detailPaint)
                val counted = PrCelebration.countedScore(scoreFrom, scoreTo, (t - scoreCountFromMs) / SCORE_COUNT_MS)
                if (counted != shownScore) {
                    shownScore = counted
                    scoreStart = PrCelebration.writeScore(counted, scoreChars)
                }
                linePaint.color = withAlpha(cardMuted, a)
                canvas.drawText(scoreChars, scoreStart, scoreChars.size - scoreStart, cx, cardRect.top + dp(BASELINE_LINE_DP), linePaint)
            }
            Style.AWARD_SMALL -> {
                headlinePaint.color = withAlpha(goldInk, a)
                canvas.drawText(headlineText, 0, headlineText.length, cx, cardRect.top + dp(BASELINE_SMALL_HEADLINE_DP), headlinePaint)
                detailPaint.color = withAlpha(cardText, a)
                canvas.drawText(detailText, 0, detailText.length, cx, cardRect.top + dp(BASELINE_SMALL_DETAIL_DP), detailPaint)
            }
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
        const val MEDAL_DP = 96f
        const val MEDAL_POP_MS = 450f
        const val CONFETTI_DELAY_MS = 180f
        const val CARD_DELAY_MS = 220f
        const val CARD_FADE_IN_MS = 220f
        const val FADE_MS = 400f
        const val KEEP_CLEAR_MARGIN_PX = 8f
        const val EARLIER_KEYS = 8
        /** An in-place update keeps the card up at least this long after the new line arrives. */
        const val UPDATE_MIN_VISIBLE_MS = 1200f
        const val SCORE_COUNT_MS = 1200f
        const val SHINE_START_MS = 300f
        const val SHINE_MS = 550f
        /** Shine band width, as a fraction of the medal bitmap, and its slant in degrees. */
        const val SHINE_BAND = 0.22f
        const val SHINE_ANGLE = 25f
        /** The disc's center and face radius in ic_award_medal, as fractions of its 24-unit box. */
        const val DISC_CX = 12f / 24f
        const val DISC_CY = 15f / 24f
        const val DISC_R = 6.5f / 24f
        const val SHINE_PEAK_AT = 0.5f
        const val OPAQUE = 255
        /** The pop is fully opaque halfway through. */
        const val POP_FADE_IN_RATE = 2f
        const val HALF = 0.5f
        const val MS_PER_S = 1000f

        // --- The PR pop-up (every value below is the approved mockup's). ---

        // Trophy.
        const val TROPHY_DP = 120f
        const val TROPHY_GAP_DP = 12f
        const val TROPHY_POP_MS = 480f
        /** The trophy starts tilted this far and straightens as it pops. */
        const val TROPHY_TILT_DEG = -12f
        const val BOB_DP = 3f
        const val BOB_PERIOD_MS = 380f

        // Glow behind the trophy.
        const val GLOW_DP = 300f
        const val GLOW_START_SCALE = 0.55f
        const val GLOW_PULSE = 0.15f
        const val GLOW_PULSE_MS = 260f
        const val GLOW_CORE_ALPHA = 0.45f
        const val GLOW_MID_ALPHA = 0.18f
        const val GLOW_MID_AT = 0.38f
        const val GLOW_END_AT = 0.68f
        const val GLOW_CORNER_RATIO = 1.4142f

        // Confetti: 36 from the trophy and 18 from each of the card's top corners (awards: one burst).
        const val TROPHY_BURST = 36
        const val CORNER_BURST = 18
        const val TROPHY_ANGLE_FROM = -160f
        const val TROPHY_ANGLE_TO = -20f
        const val TROPHY_SPEED_FROM_DP = 450f
        const val TROPHY_SPEED_TO_DP = 900f
        const val TROPHY_BURST_AT_MS = 150f
        const val CORNER_ANGLE_FROM = -80f
        const val CORNER_ANGLE_TO = -48f
        const val CORNER_SPEED_FROM_DP = 700f
        const val CORNER_SPEED_TO_DP = 1150f
        const val CORNER_BURST_AT_MS = 260f
        const val CORNER_INSET_X_DP = 18f
        const val CORNER_INSET_Y_DP = 16f
        const val HALF_TURN = 180f
        const val FULL_TURN_RAD = 6.28f
        /** Air drag (1/s) and gravity: pieces slow, then float down. */
        const val CONFETTI_DRAG = 2.1f
        const val CONFETTI_GRAVITY_DP = 1250f
        /** Confetti fades out over this distance before it leaves the free band (design F7). */
        const val CONFETTI_FADE_DP = 140f
        const val CONFETTI_MARGIN_DP = 30f
        const val CONFETTI_SWAY_DP = 12f
        const val SWAY_RATE = 5f
        const val SWAY_SETTLE = 2f
        const val FLIP_RATE = 8f
        /** The thinnest a flipping dot gets, so its canvas scale never reaches zero. */
        const val DOT_MIN_FLIP = 0.05f
        const val SPIN_DEG_PER_S = 600f
        const val STREAMER_EVERY = 6
        const val DOT_EVERY = 3
        const val STREAMER_W_DP = 3f
        const val STREAMER_H_DP = 16f
        const val DOT_DP = 8f
        const val PAPER_W_DP = 9f
        const val PAPER_W_SPREAD_DP = 5f
        const val PAPER_H_DP = 5f
        const val PAPER_H_SPREAD_DP = 3f
        /** Confetti shades by share: 40% base, 20% light, 15% dark, 15% the extra colour, 10% white. */
        val SHADE_SHARES = floatArrayOf(0.4f, 0.6f, 0.75f, 0.9f)
        /** Confetti shades: the base color mixed toward white / black by these fractions. */
        const val SHADE_LIGHT = 0.45f
        const val SHADE_DARK = 0.35f

        // Card (positions in dp from the card's top).
        const val CARD_PR_WIDE_DP = 600f
        const val CARD_PR_DP = 224f
        const val CARD_PR_AWARD_DP = 260f
        const val CARD_PR_RADIUS_DP = 24f
        const val CARD_PR_FILL_ALPHA = 0.93f
        const val PR_TEXT_INSET_DP = 48f
        const val PR_STROKE_DP = 1.5f
        const val PR_STROKE_ALPHA = 0.65f
        const val RING_DP = 4f
        const val RING_ALPHA = 0.08f
        const val CARD_RISE_AT_MS = 200f
        const val CARD_RISE_MS = 320f
        const val CARD_RISE_DP = 28f
        const val CARD_START_SCALE = 0.94f
        const val CARD_FADE_IN_RATE = 1.6f
        const val PR_AWARD_BASELINE_DP = 240f

        // Sweep across the card.
        const val SWEEP_AT_MS = 700f
        const val SWEEP_MS = 650f
        const val SWEEP_DP = 140f
        /** The band's center starts this far left of the card and travels the card's width plus this. */
        const val SWEEP_FROM_DP = 90f
        const val SWEEP_EXTRA_TRAVEL_DP = 320f
        const val SWEEP_ALPHA = 0.14f
        /** tan(-20°): the sweep leans like the mockup's skewX(-20deg). */
        const val SWEEP_SKEW = -0.364f

        // Eyebrow pill and exercise.
        const val PILL_TOP_DP = 20f
        const val PILL_DP = 30f
        const val PILL_PAD_DP = 14f
        const val EYEBROW_DP = 14f
        const val EYEBROW_TRACKING = 0.16f
        const val EXERCISE_DP = 24f
        const val EXERCISE_BASELINE_DP = 83f

        // Hero line and its count-up.
        const val HERO_DP = 64f
        const val UNIT_DP = 28f
        const val TIMES_DP = 44f
        const val HERO_GAP_DP = 10f
        const val HERO_TRACKING = -0.02f
        const val HERO_BASELINE_DP = 150f
        const val TIMES = "×"
        const val TABULAR_FIGURES = "tnum"
        const val COUNT_AT_MS = 350f
        const val COUNT_MS = 520f

        // Gain chip and the old best.
        const val CHIP_TOP_DP = 172f
        const val CHIP_DP = 34f
        const val CHIP_TEXT_DP = 18f
        const val CHIP_AT_MS = 850f
        const val CHIP_MS = 260f
        const val CHIP_START_SCALE = 0.6f
        const val CHIP_FILL_ALPHA = 0.16f
        const val ARROW_DP = 16f
        const val ARROW_GAP_DP = 6f
        /** The arrow icon's 24-unit box: tip, middle, tail and wing reach, and its stroke as a share of its size. */
        const val ARROW_BOX = 24f
        const val ARROW_TIP = 5f
        const val ARROW_MID = 12f
        const val ARROW_TAIL = 19f
        const val ARROW_WING = 7f
        const val ARROW_STROKE = 3f / 24f
        const val ROW_GAP_DP = 12f
        const val BEST_DP = 17f

        // --- The other cards, in dp: the values #144 shipped. ---
        const val HEADLINE_AWARD_DP = 36f
        const val HEADLINE_SMALL_DP = 22f
        const val DETAIL_DP = 22f
        const val DETAIL_SMALL_DP = 20f
        /** The third line: a PR's award line or the award card's score. */
        const val LINE_DP = 20f
        const val CARD_SIDE_MARGIN_DP = 48f
        const val CARD_TEXT_INSET_DP = 40f
        const val CARD_WIDE_DP = 640f
        const val CARD_NARROW_DP = 460f
        const val CARD_TALL_DP = 156f
        const val CARD_NOTE_DP = 64f
        const val CARD_SMALL_DP = 96f
        const val CARD_RADIUS_DP = 20f
        const val CARD_STROKE_DP = 2.5f
        const val CARD_FILL_ALPHA = 0.94f
        const val ICON_GAP_DP = 16f
        const val BAND_MARGIN_DP = 8f
        // Text baselines from the card's top.
        const val BASELINE_AWARD_HEADLINE_DP = 52f
        const val BASELINE_AWARD_DETAIL_DP = 94f
        const val BASELINE_LINE_DP = 134f
        const val BASELINE_SMALL_HEADLINE_DP = 40f
        const val BASELINE_SMALL_DETAIL_DP = 74f
    }
}
