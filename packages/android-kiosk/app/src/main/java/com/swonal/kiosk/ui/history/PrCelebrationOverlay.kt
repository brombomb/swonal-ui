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
import android.graphics.Path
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
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The PR celebration (docs/history-design.md §14). A PR: a filled trophy in the lifter's colour pops
 * in over a soft glow and bobs, 72 confetti fire from it and from the card's top corners, and the
 * card rises in: a "NEW PR" eyebrow, the exercise, the lift as a big number counting up from the old
 * best ("145 → 155 lb × 6"), a gain chip ("+10 lb") and "Best was 145 lb × 6"; one light sweep
 * crosses it. About 3 s, then it fades. A "first time" set gets only a small note card. A big award:
 * the award's medal (its icon on a disc in its tier's metal, on a ribbon in the lifter's colour) pops
 * over a soft glow with sparkles, two glints and gold confetti, and its card rises in: "AWARD
 * UNLOCKED", the title, a points chip, "+K more" with the next award's mini badge, tier pips and the
 * score counting up with a floating "+N". A small award is a compact toast (icon badge, title,
 * points, one sweep, three sparkles). A PR that also earned an award grows a gold tray under its card
 * (a mini medal, the title and points), and the block glides to its new place instead of jumping.
 * Each kind is a [PrCelebration.Style], decided once per show by [PrCelebration.styleOf]; an event
 * whose key matches the one playing updates it in place ([PrCelebration.updateAction]).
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
 * grey bitmaps at [PrCelebration.MEDAL_RASTER_SCALE] (at least the pop's peak) and only scaled down
 * while drawing; their colours (the trophy's [PrCelebration.PrInks.trophy], the medal's metal, the
 * ribbon's colour) are colour filters chosen per show. The medal's shading and glints and the card's
 * sweep are prebuilt gradients moved by translating the canvas and drawn through the disc's circle or
 * the card's own rounded rectangle (no clip path, no per-frame shader change); the glow is one radial
 * gradient built per show, and the sparkles are one prebuilt path.
 *
 * Reusable parts: [emitConfetti] (an emitter of the one confetti set, with [confettiDrag],
 * [confettiGravity] and shades per show, faded by [PrCelebration.bandFade]), [applyRise] (a card
 * rising in), [drawCardBody] (a card's fill, stroke and halo), [drawSweep] (a light sweep across a
 * card), [drawSparkles] (sparkles twinkling around a point) and [PrCelebration.writeTenths] /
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
    // The award looks' colours ([PrCelebration.awardInks]), chosen per show.
    /** Award gold for text, strokes and halos on a card. */
    private var goldInk: Int = AwardColors.GOLD
    /** The points chip's text on its gold fill. */
    private var goldChipInk: Int = AwardColors.GOLD
    /** An icon badge's fill, and its gold ring. */
    private var badgeFill: Int = Color.DKGRAY
    private var ringInk: Int = AwardColors.GOLD
    /** The tier pips: the medal's metal, readable on the card. */
    private var pipInk: Int = AwardColors.GOLD

    // Text, laid out once per show (ellipsized to the card width).
    private val headlinePaint = centeredText()
    private val detailPaint = centeredText()
    private var headlineText: CharSequence = ""
    /** When the award joined a PR card (elapsed ms): its tray slides out then (after the card's rise). */
    private var awardAtMs = 0f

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

    // The award looks' parts (the big card, the small toast or a PR card's tray: one at a time),
    // measured and placed once per layout (layoutAwardCard, layoutCompact).
    private val awardEyebrowPaint = centeredText()
    private val awardTitlePaint = centeredText()
    private val pointsPaint = centeredText()
    private val morePaint = centeredText()
    private val tierPaint = centeredText()
    private val scoreLabelPaint = centeredText()
    private val scorePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { fontFeatureSettings = TABULAR_FIGURES }
    private val plusPaint = centeredText()
    /** The award's icon (on the medal, the toast's badge or the tray's mini medal) and the next one's. */
    private val iconPaint = centeredText()
    private val moreIconPaint = centeredText()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    /** A four-point sparkle of radius 1 around the origin, built once: a frame only moves and scales it. */
    private val star = Path().apply {
        moveTo(0f, -1f)
        cubicTo(STAR_NEAR, -STAR_FAR, STAR_FAR, -STAR_NEAR, 1f, 0f)
        cubicTo(STAR_FAR, STAR_NEAR, STAR_NEAR, STAR_FAR, 0f, 1f)
        cubicTo(-STAR_NEAR, STAR_FAR, -STAR_FAR, STAR_NEAR, -1f, 0f)
        cubicTo(-STAR_FAR, -STAR_NEAR, -STAR_NEAR, -STAR_FAR, 0f, -1f)
        close()
    }
    /** Whether this layout has an award (a PR card's tray, or the award looks). */
    private var hasAward = false
    private var awardEyebrow: CharSequence = ""
    private var awardTitle: CharSequence = ""
    private var pointsText = ""
    private var moreText = ""
    private var tierText = ""
    private var plusText = ""
    private var awardIcon = ""
    private var moreIcon = ""
    private val pointsRect = RectF()
    private val trayRect = RectF()
    private var eyebrowX = 0f
    private var eyebrowBaseline = 0f
    /** The big card's eyebrow sparkles: their distance from its centre, and their height. */
    private var eyebrowStarDx = 0f
    private var eyebrowCy = 0f
    private var titleX = 0f
    private var titleBaseline = 0f
    private var pointsBaseline = 0f
    private var rowCy = 0f
    private var moreBadgeCx = 0f
    private var moreX = 0f
    private var moreBaseline = 0f
    private var moreIconBaseline = 0f
    private var pipCount = 0
    private var pipsOn = 0
    private var pipsX = 0f
    private var pipsCy = 0f
    private var tierX = 0f
    private var tierBaseline = 0f
    private var dividerY = 0f
    private var scoreLabelX = 0f
    private var scoreX = 0f
    private var scoreBaseline = 0f
    private var plusX = 0f
    private var plusBaseline = 0f
    /** The icon's centre: the toast's badge or the tray's mini medal (the big medal's is on its disc). */
    private var badgeCx = 0f
    private var badgeCy = 0f
    /** From an icon's centre to its baseline, for [iconPaint]. */
    private var iconDrop = 0f

    // The award card's counting score: rewritten into one buffer only when the shown number changes.
    private var scoreFrom = 0
    private var scoreTo = 0
    /** The set's own gain ("+N"): what it added, also when an in-place update counts on from the screen. */
    private var scoreGain = 0
    private val scoreChars = CharArray(PrCelebration.SCORE_BUFFER_CHARS)
    private var scoreStart = scoreChars.size
    private var shownScore = Int.MIN_VALUE
    /** When the count-up starts (elapsed ms): its place in the show, or the in-place update. */
    private var scoreCountFromMs = SCORE_AT_MS

    /**
     * An in-place update that moves the block (a PR card's tray arriving): how far it was from its new
     * place, and when; it glides there over [GLIDE_MS] instead of jumping. 0: no glide.
     */
    private var glideFromPx = 0f
    private var glideAtMs = 0f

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
    /** The glow circle's radius (px), set with its shader. */
    private var glowRadius = 0f
    /** The medal's disc (multiplied by the award's metal per show) and ribbon (by the lifter's colour). */
    private var medalBitmap: Bitmap? = null
    private var ribbonBitmap: Bitmap? = null
    private val medalPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var shine: LinearGradient? = null
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** The disc's light and dark sides, over its face: one gradient per medal size. */
    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Confetti: one preallocated set that every emitter of a show writes into.
    private val random = Random()
    private var confettiCount = 0
    /** Air drag (1/s) and gravity (px/s²) for this show's confetti. */
    private var confettiDrag = CONFETTI_DRAG
    private var confettiGravity = 0f
    /** This show's shade shares ([SHADE_SHARES] or [AWARD_SHADE_SHARES]): one of two constant arrays. */
    private var confettiShares = SHADE_SHARES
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
     * An event with the key and style of the one still playing updates it in place instead (an award's
     * tray joining a PR card); one whose same-key, same-style celebration already ended, or whose key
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

    /**
     * This show's colours (never per frame): the text inks, the trophy's and ribbon's tint, the
     * medal's metal, the award inks and the glow. Reads [event] and [style], set just before.
     */
    private fun applyColors(palette: SwonalPalette, lifterAccent: Int) {
        cardFill = palette.bgDialog
        cardText = palette.textPrimary
        // Any hex can be a lifter's accent: made opaque, and checked against what it is drawn on.
        val inks = PrCelebration.prInks(lifterAccent, palette.isDark, cardFill, cardText, palette.bgCanvas)
        accent = inks.accent
        heroInk = inks.hero
        chipInk = inks.chip
        onAccent = inks.onAccent
        cardMuted = palette.textMuted
        trophyPaint.colorFilter = PorterDuffColorFilter(inks.trophy, PorterDuff.Mode.MULTIPLY)
        // The medal's ribbon in the lifter's colour, held to the trophy's floor against the screen.
        ribbonPaint.colorFilter = PorterDuffColorFilter(inks.trophy, PorterDuff.Mode.MULTIPLY)
        // The medal's metal follows the trophy case's rule; every gold ink is checked on what it is drawn on.
        val metal = awardOf(event)?.metal ?: AwardMetal.GOLD
        val metalColor = PrCelebration.metalColor(metal)
        medalPaint.colorFilter = PorterDuffColorFilter(metalColor, PorterDuff.Mode.MULTIPLY)
        val award = PrCelebration.awardInks(metal, palette.isDark, cardFill, cardText, palette.bgElevated)
        goldInk = award.gold
        goldChipInk = award.chip
        badgeFill = award.badgeFill
        ringInk = award.ring
        pipInk = award.pip
        when (style) {
            Style.AWARD_BIG -> prepareGlow(metalColor, AWARD_GLOW_CORE_ALPHA, AWARD_GLOW_MID_ALPHA, AWARD_GLOW_MID_AT)
            Style.PR, Style.FIRST_TIME, Style.AWARD_SMALL -> prepareGlow(accent, GLOW_CORE_ALPHA, GLOW_MID_ALPHA, GLOW_MID_AT)
        }
    }

    /** The top award an event shows: an award card's, a PR card's tray's, or none. */
    private fun awardOf(event: PrCelebration.Event?): PrCelebration.AwardSummary? = when (event) {
        is PrCelebration.Award -> event.summary
        is PrCelebration.Celebrate -> event.award
        is PrCelebration.FirstTime, null -> null
    }

    /** The glow behind the trophy or medal in [color]: a radial gradient around the origin, moved by the canvas. */
    private fun prepareGlow(color: Int, coreAlpha: Float, midAlpha: Float, midAt: Float) {
        // The mockup's CSS circle gradient reaches the box's corner (√2 × its half-width); the circle drawn
        // stays GLOW_DP across and the gradient has faded out before its edge.
        glowRadius = dp(GLOW_DP) / 2f
        glowPaint.shader = RadialGradient(
            0f, 0f, glowRadius * GLOW_CORNER_RATIO,
            intArrayOf(withAlpha(color, coreAlpha), withAlpha(color, midAlpha), withAlpha(color, 0f)),
            floatArrayOf(0f, midAt, GLOW_END_AT),
            Shader.TileMode.CLAMP
        )
    }

    /** On screen and not yet fading out (a deferred first start counts as playing). */
    private fun isPlaying(): Boolean =
        event != null && (animator == null || elapsedMs < durationMs - FADE_MS)

    /**
     * Same key, same style, still playing: swap the text in without restarting the animation. A PR
     * card's tray slides out below it and the block stays put while it still fits the free band, else
     * it glides to its new place (see [layoutFor]); the card stays up long enough to read the award.
     */
    private fun updateInPlace(event: PrCelebration.Event, palette: SwonalPalette, lifterAccent: Int) {
        if (event == this.event) return // Delivered twice: nothing new to show or say.
        val previous = this.event
        this.event = event
        applyColors(palette, lifterAccent)
        announceForAccessibility(PrCelebration.updateAnnouncement(event))
        if (animator == null) return // Not started yet: the pending start lays the new event out.
        layoutFor(event, keepAnchor = true)
        // The tray slides out when the award first joins; a later update to it never replays the slide.
        if (awardOf(previous) == null) awardAtMs = elapsedMs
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
        awardAtMs = 0f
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
     * views, the band read afresh each time. [keepAnchor] (an in-place update): keep the block where it
     * is while it still fits in the band, else place it afresh ([PrCelebration.blockTop]) and glide it
     * there; either way the confetti keeps its burst point.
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
        headlinePaint.textSize = dp(when (st) {
            Style.PR -> EXERCISE_DP
            Style.FIRST_TIME, Style.AWARD_BIG, Style.AWARD_SMALL -> HEADLINE_SMALL_DP
        })
        detailPaint.typeface = SwonalFonts.interSemiBold(context)
        detailPaint.textSize = dp(BEST_DP)
        val cardWidth = min(w - dp(CARD_SIDE_MARGIN_DP), dp(when (st) {
            Style.PR, Style.AWARD_BIG -> CARD_PR_WIDE_DP
            Style.FIRST_TIME -> CARD_NARROW_DP
            Style.AWARD_SMALL -> TOAST_WIDE_DP
        }))
        val textWidth = cardWidth - dp(when (st) {
            Style.PR, Style.AWARD_BIG -> PR_TEXT_INSET_DP
            Style.FIRST_TIME, Style.AWARD_SMALL -> CARD_TEXT_INSET_DP
        })
        val award = awardOf(event)
        hasAward = award != null
        when (event) {
            is PrCelebration.Celebrate -> Unit // Measured once the card is placed (layoutPrCard).
            is PrCelebration.FirstTime ->
                headlineText = TextUtils.ellipsize(event.note, headlinePaint, textWidth, TextUtils.TruncateAt.END)
            is PrCelebration.Award -> {
                if (keepAnchor && shownScore != Int.MIN_VALUE) {
                    // Updated in place: count on from the number on screen, starting now.
                    scoreFrom = shownScore
                    scoreCountFromMs = max(SCORE_AT_MS, elapsedMs)
                } else {
                    scoreFrom = event.scoreFrom
                    scoreCountFromMs = SCORE_AT_MS
                }
                scoreTo = event.scoreTo
                scoreGain = event.scoreTo - event.scoreFrom
            }
        }
        val cardHeight = dp(when (st) {
            Style.PR -> CARD_PR_DP
            Style.AWARD_BIG -> CARD_AWARD_DP
            Style.FIRST_TIME -> CARD_NOTE_DP
            Style.AWARD_SMALL -> TOAST_DP
        })
        val iconSize = dp(when (st) {
            Style.PR -> TROPHY_DP
            Style.AWARD_BIG -> MEDAL_DP
            Style.FIRST_TIME, Style.AWARD_SMALL -> 0f
        })
        val gap = dp(when (st) {
            Style.PR, Style.AWARD_BIG -> ICON_GAP_DP
            Style.FIRST_TIME, Style.AWARD_SMALL -> 0f
        })
        // A PR card's tray shows below the card, past the part tucked under it.
        val tray = if (event is PrCelebration.Celebrate && award != null) dp(TRAY_DP - TRAY_TUCK_DP) else 0f
        val left = (w - cardWidth) / 2f
        val block = iconSize + gap + cardHeight + tray
        val shownTop = cardRect.top - iconSize - gap
        val anchorTop = if (keepAnchor) shownTop else null
        val blockTop = PrCelebration.blockTop(bandTop, bandBottom, dp(BAND_MARGIN_DP), block, anchorTop)
        // Moved in place: glide from where it is drawn now (mid-glide included) instead of jumping.
        glideFromPx = if (keepAnchor) glideOffset(elapsedMs) + shownTop - blockTop else 0f
        glideAtMs = elapsedMs
        trophyCx = w / 2f
        trophyCy = blockTop + iconSize / 2f
        val cardTop = blockTop + iconSize + gap
        cardRect.set(left, cardTop, left + cardWidth, cardTop + cardHeight)
        if (event is PrCelebration.Celebrate) layoutPrCard(event, textWidth)
        if (award != null) {
            awardIcon = award.icon
            pointsText = PrCelebration.pointsText(award.points)
            val name = (event as? PrCelebration.Award)?.eyebrowName.orEmpty()
            when (st) {
                Style.AWARD_BIG -> layoutAwardCard(award, name, textWidth)
                Style.AWARD_SMALL -> layoutCompact(TOAST, cardRect, award, name)
                Style.PR -> {
                    // The tray, its top tucked under the card. The card already names a partner.
                    trayRect.set(cardRect.left + dp(TRAY_INSET_DP), cardRect.bottom - dp(TRAY_TUCK_DP),
                        cardRect.right - dp(TRAY_INSET_DP), cardRect.bottom - dp(TRAY_TUCK_DP) + dp(TRAY_DP))
                    layoutCompact(TRAY, trayRect, award, "")
                }
                Style.FIRST_TIME -> Unit // A first-time note never has an award.
            }
        }
        if (keepAnchor) return // The confetti keeps its burst point.
        fadeTop = if (bandTop > 0f) bandTop else Float.NEGATIVE_INFINITY
        burstX = trophyCx
        burstY = if (iconSize > 0f) trophyCy else cardRect.centerY()
    }

    /**
     * [eyebrow], or in partner mode "[eyebrow] · [name]" in [width] (only the name is shortened; with no
     * room for even an ellipsis, just [eyebrow], never a dangling separator).
     */
    private fun fitEyebrow(eyebrow: String, name: String, paint: TextPaint, width: Float): CharSequence {
        if (name.isEmpty()) return eyebrow
        val lead = eyebrow + PrCelebration.SEPARATOR
        val room = width - paint.measureText(lead)
        val shortName = if (room <= 0f) "" else TextUtils.ellipsize(name, paint, room, TextUtils.TruncateAt.END)
        return if (shortName.isEmpty()) eyebrow else lead + shortName
    }

    /** Sets [paint]'s face, size (dp) and tracking for this layout. */
    private fun setFont(paint: TextPaint, face: android.graphics.Typeface, sizeDp: Float, tracking: Float = 0f) {
        paint.typeface = face
        paint.textSize = dp(sizeDp)
        paint.letterSpacing = tracking
    }

    /** The baseline that centres [paint]'s text on [cy]. */
    private fun baselineAt(paint: TextPaint, cy: Float): Float = cy - (paint.ascent() + paint.descent()) / 2f

    /**
     * The big award card's parts in [cardRect], once per layout: the eyebrow between two sparkles (only
     * a partner's [name] is shortened), the title (the only part ever ellipsized), the points chip with
     * "+K more" and the next award's mini badge, the tier pips (ladders only), the divider and the score
     * row (measured for the wider end of the count, so it never moves while counting).
     */
    private fun layoutAwardCard(award: PrCelebration.AwardSummary, name: String, textWidth: Float) {
        val cx = cardRect.centerX()
        val top = cardRect.top
        val black = SwonalFonts.interBlack(context)
        val extraBold = SwonalFonts.interExtraBold(context)
        val bold = SwonalFonts.interBold(context)
        setFont(awardEyebrowPaint, black, AWARD_EYEBROW_DP, AWARD_EYEBROW_TRACKING)
        val starRoom = 2f * dp(EYEBROW_STAR_DP + EYEBROW_STAR_GAP_DP)
        awardEyebrow = fitEyebrow(PrCelebration.AWARD_EYEBROW, name, awardEyebrowPaint, textWidth - starRoom)
        eyebrowX = cx
        eyebrowCy = top + dp(AWARD_EYEBROW_CY_DP)
        eyebrowBaseline = baselineAt(awardEyebrowPaint, eyebrowCy)
        eyebrowStarDx = awardEyebrowPaint.measureText(awardEyebrow, 0, awardEyebrow.length) / 2f +
            dp(EYEBROW_STAR_GAP_DP + EYEBROW_STAR_DP / 2f)
        setFont(awardTitlePaint, black, AWARD_TITLE_DP, AWARD_TITLE_TRACKING)
        awardTitle = TextUtils.ellipsize(award.title, awardTitlePaint, textWidth, TextUtils.TruncateAt.END)
        titleX = cx
        titleBaseline = baselineAt(awardTitlePaint, top + dp(AWARD_TITLE_CY_DP))
        // The points chip, then "+K more" after the next award's mini badge, centred as one row.
        setFont(pointsPaint, extraBold, AWARD_POINTS_DP)
        setFont(morePaint, bold, MORE_DP)
        setFont(moreIconPaint, bold, MORE_ICON_DP)
        moreText = award.moreText
        moreIcon = if (moreText.isEmpty()) "" else award.moreIcon
        val chipWidth = pointsPaint.measureText(pointsText) + 2f * dp(PILL_PAD_DP)
        val badge = if (moreIcon.isEmpty()) 0f else dp(MORE_BADGE_DP) + dp(ROW_ITEM_GAP_DP)
        val moreWidth = if (moreText.isEmpty()) 0f else dp(ROW_ITEM_GAP_DP) + badge + morePaint.measureText(moreText)
        rowCy = top + dp(AWARD_ROW_CY_DP)
        val rowLeft = cx - (chipWidth + moreWidth) / 2f
        pointsRect.set(rowLeft, rowCy - dp(CHIP_DP) / 2f, rowLeft + chipWidth, rowCy + dp(CHIP_DP) / 2f)
        pointsBaseline = baselineAt(pointsPaint, rowCy)
        moreBadgeCx = pointsRect.right + dp(ROW_ITEM_GAP_DP + MORE_BADGE_DP / 2f)
        moreIconBaseline = baselineAt(moreIconPaint, rowCy)
        moreX = rowLeft + chipWidth + moreWidth - morePaint.measureText(moreText) / 2f
        moreBaseline = baselineAt(morePaint, rowCy)
        // Tier pips and their text: ladders only.
        setFont(tierPaint, bold, TIER_DP)
        tierText = award.tierText.orEmpty()
        pipCount = if (tierText.isEmpty()) 0 else min(award.tierCount, MAX_PIPS)
        pipsOn = min(award.tier, pipCount)
        val tierWidth = tierPaint.measureText(tierText)
        val pipsWidth = pipCount * dp(PIP_DP) + (pipCount - 1) * dp(PIP_GAP_DP)
        val tierRow = pipsWidth + dp(TIER_TEXT_GAP_DP) + tierWidth
        pipsCy = top + dp(PIPS_CY_DP)
        pipsX = cx - tierRow / 2f + dp(PIP_DP) / 2f
        tierX = cx + tierRow / 2f - tierWidth / 2f
        tierBaseline = baselineAt(tierPaint, pipsCy)
        dividerY = top + dp(DIVIDER_Y_DP)
        // The score row: "SCORE", the counting score (wide enough for either end) and "+N".
        setFont(scoreLabelPaint, extraBold, SCORE_LABEL_DP, SCORE_LABEL_TRACKING)
        setFont(scorePaint, extraBold, SCORE_DP)
        setFont(plusPaint, extraBold, PLUS_DP)
        val gain = scoreGain
        plusText = if (gain > 0) "+" + PrCelebration.groupedText(gain) else ""
        val labelWidth = scoreLabelPaint.measureText(SCORE_LABEL)
        val scoreWidth = max(scorePaint.measureText(PrCelebration.groupedText(scoreFrom)),
            scorePaint.measureText(PrCelebration.groupedText(scoreTo)))
        val plusWidth = if (plusText.isEmpty()) 0f else dp(SCORE_GAP_DP) + plusPaint.measureText(plusText)
        val scoreRow = labelWidth + dp(SCORE_GAP_DP) + scoreWidth + plusWidth
        val scoreCy = top + dp(SCORE_CY_DP)
        scoreLabelX = cx - scoreRow / 2f + labelWidth / 2f
        scoreX = cx - scoreRow / 2f + labelWidth + dp(SCORE_GAP_DP)
        scoreBaseline = baselineAt(scorePaint, scoreCy)
        plusX = scoreX + scoreWidth + plusWidth - plusPaint.measureText(plusText) / 2f
        plusBaseline = baselineAt(plusPaint, scoreCy)
        // The award's icon, centred on the medal's disc.
        setFont(iconPaint, bold, MEDAL_ICON_DP)
        iconDrop = baselineAt(iconPaint, 0f)
    }

    /**
     * A compact award look in [rect] ([spec]: the small toast, or a PR card's tray), once per layout:
     * the icon badge or mini medal, the eyebrow over the title (both shortened to the room left of the
     * points chip; in the eyebrow only a partner's [name]) and the points chip at the end.
     */
    private fun layoutCompact(spec: Compact, rect: RectF, award: PrCelebration.AwardSummary, name: String) {
        val cy = rect.top + dp(spec.centerY)
        badgeCx = rect.left + dp(spec.badgeX)
        badgeCy = cy
        setFont(iconPaint, SwonalFonts.interBold(context), spec.iconDp)
        iconDrop = baselineAt(iconPaint, 0f)
        setFont(pointsPaint, SwonalFonts.interExtraBold(context), spec.pointsDp)
        val chipWidth = pointsPaint.measureText(pointsText) + 2f * dp(spec.chipPad)
        val chipRight = rect.right - dp(spec.endPad)
        pointsRect.set(chipRight - chipWidth, cy - dp(spec.chipDp) / 2f, chipRight, cy + dp(spec.chipDp) / 2f)
        pointsBaseline = baselineAt(pointsPaint, cy)
        val textLeft = rect.left + dp(spec.textX)
        val room = pointsRect.left - dp(COMPACT_GAP_DP) - textLeft
        setFont(awardEyebrowPaint, SwonalFonts.interBlack(context), spec.eyebrowDp, spec.eyebrowTracking)
        awardEyebrow = fitEyebrow(PrCelebration.AWARD_EYEBROW, name, awardEyebrowPaint, room)
        eyebrowX = textLeft + awardEyebrowPaint.measureText(awardEyebrow, 0, awardEyebrow.length) / 2f
        eyebrowBaseline = baselineAt(awardEyebrowPaint, rect.top + dp(spec.eyebrowY))
        setFont(awardTitlePaint, if (spec.blackTitle) SwonalFonts.interBlack(context) else SwonalFonts.interExtraBold(context), spec.titleDp)
        awardTitle = if (room <= 0f) "" else TextUtils.ellipsize(award.title, awardTitlePaint, room, TextUtils.TruncateAt.END)
        titleX = textLeft + awardTitlePaint.measureText(awardTitle, 0, awardTitle.length) / 2f
        titleBaseline = baselineAt(awardTitlePaint, rect.top + dp(spec.titleY))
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
        eyebrowText = fitEyebrow(PrCelebration.PR_EYEBROW, c?.eyebrowName.orEmpty(), eyebrowPaint, textWidth - 2f * pad)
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
     * This show's confetti. A PR: [TROPHY_BURST] from the trophy and [CORNER_BURST] from each of the
     * card's top corners, fired inward and up; a big award: [AWARD_CONFETTI] from the medal, mostly
     * gold, a little lighter and slower. All drift with [confettiDrag] and fall with [confettiGravity].
     */
    private fun seedConfetti() {
        confettiCount = 0
        confettiDrag = CONFETTI_DRAG
        confettiGravity = dp(CONFETTI_GRAVITY_DP)
        confettiShares = SHADE_SHARES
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
                confettiDrag = AWARD_CONFETTI_DRAG
                confettiGravity = dp(AWARD_CONFETTI_GRAVITY_DP)
                confettiShares = AWARD_SHADE_SHARES
                setShades(gold, accent)
                emitConfetti(AWARD_CONFETTI, burstX, burstY, AWARD_ANGLE_FROM, AWARD_ANGLE_TO,
                    AWARD_SPEED_FROM_DP, AWARD_SPEED_TO_DP, CONFETTI_DELAY_MS)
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
            var shade = confettiShares.size
            for (s in confettiShares.indices) if (share < confettiShares[s]) { shade = s; break }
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
            // Every bitmap here is drawn scaled down (the tray's mini medal to about a third of the disc):
            // mipmaps keep edges from shimmering.
            bmp.setHasMipMap(true)
            bmp.prepareToDraw()
            bmp
        } catch (e: OutOfMemoryError) {
            bmp.recycle()
            null
        }
    }

    /**
     * Rasterizes the award medal like the trophy, at [PrCelebration.MEDAL_RASTER_SCALE] and again only if
     * its pixel size changes, so a frame only scales bitmaps down: its disc in greys (multiplied by the
     * award's metal per show through [medalPaint]'s filter) and its ribbon in greys (by the lifter's
     * colour through [ribbonPaint]'s). The disc's size depends only on the screen density, so attaching
     * is enough. Builds the disc's shading and glint gradients for that size.
     */
    private fun prepareMedal() {
        val px = ceil(dp(MEDAL_DP) * PrCelebration.MEDAL_RASTER_SCALE).toInt()
        if (px <= 0) return
        if (medalBitmap?.width != px) {
            // A new size: the disc first (keep the old set if there's no memory for it), then its ribbon.
            medalBitmap = AppCompatResources.getDrawable(context, R.drawable.ic_award_medal_disc)?.let { rasterize(it, px) } ?: return
            ribbonBitmap = null
            prepareMedalShaders(px)
        }
        // Only the ribbon is missing (it once had no memory): retried on its own if the view is re-attached.
        if (ribbonBitmap == null) {
            ribbonBitmap = AppCompatResources.getDrawable(context, R.drawable.ic_award_ribbon)?.let { rasterize(it, px) }
        }
    }

    /**
     * The disc's gradients for a [px] medal, around the origin; a frame only translates the canvas.
     * The shading: a light spot up-left fading to clear, then clear darkening to the far rim (the
     * mockup's light → metal → dark). The glint: a slanted light band.
     */
    private fun prepareMedalShaders(px: Int) {
        shadePaint.shader = RadialGradient(
            0f, 0f, px * SHADE_R,
            intArrayOf(withAlpha(Color.WHITE, SHADE_LIGHT_ALPHA), withAlpha(Color.WHITE, 0f),
                withAlpha(Color.BLACK, 0f), withAlpha(Color.BLACK, SHADE_DARK_ALPHA)),
            floatArrayOf(0f, SHADE_MID_AT, SHADE_MID_AT, 1f),
            Shader.TileMode.CLAMP
        )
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
     * Rasterizes the trophy like the medal: its body in greys (multiplied by the trophy tint, PrInks.trophy, per
     * show through [trophyPaint]'s filter, so white is the tint and each grey a darker shade) and,
     * untinted on top, its white highlight and star.
     */
    private fun prepareTrophy() {
        val px = ceil(dp(TROPHY_DP) * PrCelebration.MEDAL_RASTER_SCALE).toInt()
        if (px <= 0) return
        if (trophyBitmap?.width != px) {
            // A new size: the body first (keep the old pair if there's no memory for it), then its highlight.
            trophyBitmap = AppCompatResources.getDrawable(context, R.drawable.ic_trophy_pr)?.let { rasterize(it, px) } ?: return
            trophyHighlight = null
        }
        // Only the highlight is missing (it once had no memory): retried on its own if the view is re-attached.
        if (trophyHighlight == null) {
            trophyHighlight = AppCompatResources.getDrawable(context, R.drawable.ic_trophy_highlight)?.let { rasterize(it, px) }
        }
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
        // The block (not the confetti) gliding to a new place after an in-place update.
        val glide = glideOffset(t)
        when (st) {
            Style.PR -> {
                drawGlow(canvas, t, alpha, glide, trophyBitmap, TROPHY_POP_MS)
                drawConfetti(canvas, t, alpha)
                canvas.translate(0f, glide)
                drawTrophy(canvas, t, alpha)
                if (hasAward) drawTray(canvas, t, alpha)
                drawPrCard(canvas, t, alpha)
                if (hasAward) {
                    drawSparkles(canvas, TRAY_SPARKLES, badgeCx, badgeCy, t - trayAtMs(), TRAY_SPARKLE_MS, 0f, alpha)
                }
            }
            Style.AWARD_BIG -> {
                drawGlow(canvas, t, alpha, glide, medalBitmap, MEDAL_POP_MS)
                drawConfetti(canvas, t, alpha)
                canvas.translate(0f, glide)
                drawMedal(canvas, t, alpha)
                drawSparkles(canvas, AWARD_SPARKLES, trophyCx, trophyCy + dp(AWARD_SPARKLE_DROP_DP), t,
                    AWARD_SPARKLE_MS, AWARD_SPARKLE_AGAIN_MS, alpha)
                drawAwardCard(canvas, t, alpha)
            }
            Style.FIRST_TIME -> drawCard(canvas, t, alpha)
            Style.AWARD_SMALL -> {
                canvas.translate(0f, glide)
                drawToast(canvas, t, alpha)
                drawSparkles(canvas, TOAST_SPARKLES, badgeCx, badgeCy, t, TOAST_SPARKLE_MS, 0f, alpha)
            }
        }
        canvas.restore()
    }

    /** How far (px) the block is drawn from its place at [t]: easing from [glideFromPx] to 0 over [GLIDE_MS]. */
    private fun glideOffset(t: Float): Float {
        if (glideFromPx == 0f) return 0f
        return glideFromPx * (1f - PrCelebration.easeInOut((t - glideAtMs) / GLIDE_MS))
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

    /**
     * The glow behind the trophy or medal ([icon], [popMs]): grows with its pop, then pulses gently;
     * moved with the block by [glide].
     */
    private fun drawGlow(canvas: Canvas, t: Float, alpha: Float, glide: Float, icon: Bitmap?, popMs: Float) {
        if (icon == null) return // No memory for the trophy or medal: no halo around an empty spot.
        val popT = popProgress(t, popMs)
        if (popT <= 0f) return
        val scale = GLOW_START_SCALE + (1f - GLOW_START_SCALE) * min(1f, pop.getInterpolation(popT))
        val pulse = 1f - GLOW_PULSE + GLOW_PULSE * sin(t / GLOW_PULSE_MS)
        glowPaint.alpha = (OPAQUE * alpha * min(1f, popT * POP_FADE_IN_RATE) * pulse).toInt()
        canvas.save()
        canvas.translate(trophyCx, trophyCy + glide)
        canvas.scale(scale, scale)
        canvas.drawCircle(0f, 0f, glowRadius, glowPaint)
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

    /**
     * The medal pops in tilted like the trophy and bobs (scaled bitmaps, never re-rasterized): its ribbon,
     * its disc in the award's metal with its light and dark sides, two glints, and the award's icon.
     */
    private fun drawMedal(canvas: Canvas, t: Float, alpha: Float) {
        val disc = medalBitmap ?: return
        val popT = popProgress(t, MEDAL_POP_MS)
        val scale = pop.getInterpolation(popT)
        if (scale <= 0f) return
        val bob = if (popT >= 1f) sin((t - MEDAL_POP_MS) / MEDAL_BOB_PERIOD_MS) * dp(MEDAL_BOB_DP) else 0f
        val a = popAlpha(popT, alpha)
        val size = disc.width.toFloat()
        canvas.save()
        canvas.translate(trophyCx, trophyCy + bob)
        canvas.rotate((1f - popT) * MEDAL_TILT_DEG)
        canvas.scale(scale, scale)
        canvas.save()
        // The bitmaps are in raster pixels, centred on the medal.
        val raster = 1f / PrCelebration.MEDAL_RASTER_SCALE
        canvas.scale(raster, raster)
        val ribbon = ribbonBitmap
        if (ribbon != null) {
            ribbonPaint.alpha = a
            canvas.drawBitmap(ribbon, -size / 2f, -size / 2f, ribbonPaint)
        }
        medalPaint.alpha = a
        canvas.drawBitmap(disc, -size / 2f, -size / 2f, medalPaint)
        drawShade(canvas, a, size)
        drawShine(canvas, t, alpha, size)
        canvas.restore()
        iconPaint.alpha = a
        canvas.drawText(awardIcon, 0f, (DISC_CY - HALF) * dp(MEDAL_DP) + iconDrop, iconPaint)
        canvas.restore()
    }

    /**
     * The disc's light and dark sides: the prebuilt gradient, centred on the light spot by the canvas,
     * drawn through the disc's face. The canvas is centred on a [size]-pixel medal bitmap.
     */
    private fun drawShade(canvas: Canvas, a: Int, size: Float) {
        val cx = (DISC_CX - HALF) * size
        val cy = (DISC_CY - HALF) * size
        val lightX = cx + SHADE_DX * size
        val lightY = cy + SHADE_DY * size
        shadePaint.alpha = a
        canvas.save()
        canvas.translate(lightX, lightY)
        canvas.drawCircle(cx - lightX, cy - lightY, DISC_R * size, shadePaint)
        canvas.restore()
    }

    /**
     * A light band sweeping across the disc in two glints: the canvas is moved to the band's position
     * and the prebuilt gradient drawn through a circle the size of the disc's face, so nothing needs
     * clipping and the shader never changes per frame. [size] is the bitmap's width; the canvas is
     * centered on the bitmap and in its pixels.
     */
    private fun drawShine(canvas: Canvas, t: Float, alpha: Float, size: Float) {
        if (shine == null) return
        var sweep = (t - SHINE_START_MS) / SHINE_MS
        if (sweep >= 1f) sweep = (t - SHINE_AGAIN_MS) / SHINE_MS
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
     * A tray's mini medal at ([badgeCx], [badgeCy]): the medal's disc and shading scaled to
     * [TRAY_MEDAL_DP], and the award's icon on it. Without the disc's bitmap (no memory), an icon badge.
     */
    private fun drawMiniMedal(canvas: Canvas, a: Float) {
        val disc = medalBitmap
        if (disc == null) {
            drawBadge(canvas, badgeCx, badgeCy, dp(TRAY_MEDAL_DP) / 2f, dp(TRAY_RING_DP), awardIcon, iconPaint, badgeCy + iconDrop, a)
            return
        }
        val size = disc.width.toFloat()
        val k = dp(TRAY_MEDAL_DP) / (2f * DISC_OUTER_R * size)
        val alpha = (OPAQUE * a).toInt()
        canvas.save()
        canvas.translate(badgeCx, badgeCy)
        canvas.scale(k, k)
        // Centre the bitmap's disc, not the bitmap, on the badge.
        canvas.translate(-(DISC_CX - HALF) * size, -(DISC_CY - HALF) * size)
        medalPaint.alpha = alpha
        canvas.drawBitmap(disc, -size / 2f, -size / 2f, medalPaint)
        drawShade(canvas, alpha, size)
        canvas.restore()
        iconPaint.alpha = alpha
        canvas.drawText(awardIcon, badgeCx, badgeCy + iconDrop, iconPaint)
    }

    /**
     * A round icon badge of radius [r] at ([cx], [cy]): the badge fill, a gold ring [ring] wide (opaque:
     * its ink is checked at full strength on the fill) and [icon] drawn with [paint] on [baseline]. The
     * toast's badge, the "+K more" mini badge, and the tray's mini medal's stand-in.
     */
    private fun drawBadge(
        canvas: Canvas, cx: Float, cy: Float, r: Float, ring: Float,
        icon: String, paint: TextPaint, baseline: Float, a: Float
    ) {
        fillPaint.color = withAlpha(badgeFill, a)
        canvas.drawCircle(cx, cy, r, fillPaint)
        outlinePaint.strokeWidth = ring
        outlinePaint.color = withAlpha(ringInk, a)
        canvas.drawCircle(cx, cy, r - ring / 2f, outlinePaint)
        paint.alpha = (OPAQUE * a).toInt()
        canvas.drawText(icon, cx, baseline, paint)
    }

    /**
     * Sparkles twinkling around ([cx], [cy]): one per row of [rows] (angle, distance in dp, size in dp,
     * start in ms and 1 for white, else gold), each growing and shrinking over [durMs] as it turns, once
     * or (with [againMs]) twice. [t] is the time since the look started.
     */
    private fun drawSparkles(canvas: Canvas, rows: FloatArray, cx: Float, cy: Float, t: Float, durMs: Float, againMs: Float, alpha: Float) {
        if (alpha <= 0f) return
        for (r in 0 until rows.size / SPARKLE_FIELDS) {
            val o = r * SPARKLE_FIELDS
            for (k in 0 until SPARKLE_TIMES) {
                if (k > 0 && againMs <= 0f) break
                val q = (t - rows[o + SPARKLE_START] - k * againMs) / durMs
                if (q <= 0f || q >= 1f) continue
                val angle = Math.toRadians(rows[o].toDouble())
                val dist = dp(rows[o + SPARKLE_DIST])
                val color = if (rows[o + SPARKLE_WHITE] > 0f) Color.WHITE else goldInk
                drawStar(canvas, cx + (cos(angle) * dist).toFloat(), cy + (sin(angle) * dist).toFloat(),
                    dp(rows[o + SPARKLE_SIZE]) * sin(HALF_TURN_RAD * q), QUARTER_TURN * q, color, alpha)
            }
        }
    }

    /** One sparkle [size] across at ([x], [y]), turned [degrees]: the prebuilt path, moved and scaled by the canvas. */
    private fun drawStar(canvas: Canvas, x: Float, y: Float, size: Float, degrees: Float, color: Int, a: Float) {
        if (size <= 0f) return
        fillPaint.color = withAlpha(color, a)
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(degrees)
        canvas.scale(size / 2f, size / 2f)
        canvas.drawPath(star, fillPaint)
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
     * One light band crossing [rect] once, from [atMs] over [ms]: the prebuilt slanted gradient, moved by
     * the canvas and drawn through the card's own rounded rectangle, so it never shows outside the card.
     */
    private fun drawSweep(canvas: Canvas, t: Float, a: Float, rect: RectF, radius: Float, atMs: Float, ms: Float) {
        val p = (t - atMs) / ms
        if (p <= 0f || p >= 1f) return
        val x = rect.left - dp(SWEEP_FROM_DP) + (rect.width() + dp(SWEEP_EXTRA_TRAVEL_DP)) * p
        val y = rect.centerY()
        sweepPaint.alpha = (OPAQUE * a).toInt()
        canvas.save()
        canvas.translate(x, y)
        canvas.drawRoundRect(rect.left - x, rect.top - y, rect.right - x, rect.bottom - y, radius, radius, sweepPaint)
        canvas.restore()
    }

    /**
     * A card's body at [a]: [rect] filled with the card colour at [fillAlpha], a crisp [stroke]-coloured
     * edge at [strokeAlpha] and, with [ringAlpha] above 0, a wider halo ring outside it (never a blur).
     */
    private fun drawCardBody(
        canvas: Canvas, rect: RectF, radius: Float, a: Float, fillAlpha: Float,
        stroke: Int, strokeAlpha: Float, ringAlpha: Float
    ) {
        cardPaint.color = withAlpha(cardFill or Color.BLACK, a * fillAlpha)
        canvas.drawRoundRect(rect, radius, radius, cardPaint)
        if (ringAlpha > 0f) {
            val ring = dp(RING_DP)
            ringPaint.strokeWidth = ring
            ringPaint.color = withAlpha(stroke, a * ringAlpha)
            val outer = radius + ring / 2f
            canvas.drawRoundRect(rect.left - ring / 2f, rect.top - ring / 2f, rect.right + ring / 2f,
                rect.bottom + ring / 2f, outer, outer, ringPaint)
        }
        val edge = dp(PR_STROKE_DP)
        cardStroke.strokeWidth = edge
        cardStroke.color = withAlpha(stroke, a * strokeAlpha)
        val inner = radius - edge / 2f
        canvas.drawRoundRect(rect.left + edge / 2f, rect.top + edge / 2f, rect.right - edge / 2f,
            rect.bottom - edge / 2f, inner, inner, cardStroke)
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
        drawCardBody(canvas, cardRect, radius, a, CARD_PR_FILL_ALPHA, accent, PR_STROKE_ALPHA, RING_ALPHA)
        drawSweep(canvas, t, a, cardRect, radius, SWEEP_AT_MS, SWEEP_MS)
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
        canvas.restore()
    }

    /** When a PR card's tray slides out: when the award joined, but not before the card has risen in. */
    private fun trayAtMs(): Float = max(awardAtMs, CARD_RISE_AT_MS + CARD_RISE_MS)

    /**
     * A PR card's award tray: it slides down from under the card (drawn only below the card's bottom,
     * with a clip rectangle) with a mini medal in the award's metal, the eyebrow, the title and points.
     */
    private fun drawTray(canvas: Canvas, t: Float, alpha: Float) {
        val p = (t - trayAtMs()) / TRAY_SLIDE_MS
        if (p <= 0f) return
        val a = alpha * min(1f, p * TRAY_FADE_IN_RATE)
        if (a <= 0f) return
        canvas.save()
        val edge = dp(PR_STROKE_DP)
        canvas.clipRect(trayRect.left - edge, cardRect.bottom, trayRect.right + edge, height.toFloat())
        canvas.translate(0f, (1f - PrCelebration.backOut(p)) * -dp(TRAY_DP - TRAY_TUCK_DP))
        drawCardBody(canvas, trayRect, dp(TRAY_RADIUS_DP), a, TRAY_FILL_ALPHA, goldInk, AWARD_STROKE_ALPHA, 0f)
        drawMiniMedal(canvas, a)
        drawAwardText(canvas, a)
        drawPoints(canvas, a)
        canvas.restore()
    }

    /** The award's eyebrow and title, where the layout put them. */
    private fun drawAwardText(canvas: Canvas, a: Float) {
        awardEyebrowPaint.color = withAlpha(goldInk, a)
        canvas.drawText(awardEyebrow, 0, awardEyebrow.length, eyebrowX, eyebrowBaseline, awardEyebrowPaint)
        awardTitlePaint.color = withAlpha(cardText, a)
        canvas.drawText(awardTitle, 0, awardTitle.length, titleX, titleBaseline, awardTitlePaint)
    }

    /** The points chip ("+25 pts") on its soft gold fill. */
    private fun drawPoints(canvas: Canvas, a: Float) {
        fillPaint.color = withAlpha(AwardColors.GOLD, a * AWARD_CHIP_FILL_ALPHA)
        val r = pointsRect.height() / 2f
        canvas.drawRoundRect(pointsRect, r, r, fillPaint)
        pointsPaint.color = withAlpha(goldChipInk, a)
        canvas.drawText(pointsText, pointsRect.centerX(), pointsBaseline, pointsPaint)
    }

    /**
     * The big award card, as laid out by [layoutAwardCard]: it rises in like the PR card, then the
     * sweep, the score's count-up, the last tier pip's pop and the floating "+N" play.
     */
    private fun drawAwardCard(canvas: Canvas, t: Float, alpha: Float) {
        canvas.save()
        val a = alpha * applyRise(canvas, t, CARD_RISE_AT_MS)
        if (a <= 0f) {
            canvas.restore()
            return
        }
        val radius = dp(CARD_PR_RADIUS_DP)
        drawCardBody(canvas, cardRect, radius, a, CARD_PR_FILL_ALPHA, goldInk, AWARD_STROKE_ALPHA, AWARD_RING_ALPHA)
        drawSweep(canvas, t, a, cardRect, radius, AWARD_SWEEP_AT_MS, SWEEP_MS)
        drawAwardText(canvas, a)
        val starSize = dp(EYEBROW_STAR_DP)
        drawStar(canvas, eyebrowX - eyebrowStarDx, eyebrowCy, starSize, 0f, goldInk, a)
        drawStar(canvas, eyebrowX + eyebrowStarDx, eyebrowCy, starSize, 0f, goldInk, a)
        drawPoints(canvas, a)
        if (moreText.isNotEmpty()) {
            if (moreIcon.isNotEmpty()) {
                drawBadge(canvas, moreBadgeCx, rowCy, dp(MORE_BADGE_DP) / 2f, dp(MORE_RING_DP),
                    moreIcon, moreIconPaint, moreIconBaseline, a)
            }
            morePaint.color = withAlpha(cardMuted, a)
            canvas.drawText(moreText, moreX, moreBaseline, morePaint)
        }
        drawPips(canvas, t, a)
        fillPaint.color = withAlpha(cardText, a * DIVIDER_ALPHA)
        val inset = dp(PR_TEXT_INSET_DP) / 2f
        canvas.drawRect(cardRect.left + inset, dividerY, cardRect.right - inset, dividerY + dp(DIVIDER_DP), fillPaint)
        // The score row: the label, the count-up (rewritten only when the number changes) and "+N".
        scoreLabelPaint.color = withAlpha(cardMuted, a)
        canvas.drawText(SCORE_LABEL, scoreLabelX, scoreBaseline, scoreLabelPaint)
        val counted = PrCelebration.countedScore(scoreFrom, scoreTo, (t - scoreCountFromMs) / SCORE_COUNT_MS)
        if (counted != shownScore) {
            shownScore = counted
            scoreStart = PrCelebration.writeGrouped(counted, scoreChars)
        }
        scorePaint.color = withAlpha(cardText, a)
        canvas.drawText(scoreChars, scoreStart, scoreChars.size - scoreStart, scoreX, scoreBaseline, scorePaint)
        drawPlus(canvas, t, a)
        canvas.restore()
    }

    /** The tier pips: the reached tiers in the medal's metal (the last one pops in), the rest as rings. */
    private fun drawPips(canvas: Canvas, t: Float, a: Float) {
        if (pipCount <= 0) return
        val r = dp(PIP_DP) / 2f
        val step = dp(PIP_DP + PIP_GAP_DP)
        val popIn = PIP_START_SCALE + (1f - PIP_START_SCALE) * PrCelebration.backOut((t - PIP_AT_MS) / PIP_MS)
        fillPaint.color = withAlpha(pipInk, a)
        outlinePaint.strokeWidth = dp(PIP_RING_DP)
        outlinePaint.color = withAlpha(cardText, a * PIP_RING_ALPHA)
        for (i in 0 until pipCount) {
            val x = pipsX + i * step
            when {
                i == pipsOn - 1 -> canvas.drawCircle(x, pipsCy, r * popIn, fillPaint)
                i < pipsOn -> canvas.drawCircle(x, pipsCy, r, fillPaint)
                else -> canvas.drawCircle(x, pipsCy, r - outlinePaint.strokeWidth / 2f, outlinePaint)
            }
        }
        tierPaint.color = withAlpha(cardMuted, a)
        canvas.drawText(tierText, tierX, tierBaseline, tierPaint)
    }

    /** "+N" by the score: rises a little as it fades in and out. */
    private fun drawPlus(canvas: Canvas, t: Float, a: Float) {
        if (plusText.isEmpty()) return
        val p = min(1f, max(0f, (t - PLUS_AT_MS) / PLUS_MS))
        if (p <= 0f) return
        val shown = sin(HALF_TURN_RAD * min(1f, p * PLUS_FADE_RATE))
        if (shown <= 0f) return
        plusPaint.color = withAlpha(goldInk, a * shown)
        canvas.drawText(plusText, plusX, plusBaseline - dp(PLUS_RISE_DP) * p, plusPaint)
    }

    /**
     * The small award's toast, as laid out by [layoutCompact]: it drops in and fades, its icon badge
     * pops, and one sweep crosses it.
     */
    private fun drawToast(canvas: Canvas, t: Float, alpha: Float) {
        val enter = PrCelebration.easeOut(t / TOAST_ENTER_MS)
        val a = alpha * enter
        if (a <= 0f) return
        canvas.save()
        canvas.translate(0f, (enter - 1f) * dp(TOAST_DROP_DP))
        val radius = cardRect.height() / 2f
        drawCardBody(canvas, cardRect, radius, a, CARD_FILL_ALPHA, goldInk, AWARD_STROKE_ALPHA, AWARD_RING_ALPHA)
        drawSweep(canvas, t, a, cardRect, radius, TOAST_SWEEP_AT_MS, TOAST_SWEEP_MS)
        val badgePop = pop.getInterpolation(max(0f, popProgress(t - TOAST_BADGE_AT_MS, TOAST_BADGE_POP_MS)))
        if (badgePop > 0f) {
            canvas.save()
            canvas.scale(badgePop, badgePop, badgeCx, badgeCy)
            drawBadge(canvas, badgeCx, badgeCy, dp(TOAST_BADGE_DP) / 2f, dp(TOAST_RING_DP),
                awardIcon, iconPaint, badgeCy + iconDrop, a)
            canvas.restore()
        }
        drawAwardText(canvas, a)
        drawPoints(canvas, a)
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

    /** The first-time note: a small card in the lifter's colour that fades in. */
    private fun drawCard(canvas: Canvas, t: Float, alpha: Float) {
        val a = alpha * min(1f, max(0f, t / CARD_FADE_IN_MS))
        if (a <= 0f) return
        val radius = dp(CARD_RADIUS_DP)
        cardPaint.color = withAlpha(cardFill, a * CARD_FILL_ALPHA)
        canvas.drawRoundRect(cardRect, radius, radius, cardPaint)
        cardStroke.strokeWidth = dp(CARD_STROKE_DP)
        cardStroke.color = withAlpha(accent, a)
        canvas.drawRoundRect(cardRect, radius, radius, cardStroke)
        headlinePaint.color = withAlpha(cardText, a)
        val baseline = cardRect.centerY() - (headlinePaint.descent() + headlinePaint.ascent()) / 2f
        canvas.drawText(headlineText, 0, headlineText.length, cardRect.centerX(), baseline, headlinePaint)
    }

    private fun withAlpha(color: Int, alpha: Float): Int =
        (((Color.alpha(color) * alpha).toInt().coerceIn(0, 255)) shl 24) or (color and 0x00FFFFFF)

    private fun blend(a: Int, b: Int, f: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * f).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * f).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).toInt()
    )

    private fun centeredText() = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    /**
     * Where a compact award look (the small toast, a PR card's tray) puts its parts, in dp from its
     * rect's left and top: the icon's centre ([badgeX], [centerY]), the text's left edge, the points
     * chip's end padding, height, side padding and text size, the eyebrow's size, tracking and centre
     * line, the title's size, weight and centre line, and the icon's size.
     */
    private class Compact(
        val badgeX: Float, val textX: Float, val endPad: Float, val centerY: Float,
        val chipDp: Float, val chipPad: Float, val pointsDp: Float,
        val eyebrowDp: Float, val eyebrowTracking: Float, val eyebrowY: Float,
        val titleDp: Float, val blackTitle: Boolean, val titleY: Float, val iconDp: Float
    )

    private companion object {
        const val PARTICLES = 72
        const val CONFETTI_DELAY_MS = 180f
        const val CARD_FADE_IN_MS = 220f
        const val FADE_MS = 400f
        const val KEEP_CLEAR_MARGIN_PX = 8f
        const val EARLIER_KEYS = 8
        /** An in-place update keeps the card up at least this long after the award's tray arrives. */
        const val UPDATE_MIN_VISIBLE_MS = 1200f
        /** An in-place update that moves the block glides there over this long. */
        const val GLIDE_MS = 320f
        const val SHINE_PEAK_AT = 0.5f
        const val OPAQUE = 255
        /** The pop is fully opaque halfway through. */
        const val POP_FADE_IN_RATE = 2f
        const val HALF = 0.5f
        const val MS_PER_S = 1000f

        // --- The PR pop-up (every value below is the approved mockup's). ---

        // Trophy (and the medal: the same gap above the card).
        const val TROPHY_DP = 120f
        const val ICON_GAP_DP = 12f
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
        const val CARD_PR_RADIUS_DP = 24f
        /** The PR and big award cards' fill. */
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
        const val CHIP_FILL_ALPHA = PrCelebration.PR_CHIP_FILL_ALPHA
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

        // --- The award looks (every value below is the approved mockups'). ---

        // The big award's medal: a 140 dp box (ic_award_medal_disc, ic_award_ribbon).
        const val MEDAL_DP = 140f
        const val MEDAL_POP_MS = 500f
        const val MEDAL_TILT_DEG = -14f
        const val MEDAL_BOB_DP = 2.5f
        const val MEDAL_BOB_PERIOD_MS = 420f
        const val MEDAL_ICON_DP = 44f
        /** The disc's center, face radius and rim's outer radius in the medal's 140-unit box, as fractions of it. */
        const val DISC_CX = 70f / 140f
        const val DISC_CY = 88f / 140f
        const val DISC_R = 46f / 140f
        const val DISC_OUTER_R = 48f / 140f
        /**
         * The disc's shading (the mockup's radial gradient on the face's box, 92 units across): its light
         * spot's offset from the disc's center and its reach, as fractions of the medal; the light's and
         * the far side's alpha, and where the light has faded out and the dark begins.
         */
        const val SHADE_DX = -0.12f * 92f / 140f
        const val SHADE_DY = -0.18f * 92f / 140f
        const val SHADE_R = 0.75f * 92f / 140f
        const val SHADE_LIGHT_ALPHA = 0.7f
        const val SHADE_DARK_ALPHA = 0.35f
        const val SHADE_MID_AT = 0.55f
        /** Two glints cross the disc: their starts, length, band width (of the medal) and slant in degrees. */
        const val SHINE_START_MS = 350f
        const val SHINE_AGAIN_MS = 1900f
        const val SHINE_MS = 600f
        const val SHINE_BAND = 30f / 140f
        const val SHINE_ANGLE = 25f
        /** The medal's glow: the metal at these alphas (the glow is no wider than the PR's, design F4). */
        const val AWARD_GLOW_CORE_ALPHA = 0.42f
        const val AWARD_GLOW_MID_ALPHA = 0.16f
        const val AWARD_GLOW_MID_AT = 0.4f

        // The big award's confetti: 56 from the medal, mostly gold.
        const val AWARD_CONFETTI = 56
        const val AWARD_ANGLE_FROM = -165f
        const val AWARD_ANGLE_TO = -15f
        const val AWARD_SPEED_FROM_DP = 420f
        const val AWARD_SPEED_TO_DP = 900f
        const val AWARD_CONFETTI_DRAG = 2.3f
        const val AWARD_CONFETTI_GRAVITY_DP = 1150f
        /** Award confetti shades by share: 50% gold, 20% light, 15% dark, 8% the lifter's colour, 7% white. */
        val AWARD_SHADE_SHARES = floatArrayOf(0.5f, 0.7f, 0.85f, 0.93f)

        // Sparkles: rows of (angle°, distance dp, size dp, start ms, 1 = white / 0 = gold).
        const val SPARKLE_FIELDS = 5
        const val SPARKLE_DIST = 1
        const val SPARKLE_SIZE = 2
        const val SPARKLE_START = 3
        const val SPARKLE_WHITE = 4
        /** A sparkle twinkles at most twice. */
        const val SPARKLE_TIMES = 2
        const val QUARTER_TURN = 90f
        /** π as a Float, converted once (a sine's half turn, in radians). */
        val HALF_TURN_RAD = PI.toFloat()
        /** The four-point sparkle's control points, as fractions of its radius (the mockup's path). */
        const val STAR_NEAR = 0.075f
        const val STAR_FAR = 0.4f
        /** The big award's 10 sparkles around the medal, each twinkling twice. */
        val AWARD_SPARKLES = floatArrayOf(
            -160f, 92f, 22f, 200f, 0f, -120f, 104f, 14f, 420f, 1f, -62f, 98f, 18f, 300f, 0f,
            -20f, 90f, 26f, 560f, 0f, 15f, 112f, 14f, 720f, 1f, 165f, 106f, 16f, 640f, 0f,
            200f, 92f, 24f, 480f, 0f, -88f, 118f, 12f, 820f, 1f, 40f, 96f, 18f, 980f, 0f,
            140f, 98f, 20f, 1100f, 0f
        )
        const val AWARD_SPARKLE_MS = 700f
        const val AWARD_SPARKLE_AGAIN_MS = 1300f
        /** The sparkles circle a point this far below the medal's center. */
        const val AWARD_SPARKLE_DROP_DP = 8f
        /** The toast's 3 sparkles around its badge. */
        val TOAST_SPARKLES = floatArrayOf(-150f, 44f, 16f, 200f, 0f, -40f, 46f, 12f, 320f, 1f, 120f, 44f, 14f, 440f, 0f)
        const val TOAST_SPARKLE_MS = 600f
        /** The tray's 5 sparkles around its mini medal (starts after the tray's). */
        val TRAY_SPARKLES = floatArrayOf(
            -150f, 34f, 18f, 250f, 0f, -60f, 40f, 14f, 340f, 1f, 20f, 36f, 16f, 430f, 0f,
            110f, 42f, 12f, 520f, 1f, 190f, 30f, 13f, 610f, 0f
        )
        const val TRAY_SPARKLE_MS = 650f

        // The big award's card (600 dp wide like the PR's; positions in dp from its top).
        const val CARD_AWARD_DP = 256f
        const val AWARD_STROKE_ALPHA = 0.7f
        const val AWARD_RING_ALPHA = 0.07f
        const val AWARD_SWEEP_AT_MS = 750f
        const val AWARD_EYEBROW_DP = 14f
        const val AWARD_EYEBROW_TRACKING = 0.18f
        const val AWARD_EYEBROW_CY_DP = 31f
        const val EYEBROW_STAR_DP = 12f
        const val EYEBROW_STAR_GAP_DP = 8f
        const val AWARD_TITLE_DP = 40f
        const val AWARD_TITLE_TRACKING = -0.01f
        const val AWARD_TITLE_CY_DP = 71f
        const val AWARD_ROW_CY_DP = 123f
        const val AWARD_POINTS_DP = 18f
        const val AWARD_CHIP_FILL_ALPHA = PrCelebration.AWARD_CHIP_FILL_ALPHA
        const val ROW_ITEM_GAP_DP = 10f
        const val MORE_DP = 16f
        const val MORE_ICON_DP = 17f
        const val MORE_BADGE_DP = 34f
        const val MORE_RING_DP = 2f
        const val PIPS_CY_DP = 161f
        const val PIP_DP = 10f
        const val PIP_GAP_DP = 6f
        const val PIP_RING_DP = 1.5f
        const val PIP_RING_ALPHA = 0.25f
        /** The most tier pips drawn (the longest ladder has 6 tiers). */
        const val MAX_PIPS = 8
        const val TIER_DP = 14f
        const val TIER_TEXT_GAP_DP = 12f
        /** The last reached pip pops from this scale, at this time. */
        const val PIP_START_SCALE = 0.4f
        const val PIP_AT_MS = 900f
        const val PIP_MS = 300f
        const val DIVIDER_Y_DP = 184f
        const val DIVIDER_DP = 1f
        const val DIVIDER_ALPHA = 0.08f
        const val SCORE_CY_DP = 215f
        const val SCORE_LABEL = "SCORE"
        const val SCORE_LABEL_DP = 13f
        const val SCORE_LABEL_TRACKING = 0.12f
        const val SCORE_DP = 30f
        const val SCORE_GAP_DP = 12f
        const val SCORE_AT_MS = 450f
        const val SCORE_COUNT_MS = 1200f
        /** "+N" rises this far as it shows, fully shown a little before it fades. */
        const val PLUS_DP = 16f
        const val PLUS_AT_MS = 1650f
        const val PLUS_MS = 700f
        const val PLUS_FADE_RATE = 1.2f
        const val PLUS_RISE_DP = 10f

        // The small award's toast: 480 × 84 dp, a pill.
        const val TOAST_WIDE_DP = 480f
        const val TOAST_DP = 84f
        const val TOAST_ENTER_MS = 260f
        const val TOAST_DROP_DP = 16f
        const val TOAST_SWEEP_AT_MS = 380f
        const val TOAST_SWEEP_MS = 520f
        const val TOAST_BADGE_AT_MS = 80f
        const val TOAST_BADGE_POP_MS = 420f
        const val TOAST_BADGE_DP = 60f
        const val TOAST_RING_DP = 3f
        /** Between the compact looks' text and their points chip. */
        const val COMPACT_GAP_DP = 14f
        val TOAST = Compact(
            badgeX = 43.5f, textX = 87.5f, endPad = 23.5f, centerY = 42f, chipDp = 34f, chipPad = 14f, pointsDp = 18f,
            eyebrowDp = 12f, eyebrowTracking = 0.16f, eyebrowY = 26f, titleDp = 26f, blackTitle = true, titleY = 50.5f,
            iconDp = 30f
        )

        // A PR card's award tray: 82 dp tall, its top 20 dp tucked under the card, 20 dp in from its sides.
        const val TRAY_DP = 82f
        const val TRAY_TUCK_DP = 20f
        const val TRAY_INSET_DP = 20f
        const val TRAY_RADIUS_DP = 20f
        const val TRAY_FILL_ALPHA = 0.96f
        const val TRAY_SLIDE_MS = 350f
        const val TRAY_FADE_IN_RATE = 2f
        const val TRAY_MEDAL_DP = 44f
        const val TRAY_RING_DP = 2f
        val TRAY = Compact(
            badgeX = 43.5f, textX = 79.5f, endPad = 21.5f, centerY = 51f, chipDp = 32f, chipPad = 12f, pointsDp = 16f,
            eyebrowDp = 12f, eyebrowTracking = 0.14f, eyebrowY = 38f, titleDp = 20f, blackTitle = false, titleY = 59.5f,
            iconDp = 22f
        )

        // --- The first-time note, in dp: the values #144 shipped. ---
        const val HEADLINE_SMALL_DP = 22f
        const val CARD_SIDE_MARGIN_DP = 48f
        const val CARD_TEXT_INSET_DP = 40f
        const val CARD_NARROW_DP = 460f
        const val CARD_NOTE_DP = 64f
        const val CARD_RADIUS_DP = 20f
        const val CARD_STROKE_DP = 2.5f
        /** The first-time note's and the toast's fill. */
        const val CARD_FILL_ALPHA = 0.94f
        const val BAND_MARGIN_DP = 8f
    }
}
