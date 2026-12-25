package com.swonal.kiosk.ui.history

import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.AwardColors
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * What the kiosk shows right after a set is logged (docs/history-design.md §14), decided from the PR
 * log's verdict on that set and, once the awards check reports, the awards it earned ([withAwards]).
 * Pure logic: no Android types, so it is covered by JVM tests. The overlay that draws it is
 * [PrCelebrationOverlay].
 *
 * The message never names the mode (Spotter, Eccentric, ...): a PR counts from any mode, and the
 * celebration is about the lift, not how it was loaded.
 */
object PrCelebration {

    sealed interface Event {
        /** Spoken / announced text (accessibility); the overlay draws the parts separately. */
        val announcement: String
        /** The lifter's accent color ("#RRGGBB"), or null for the current theme accent. */
        val accentHex: String?
        /**
         * Identity for in-place updates (the logged set's id once awards are wired up): a second event
         * with the same key updates the celebration still playing instead of starting a new one
         * ([updateAction]). Null: every show is a fresh celebration, as before keys existed.
         */
        val key: String?
        /** This event with [key] set. */
        fun withKey(key: String?): Event
    }

    /**
     * A new best set: trophy, confetti and "New PR! Bench Press · 110 lb × 8 · +10 lb" (the
     * announcement). The overlay draws [card], the same facts in parts; without one (an event not
     * built by [eventFor]) it shows [detail] under the eyebrow.
     */
    data class Celebrate(
        val headline: String,
        val detail: String,
        override val accentHex: String?,
        /** The award the same set also earned, shown in a gold tray under the card (announced as [awardLine]). */
        val award: AwardSummary? = null,
        override val key: String? = null,
        val card: PrCard? = null
    ) : Event {
        /** "Award unlocked: 50 PRs set · +75 pts · +1 more", or null without an award. */
        val awardLine: String? get() = award?.let { AWARD_LINE_PREFIX + it.text }
        override val announcement: String
            get() = if (awardLine == null) "$headline $detail" else "$headline $detail. $awardLine"
        override fun withKey(key: String?): Event = copy(key = key)
    }

    /** What a PR card's big number counts up: nothing, the weight, or the reps. */
    enum class Counts { NOTHING, WEIGHT, REPS }

    /**
     * The PR card in parts: an eyebrow ("NEW PR", or "NEW PR · SAM" in partner mode, where only the
     * name may be shortened), the exercise, the lift as a big number that counts up from the old best
     * ([counts], from [countFromTenths] in steps of [countStepTenths]), the [gain] chip and the old
     * [best]. Numbers are in tenths, as History shows them ([Units.formatDisplayWeight]): 1455 is
     * "145.5". [weightTenths] null is a reps PR (bodyweight or no load): the big number is the reps.
     */
    data class PrCard(
        val exercise: String,
        val lifterName: String?,
        val weightTenths: Int?,
        val reps: Int,
        /** "lb" / "kg" after the weight ("lb total" on a bar move); "reps" / "rep" after a reps PR's number. */
        val unitLabel: String,
        val counts: Counts,
        val countFromTenths: Int,
        val countStepTenths: Int,
        /** "+10 lb" ("+10 lb total") / "+2 reps", or null (no old best, or no gain at display precision). */
        val gain: String?,
        /** "Best was 145 lb × 6", or null without an old best or when it would read the same as the lift. */
        val best: String?
    ) {
        /** Where the count ends: the number the card settles on (the weight, or the reps for a reps count or PR). */
        val countToTenths: Int
            get() = when (counts) {
                Counts.REPS -> reps * TENTHS
                Counts.WEIGHT, Counts.NOTHING -> weightTenths ?: (reps * TENTHS)
            }
        /** The partner's name in capitals ("" when not in partner mode). */
        val eyebrowName: String get() = lifterName?.uppercase(Locale.US) ?: ""
    }

    /** The lifter's first counted set of this exercise: a small note, not a celebration. */
    data class FirstTime(
        val note: String,
        override val accentHex: String?,
        override val key: String? = null
    ) : Event {
        override val announcement: String get() = note
        override fun withKey(key: String?): Event = copy(key = key)
    }

    /**
     * A set earned one or more awards (and no PR): the top award's medal in its metal ([AwardSummary.metal]), gold
     * confetti and an "AWARD UNLOCKED" card with its title, points, "+K more", tier pips and the score
     * counting up from [scoreFrom] to [scoreTo]. [big] (the top award is worth [AWARD_BIG_POINTS] or
     * more) plays the full ~3 s show; otherwise a compact toast for [AWARD_SMALL_DURATION_MS] with the
     * top award's icon, title and points only (the rest are in its announcement).
     * [lifterName] is set only in partner mode.
     */
    data class Award(
        val title: String,
        val points: Int,
        val moreCount: Int,
        val scoreFrom: Int,
        val scoreTo: Int,
        val big: Boolean,
        val lifterName: String?,
        override val accentHex: String?,
        override val key: String? = null,
        /** The top award's icon ([com.swonal.kiosk.achievements.AwardIcons]), drawn only; "" for none. */
        val icon: String = "",
        /** The top award's tier, and its ladder's tier count (both 0 for a badge): see [AwardSummary]. */
        val tier: Int = 0,
        val tierCount: Int = 0,
        /** The next award's icon, drawn in the "+K more" mini badge; "" for none. */
        val moreIcon: String = ""
    ) : Event {
        private val lifter: String? get() = lifterName?.trim()?.takeIf { it.isNotEmpty() }
        val headline: String get() = lifter?.let { "$it: $AWARD_UNLOCKED" } ?: AWARD_UNLOCKED
        /** The top award in parts: the title (the overlay shortens only this), points, tier and icons. */
        val summary: AwardSummary get() = AwardSummary(title, points, moreCount, icon, tier, tierCount, moreIcon)
        /** The card's eyebrow after "AWARD UNLOCKED · " in partner mode: the name in capitals ("" otherwise). */
        val eyebrowName: String get() = lifter?.uppercase(Locale.US) ?: ""
        /** "Big day · +5 pts · +2 more" */
        val detail: String get() = summary.text
        override val announcement: String
            get() = (lifter?.let { "$AWARD_UNLOCKED for $it: " } ?: "$AWARD_UNLOCKED: ") +
                "$title, plus ${if (points == 1) "1 point" else "$points points"}" +
                (if (moreCount > 0) ", and $moreCount more ${if (moreCount == 1) "award" else "awards"}" else "") +
                ". ${scoreText(scoreTo)}."
        override fun withKey(key: String?): Event = copy(key = key)
    }

    /**
     * The top award as the cards show it, in parts: [title] (the only part the overlay ellipsizes),
     * [points] and "+K more" ([moreCount]). [icon] is the award's emoji
     * ([com.swonal.kiosk.achievements.AwardIcons]) and [moreIcon] the next award's ("" for none); both
     * are decorative, so neither [text] nor any announcement contains them. [tier] is the tier the set
     * reached on a ladder of [tierCount] listed tiers (both 0 for a badge): it picks the medal's
     * [metal] and the card's tier pips.
     */
    data class AwardSummary(
        val title: String,
        val points: Int,
        val moreCount: Int,
        val icon: String = "",
        val tier: Int = 0,
        val tierCount: Int = 0,
        val moreIcon: String = ""
    ) {
        /** " · +25 pts · +2 more" */
        val suffix: String
            get() = SEPARATOR + pointsText(points) + (if (moreCount > 0) "$SEPARATOR+$moreCount more" else "")
        /** "Big day · +25 pts · +2 more" */
        val text: String get() = title + suffix
        /** "+2 more", or "" when this is the only award. */
        val moreText: String get() = if (moreCount > 0) "+$moreCount more" else ""
        /** The medal's metal, by the trophy case's rule ([AwardBadges.metalOf]); a badge's is gold. */
        internal val metal: AwardMetal
            get() = if (tierCount > 0 && tier > 0) AwardBadges.metalOf(tierCount, tier) else AwardMetal.GOLD
        /** "Tier 4 of 6 · Silver", "Top tier · Gold" past the listed tiers, or null for a badge. */
        val tierText: String?
            get() = when {
                tierCount <= 0 || tier <= 0 -> null
                tier > tierCount -> TOP_TIER + SEPARATOR + metalName(metal)
                else -> "Tier $tier of $tierCount" + SEPARATOR + metalName(metal)
            }
    }

    /**
     * One award a set earned, as the awards check reports it ([title] already in the lifter's unit), with
     * its [icon] ([com.swonal.kiosk.achievements.AwardIcons]; "" for none) and, for a ladder, the [tier]
     * it reached of its [tierCount] listed tiers (both 0 for a badge).
     */
    data class AwardLine(val title: String, val points: Int, val icon: String = "", val tier: Int = 0, val tierCount: Int = 0)

    /**
     * The celebration for a set that earned [awards] on top of what the PR log decided ([pr]):
     *  - no awards: [pr] unchanged;
     *  - a PR: the same PR card with a gold tray for the biggest award (its icon, title and points; the
     *    rest are only in the announcement, [Celebrate.awardLine]).
     *    The PR card has no score line and already names the lifter, so [scoreFrom], [scoreTo] and
     *    [lifterName] are not used;
     *  - otherwise (an ordinary or first-time set): the award card. A first-time note gives way to it.
     * Awards are ordered by points, highest first (ties keep their order). In both cards [pr]'s own
     * key wins over [key], so the update matches the celebration already playing; [accentHex] wins
     * over [pr]'s accent on the award card.
     */
    fun withAwards(
        pr: Event?,
        awards: List<AwardLine>,
        scoreFrom: Int,
        scoreTo: Int,
        lifterName: String?,
        accentHex: String?,
        key: String?
    ): Event? {
        if (awards.isEmpty()) return pr
        val ordered = awards.sortedWith(compareByDescending<AwardLine> { it.points })
        val top = ordered.first()
        val more = ordered.size - 1
        val moreIcon = ordered.getOrNull(1)?.icon.orEmpty()
        return when (pr) {
            is Celebrate -> pr.copy(
                award = AwardSummary(top.title, top.points, more, top.icon, top.tier, top.tierCount, moreIcon),
                key = pr.key ?: key
            )
            is FirstTime, is Award, null -> Award(
                title = top.title,
                points = top.points,
                moreCount = more,
                scoreFrom = scoreFrom,
                scoreTo = scoreTo,
                big = top.points >= AWARD_BIG_POINTS,
                lifterName = lifterName?.trim()?.takeIf { it.isNotEmpty() },
                accentHex = accentHex ?: pr?.accentHex,
                key = pr?.key ?: key,
                icon = top.icon,
                tier = top.tier,
                tierCount = top.tierCount,
                moreIcon = moreIcon
            )
        }
    }

    /** How the overlay draws an event. Every `when` over it is exhaustive, so a new kind can't be missed. */
    enum class Style { PR, FIRST_TIME, AWARD_BIG, AWARD_SMALL }

    fun styleOf(event: Event): Style = when (event) {
        is Celebrate -> Style.PR
        is FirstTime -> Style.FIRST_TIME
        is Award -> if (event.big) Style.AWARD_BIG else Style.AWARD_SMALL
    }

    fun durationOf(style: Style): Long = when (style) {
        Style.PR -> CELEBRATE_DURATION_MS
        Style.FIRST_TIME -> FIRST_TIME_DURATION_MS
        Style.AWARD_BIG -> AWARD_BIG_DURATION_MS
        Style.AWARD_SMALL -> AWARD_SMALL_DURATION_MS
    }

    /** What the overlay does with a new event, given the one it showed last. */
    enum class UpdateAction {
        /** Start a fresh celebration (replacing anything playing): today's behavior for every event. */
        SHOW,
        /** Same key and style, still playing: swap the text and keep the animation running. */
        UPDATE_IN_PLACE,
        /**
         * Same key and style, but its celebration already ended, fades out or was dismissed; or a key
         * whose celebration a newer one replaced: show nothing.
         */
        DROP
    }

    /**
     * [lastKey] is the key of the last event shown (null if none or unkeyed) and [lastStyle] its style,
     * kept after it ends; [playing] is whether it is still on screen and not yet fading. [earlierKeys]
     * are keys shown before [lastKey]: their celebrations were replaced, so a late event for one is
     * dropped rather than replaying an older set's card over a newer one.
     *
     * Null keys always [UpdateAction.SHOW], exactly as before keys existed. A same-key event in the
     * same style updates in place while playing and is dropped after (a PR card's late award line).
     * One in a different style always shows (a first-time note becoming the award card, D8), even after
     * the note ended: it is a celebration of its own.
     */
    fun updateAction(
        lastKey: String?,
        playing: Boolean,
        lastStyle: Style?,
        event: Event,
        earlierKeys: Collection<String> = emptyList()
    ): UpdateAction {
        val key = event.key ?: return UpdateAction.SHOW
        if (key != lastKey) return if (key in earlierKeys) UpdateAction.DROP else UpdateAction.SHOW
        if (lastStyle != styleOf(event)) return UpdateAction.SHOW
        return if (playing) UpdateAction.UPDATE_IN_PLACE else UpdateAction.DROP
    }

    /**
     * Top of the icon + card block (height [blockHeight]) in the free band [bandTop]..[bandBottom].
     * A fresh layout centers it, never above `bandTop + margin`. With [anchorTop] (an in-place update)
     * the block stays where it is while it fits inside the band's margins; if the band moved (a
     * keep-clear view appeared or moved) or the taller card no longer fits, it is placed afresh.
     */
    fun blockTop(bandTop: Float, bandBottom: Float, margin: Float, blockHeight: Float, anchorTop: Float? = null): Float {
        if (anchorTop != null && anchorTop >= bandTop + margin && anchorTop + blockHeight <= bandBottom - margin) {
            return anchorTop
        }
        return max(bandTop + margin, (bandTop + bandBottom) / 2f - blockHeight / 2f)
    }

    /**
     * Records that a celebration keyed [key] replaced the one keyed [previous]: [previous] joins
     * [earlierKeys] (oldest first, at most [limit]). Returns the new last key.
     */
    fun rememberKey(earlierKeys: ArrayDeque<String>, previous: String?, key: String?, limit: Int): String? {
        if (previous != null && previous != key) {
            earlierKeys.remove(previous)
            while (earlierKeys.size >= limit && earlierKeys.isNotEmpty()) earlierKeys.removeFirst()
            if (limit > 0) earlierKeys.addLast(previous)
        }
        return key
    }

    /**
     * The new total duration when a line is added in place at [elapsedMs] of a [durationMs] show, so it
     * stays readable for [minVisibleMs] before the [fadeMs] fade-out; null when the show is long enough.
     */
    fun extendedDurationMs(elapsedMs: Float, durationMs: Long, minVisibleMs: Float, fadeMs: Float): Long? {
        val end = ceil(elapsedMs + minVisibleMs + fadeMs).toLong()
        return if (end > durationMs) end else null
    }

    /** Announced when an event updates one in place: only the new award line, not the whole PR again. */
    fun updateAnnouncement(event: Event): String =
        (event as? Celebrate)?.awardLine ?: event.announcement

    /** "+25 pts" */
    fun pointsText(points: Int): String = if (points == 1) "+1 pt" else "+$points pts"

    /** "Score 1,250" */
    fun scoreText(score: Int): String {
        val buf = CharArray(SCORE_BUFFER_CHARS)
        val start = writeScore(score, buf)
        return String(buf, start, buf.size - start)
    }

    /** "1,250": [value] with grouping commas, as [writeGrouped] writes it. */
    fun groupedText(value: Int): String {
        val buf = CharArray(SCORE_BUFFER_CHARS)
        val start = writeGrouped(value, buf)
        return String(buf, start, buf.size - start)
    }

    /** Writes "Score 1,250" right-aligned into [buf] and returns where it starts, like [writeGrouped]. */
    fun writeScore(score: Int, buf: CharArray): Int {
        var i = writeGrouped(score, buf)
        for (k in SCORE_PREFIX.length - 1 downTo 0) buf[--i] = SCORE_PREFIX[k]
        return i
    }

    /**
     * Writes [value] with grouping commas ("1,250") right-aligned into [buf] and returns where it starts.
     * Allocation-free, so the overlay can redraw the counting score every frame from one preallocated buffer.
     */
    fun writeGrouped(value: Int, buf: CharArray): Int {
        var i = buf.size
        var n = abs(value.toLong())
        var digits = 0
        do {
            if (digits > 0 && digits % 3 == 0) buf[--i] = ','
            buf[--i] = '0' + (n % 10).toInt()
            n /= 10
            digits++
        } while (n > 0)
        if (value < 0) buf[--i] = '-'
        return i
    }

    /** The score shown [progress] (0..1) of the way through the count-up; eases out, ends on [to]. */
    fun countedScore(from: Int, to: Int, progress: Float): Int {
        val p = progress.coerceIn(0f, 1f)
        if (p >= 1f) return to
        return from + ((to - from).toLong() * easeOut(p)).toInt()
    }

    /**
     * Writes [tenths] as a weight right-aligned into [buf] ("145", "102.5", no ".0") and returns where
     * it starts. Allocation-free, like [writeScore], for the PR card's counting number.
     */
    fun writeTenths(tenths: Int, buf: CharArray): Int {
        var i = buf.size
        var n = abs(tenths.toLong())
        val decimal = (n % TENTHS).toInt()
        if (decimal != 0) {
            buf[--i] = '0' + decimal
            buf[--i] = '.'
        }
        n /= TENTHS
        do {
            buf[--i] = '0' + (n % 10).toInt()
            n /= 10
        } while (n > 0)
        if (tenths < 0) buf[--i] = '-'
        return i
    }

    /**
     * The number shown [progress] (0..1) of the way from [from] to [to] (tenths): eases out like
     * [countedScore], lands only on multiples of [step] away from [from], and ends on [to].
     */
    fun countedTenths(from: Int, to: Int, step: Int, progress: Float): Int {
        if (progress >= 1f || step <= 0) return to
        val steps = Math.round((to - from).toFloat() * easeOut(progress) / step)
        return (from.toLong() + steps.toLong() * step).coerceIn(min(from, to).toLong(), max(from, to).toLong()).toInt()
    }

    /**
     * A number as wide as the widest one a count from [from] to [to] in steps of [step] shows (the
     * figures are tabular): the larger end's whole part, with a decimal when the count passes halves
     * or tenths. The overlay measures it to keep the line still while it counts.
     */
    fun widestCount(from: Int, to: Int, step: Int): Int {
        val whole = max(abs(from.toLong()), abs(to.toLong())) / TENTHS * TENTHS
        val sign = if (min(from, to) < 0) -1 else 1
        return (sign * (whole + if (step % TENTHS == 0) 0 else HALF_TENTHS)).toInt()
    }

    /** The count's step in tenths: whole numbers when both ends are whole, halves when both are halves. */
    fun countStep(from: Int, to: Int): Int = when {
        from % TENTHS == 0 && to % TENTHS == 0 -> TENTHS
        from % HALF_TENTHS == 0 && to % HALF_TENTHS == 0 -> HALF_TENTHS
        else -> 1
    }

    /** Cubic ease-out, 0..1. */
    fun easeOut(x: Float): Float {
        val p = x.coerceIn(0f, 1f)
        return 1f - (1f - p) * (1f - p) * (1f - p)
    }

    /** Cubic ease-in-out, 0..1: the block gliding to its new place when an award joins a PR card. */
    fun easeInOut(x: Float): Float {
        val p = x.coerceIn(0f, 1f)
        if (p < HALF) return 4f * p * p * p
        val q = -2f * p + 2f
        return 1f - q * q * q / 2f
    }

    /** Ease-out with a small overshoot ([BACK_OUT] tension): a card rising in, a chip popping. */
    fun backOut(x: Float): Float {
        val s = x.coerceIn(0f, 1f) - 1f
        return 1f + (BACK_OUT + 1f) * s * s * s + BACK_OUT * s * s
    }

    /**
     * How visible a piece of confetti at [y] is in the free band ending at [bandBottom] (and, when the
     * band sits below a keep-clear view, starting at [fadeTop]): 1 inside, fading to 0 over [fade]
     * as it nears either edge, so confetti never drifts down the screen past the band.
     */
    fun bandFade(y: Float, fadeTop: Float, bandBottom: Float, fade: Float): Float =
        (min(bandBottom - y, y - fadeTop) / fade).coerceIn(0f, 1f)

    /** WCAG relative luminance (0 black .. 1 white) of [color]'s RGB; its alpha is ignored. */
    fun luminance(color: Int): Double {
        fun lin(channel: Int): Double {
            val c = channel / 255.0
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * lin((color shr 16) and 0xFF) + 0.7152 * lin((color shr 8) and 0xFF) + 0.0722 * lin(color and 0xFF)
    }

    /** WCAG contrast ratio (1..21) between two colours' RGB. */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    /** [top] at [alpha] (0..1) over the opaque [base]: the colour a fill shows on screen. */
    fun over(top: Int, alpha: Float, base: Int): Int {
        val k = alpha.coerceIn(0f, 1f)
        fun ch(shift: Int): Int {
            val t = (top shr shift) and 0xFF
            val b = (base shr shift) and 0xFF
            return Math.round(b + (t - b) * k).coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /**
     * [preferred] (an accent ink) when it reads at [minContrast] or better on [fill]; otherwise it is
     * lifted toward the theme's [fallback] ink, a tenth at a time, until it does, so it keeps its hue
     * (Dark Blue on the dark card becomes a lighter blue); [fallback] itself if nothing short of it reads.
     * A lifter can pick any accent (even #000000), so accent colours are checked against what they are
     * drawn on, once per show.
     */
    fun readableInk(preferred: Int, fill: Int, fallback: Int, minContrast: Double): Int {
        if (contrast(preferred, fill) >= minContrast) return preferred
        for (step in 1 until INK_LIFT_STEPS) {
            val lifted = over(fallback, step.toFloat() / INK_LIFT_STEPS, preferred)
            if (contrast(lifted, fill) >= minContrast) return lifted
        }
        return fallback
    }

    /** Of [dark] and [light], the ink that reads better on [fill] (text on an accent pill). */
    fun betterInk(fill: Int, dark: Int, light: Int): Int =
        if (contrast(dark, fill) >= contrast(light, fill)) dark else light

    /**
     * The PR card's colours for a lifter's accent, chosen once per show.
     * [accent] is opaque (an #AARRGGBB accent would draw everything translucent). [hero] (the number and
     * unit) and [chip] (the gain chip's text and arrow) are the accent ink when it reads on the card or
     * chip fill, else lifted toward the card's text ink until it does ([readableInk]). [onAccent] is the
     * eyebrow's ink on the accent pill. [trophy] tints the trophy the same way against the screen: a floor
     * so the cup is not lost in the screen (it also sits on its own glow, which this does not measure).
     */
    data class PrInks(val accent: Int, val hero: Int, val chip: Int, val onAccent: Int, val trophy: Int)

    /**
     * [PrInks] for [lifterAccent] on a theme ([isDark]) whose card is [cardFill] (drawn as if opaque),
     * card text [cardText] and screen [canvas]. Any hex can be an accent, so every accent colour that
     * carries meaning is checked against what it is drawn on.
     */
    fun prInks(lifterAccent: Int, isDark: Boolean, cardFill: Int, cardText: Int, canvas: Int): PrInks {
        val accent = lifterAccent or OPAQUE
        // The accent for text on the card: plain on dark, darkened for contrast on light.
        val ink = if (isDark) accent else ColorMath.mixAccentInkLight(accent)
        val card = cardFill or OPAQUE
        val chip = over(accent, PR_CHIP_FILL_ALPHA, card)
        return PrInks(
            accent = accent,
            hero = readableInk(ink, card, cardText, MIN_ACCENT_TEXT_CONTRAST),
            chip = readableInk(ink, chip, cardText, MIN_ACCENT_TEXT_CONTRAST),
            onAccent = betterInk(accent, DARK_ON_ACCENT, LIGHT_ON_ACCENT),
            trophy = readableInk(ink, canvas or OPAQUE, cardText, MIN_GRAPHIC_CONTRAST)
        )
    }

    /**
     * The award pop-ups' colours, chosen once per show, each checked against what it is drawn on in
     * either theme. [gold] is the award gold for text and strokes on the card (eyebrow, "+N", the card's
     * stroke and ring); [chip] the points chip's text on its gold fill; [badgeFill] an icon badge's fill
     * (the theme's raised surface over the card) and [ring] its gold ring; [pip] the medal's metal for the
     * tier pips on the card.
     */
    data class AwardInks(val gold: Int, val chip: Int, val badgeFill: Int, val ring: Int, val pip: Int)

    /**
     * [AwardInks] for a medal of [metal] on a theme ([isDark]) whose card is [cardFill] (drawn as if
     * opaque), card text [cardText] and raised surface [elevated]. The small gold text (12–18 dp) needs
     * [MIN_SMALL_TEXT_CONTRAST]; rings and pips, as graphics, [MIN_GRAPHIC_CONTRAST].
     */
    internal fun awardInks(metal: AwardMetal, isDark: Boolean, cardFill: Int, cardText: Int, elevated: Int): AwardInks {
        val card = cardFill or OPAQUE
        val gold = AwardColors.goldInk(isDark)
        val badge = over(elevated, ((elevated ushr 24) and 0xFF) / 255f, card)
        return AwardInks(
            gold = readableInk(gold, card, cardText, MIN_SMALL_TEXT_CONTRAST),
            chip = readableInk(gold, over(AwardColors.GOLD, AWARD_CHIP_FILL_ALPHA, card), cardText, MIN_SMALL_TEXT_CONTRAST),
            badgeFill = badge,
            ring = readableInk(gold, badge, cardText, MIN_GRAPHIC_CONTRAST),
            pip = readableInk(AwardColors.metalInk(metalColor(metal), isDark), card, cardText, MIN_GRAPHIC_CONTRAST)
        )
    }

    /** [metal]'s colour: the fill its medal is tinted with ([AwardColors]). */
    internal fun metalColor(metal: AwardMetal): Int = when (metal) {
        AwardMetal.BRONZE -> AwardColors.BRONZE
        AwardMetal.SILVER -> AwardColors.SILVER
        AwardMetal.GOLD -> AwardColors.GOLD
    }

    private fun metalName(metal: AwardMetal): String = when (metal) {
        AwardMetal.BRONZE -> "Bronze"
        AwardMetal.SILVER -> "Silver"
        AwardMetal.GOLD -> "Gold"
    }

    /**
     * One logged set, as the PR log judged it. [previousBestWeightLb] / [previousBestReps] are the best
     * set it beat (null when there was none). [lifterName] is set only in partner mode.
     */
    data class LoggedSet(
        val exerciseName: String,
        /** A bodyweight exercise: its PR is the most reps, whatever the load (PR log rule). */
        val bodyweight: Boolean = false,
        val weightLb: Double,
        val reps: Int,
        val unit: String,
        val newPr: Boolean,
        val firstTime: Boolean,
        val previousBestWeightLb: Double? = null,
        val previousBestReps: Int? = null,
        val lifterName: String? = null,
        val accentHex: String? = null,
        /** A Smart Bar move: [weightLb] and [previousBestWeightLb] are per arm and show as bar totals ([BarWeight]). */
        val barTotal: Boolean = false
    )

    /** Null: an ordinary set, nothing to show. A PR wins over "first" if both were ever reported. */
    fun eventFor(logged: LoggedSet): Event? {
        // Everything below shows weights as given: on a bar move, the totals on the bar, labelled "total".
        val bar = logged.barTotal
        val set = if (!bar) logged else logged.copy(
            weightLb = BarWeight.shownLb(logged.weightLb, true),
            previousBestWeightLb = logged.previousBestWeightLb?.let { BarWeight.shownLb(it, true) }
        )
        val lifter = set.lifterName?.trim()?.takeIf { it.isNotEmpty() }
        val exercise = set.exerciseName.trim().ifEmpty { "Exercise" }
        return when {
            set.newPr -> Celebrate(
                headline = if (lifter != null) "New PR for $lifter!" else "New PR!",
                detail = listOfNotNull(
                    exercise,
                    if (set.bodyweight) repsText(set.reps) else liftText(set.weightLb, set.reps, set.unit, bar),
                    if (set.bodyweight) repGainText(set.previousBestReps, set.reps)
                    else gainText(set.previousBestWeightLb, set.previousBestReps, set.weightLb, set.reps, set.unit, bar)
                ).joinToString(SEPARATOR),
                accentHex = set.accentHex,
                card = cardFor(set, exercise, lifter, bar)
            )
            set.firstTime -> FirstTime(
                note = (if (lifter != null) "First time for $lifter! " else "First time! ") + exercise,
                accentHex = set.accentHex
            )
            else -> null
        }
    }

    /**
     * The PR card's parts for [set]. The big number counts up from the old best when the gain shows:
     * the weight when it is heavier at display precision, the reps at the same weight (or for a
     * bodyweight PR); nothing without an old best. [set]'s weights are already as shown; [bar] labels them "total".
     */
    private fun cardFor(set: LoggedSet, exercise: String, lifter: String?, bar: Boolean): PrCard {
        val previousWeight = set.previousBestWeightLb
        val previousReps = set.previousBestReps
        val repsHero = set.bodyweight || isUnloaded(set.weightLb)
        val now = displayTenths(set.weightLb, set.unit)
        val moreReps = previousReps != null && set.reps > previousReps
        val counts = when {
            set.bodyweight -> if (moreReps) Counts.REPS else Counts.NOTHING
            previousWeight == null || previousReps == null -> Counts.NOTHING
            // Counting up from an unloaded old best ("0 lb") would read oddly: the chip says the gain.
            !repsHero && !isUnloaded(previousWeight) && displayTenths(previousWeight, set.unit) < now -> Counts.WEIGHT
            abs(set.weightLb - previousWeight) <= WEIGHT_EPSILON && moreReps -> Counts.REPS
            else -> Counts.NOTHING
        }
        val to = when (counts) {
            Counts.REPS -> set.reps * TENTHS
            Counts.WEIGHT, Counts.NOTHING -> if (repsHero) set.reps * TENTHS else now
        }
        val from = when (counts) {
            Counts.WEIGHT -> displayTenths(previousWeight ?: set.weightLb, set.unit)
            Counts.REPS -> (previousReps ?: set.reps) * TENTHS
            Counts.NOTHING -> to
        }
        return PrCard(
            exercise = exercise,
            lifterName = lifter,
            weightTenths = if (repsHero) null else now,
            reps = set.reps,
            unitLabel = if (repsHero) (if (set.reps == 1) "rep" else "reps") else unitLabel(set.unit, bar),
            counts = counts,
            countFromTenths = from,
            countStepTenths = countStep(from, to),
            gain = if (set.bodyweight) repGainText(previousReps, set.reps)
            else gainText(previousWeight, previousReps, set.weightLb, set.reps, set.unit, bar),
            best = when {
                set.bodyweight -> previousReps?.let { BEST_WAS + repsText(it) }
                previousWeight == null || previousReps == null -> null
                // Heavier only below display precision: an old best that reads the same or better would confuse.
                !repsHero && displayTenths(previousWeight, set.unit) == now && !moreReps -> null
                else -> BEST_WAS + liftText(previousWeight, previousReps, set.unit, bar)
            }
        )
    }

    /** [weightLb] in tenths of [unit], as History shows it ([Units.formatDisplayWeight]). */
    private fun displayTenths(weightLb: Double, unit: String): Int =
        Math.round(Units.formatDisplayWeight(weightLb, unit) * TENTHS).toInt()

    /** "110 lb × 8" ("220 lb total × 8" for a bar total, [bar]); a bodyweight set (no load) is "15 reps". */
    fun liftText(weightLb: Double, reps: Int, unit: String, bar: Boolean = false): String =
        if (isUnloaded(weightLb)) repsText(reps)
        else "${Units.formatCompactWeight(weightLb, unit)} ${unitLabel(unit, bar)} × $reps"

    /**
     * How much the set beat the old best: "+10 lb" when heavier, "+2 reps" at the same weight, null when
     * there was no old best or the gain doesn't show at display precision (e.g. 1 lb in kg).
     * Weight gains are the difference of the two displayed weights, so the numbers on screen add up. On a bar
     * total ([bar]) the gain is in the total too: "+10 lb total".
     */
    fun gainText(previousWeightLb: Double?, previousReps: Int?, weightLb: Double, reps: Int, unit: String, bar: Boolean = false): String? {
        if (previousWeightLb == null || previousReps == null) return null
        val shownNow = Units.formatDisplayWeight(weightLb, unit)
        val shownBefore = Units.formatDisplayWeight(previousWeightLb, unit)
        val weightGain = shownNow - shownBefore
        return when {
            weightGain > WEIGHT_EPSILON ->
                "+${formatGain(weightGain)} ${unitLabel(unit, bar)}"
            abs(weightLb - previousWeightLb) <= WEIGHT_EPSILON && reps > previousReps ->
                "+${repsText(reps - previousReps)}"
            else -> null
        }
    }

    /** A bodyweight PR's gain: "+3 reps" over the old best, whatever either set's load. */
    fun repGainText(previousReps: Int?, reps: Int): String? =
        previousReps?.takeIf { reps > it }?.let { "+${repsText(reps - it)}" }

    /**
     * The PR log's bodyweight test: the exercise's attachment is BODYWEIGHT, ignoring case and the
     * spaces, tabs and line breaks the PR log trims (`PrLog.isBodyweightSql`).
     */
    fun isBodyweight(accessory: String?): Boolean =
        accessory?.trim(' ', '\t', '\n', '\r').equals(Accessories.BODYWEIGHT, ignoreCase = true)

    private fun formatGain(value: Double): String =
        String.format(Locale.US, "%.1f", value).removeSuffix(".0")

    private fun repsText(reps: Int): String = if (reps == 1) "1 rep" else "$reps reps"

    /** "lb" / "kg"; "lb total" / "kg total" on a bar move ([BarWeight.unitWord]). */
    private fun unitLabel(unit: String, bar: Boolean = false): String = BarWeight.unitWord(unit, bar)

    private fun isUnloaded(weightLb: Double): Boolean = weightLb <= WEIGHT_EPSILON

    const val SEPARATOR = " · "
    private const val WEIGHT_EPSILON = 1e-6

    /** Timings shared by the overlay; ~3 s for a PR, shorter for the "first time" note. */
    const val CELEBRATE_DURATION_MS = 3000L
    const val FIRST_TIME_DURATION_MS = 1800L
    /** Awards: as long as a PR for one worth [AWARD_BIG_POINTS] or more, a short toast below that. */
    const val AWARD_BIG_DURATION_MS = CELEBRATE_DURATION_MS
    const val AWARD_SMALL_DURATION_MS = FIRST_TIME_DURATION_MS
    const val AWARD_BIG_POINTS = 25

    const val AWARD_UNLOCKED = "Award unlocked"
    /** The award cards' eyebrow. */
    const val AWARD_EYEBROW = "AWARD UNLOCKED"
    private const val TOP_TIER = "Top tier"
    /** Starts the announcement of an award joining a PR card ([Celebrate.awardLine]). */
    const val AWARD_LINE_PREFIX = "$AWARD_UNLOCKED: "
    private const val SCORE_PREFIX = "Score "
    /** Fits "Score " and any Int with grouping commas and a sign. */
    const val SCORE_BUFFER_CHARS = 24
    /** Fits any Int as tenths, with its sign and decimal point ([writeTenths]). */
    const val TENTHS_BUFFER_CHARS = 13
    /** Tenths per whole number, and per half ([countStep]). */
    const val TENTHS = 10
    private const val HALF_TENTHS = 5
    private const val BEST_WAS = "Best was "
    /** The PR card's eyebrow. */
    const val PR_EYEBROW = "NEW PR"
    /** [backOut]'s overshoot. */
    private const val BACK_OUT = 1.6f
    private const val HALF = 0.5f
    /**
     * The least contrast the PR card's accent text needs: WCAG AA for large text, which all of it is
     * (the 64 dp hero, the 28 dp unit, and the 18 dp ExtraBold gain chip, about the large-bold size).
     */
    const val MIN_ACCENT_TEXT_CONTRAST = 3.0
    /** The trophy tint's floor against the screen behind it (WCAG's non-text contrast ratio). */
    const val MIN_GRAPHIC_CONTRAST = 3.0
    /** The PR card's gain chip: the accent at this alpha over the card. */
    const val PR_CHIP_FILL_ALPHA = 0.16f
    /** The award cards' points chip: gold at this alpha over the card. */
    const val AWARD_CHIP_FILL_ALPHA = 0.16f
    /** The least contrast the award cards' small gold text needs (WCAG AA for normal text). */
    const val MIN_SMALL_TEXT_CONTRAST = 4.5
    private const val OPAQUE = 0xFF shl 24
    /** [readableInk] lifts an accent toward the theme ink in this many steps. */
    private const val INK_LIFT_STEPS = 10
    /** The dark ink for text on a light accent fill (as [com.swonal.kiosk.model.ColorMath.getContrastTextColor]). */
    const val DARK_ON_ACCENT = 0xFF07090E.toInt()
    /** The light ink for text on a dark accent fill. */
    const val LIGHT_ON_ACCENT = 0xFFFFFFFF.toInt()

    /**
     * The trophy / medal pop's overshoot tension, and the scale the trophy and medal bitmaps are
     * rasterized at: at least the pop's peak (about 1.154 for this tension), so the pop only ever
     * scales them down.
     */
    const val POP_TENSION = 2.2f
    const val MEDAL_RASTER_SCALE = 1.2f
}
