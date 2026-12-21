package com.swonal.kiosk.ui.dialogs.summary

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.swonal.kiosk.R
import com.swonal.kiosk.heartrate.HeartRateSummary
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.ui.PressFeedback
import java.util.Locale
import kotlin.math.min

/**
 * The summary card's outer column: never taller than [MAX_SCREEN_FRACTION] of the screen. Its scroll
 * body is the one child with a weight, so when everything is taller than that, only the body shrinks
 * (and scrolls) and the header and footer stay in full.
 */
internal class SummaryCardLayout(context: Context) : LinearLayout(context) {
    init {
        orientation = VERTICAL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cap = (resources.displayMetrics.heightPixels * MAX_SCREEN_FRACTION).toInt()
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val size = if (mode == MeasureSpec.UNSPECIFIED) cap else min(MeasureSpec.getSize(heightMeasureSpec), cap)
        val boundedMode = if (mode == MeasureSpec.EXACTLY) MeasureSpec.EXACTLY else MeasureSpec.AT_MOST
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(size, boundedMode))
    }

    companion object {
        /** The whole card (header, scroll body, footer) fits in this much of the screen height. */
        const val MAX_SCREEN_FRACTION = 0.9f
    }
}

/** The header, and how to add the owner's weekly streak to it once the awards read has it. */
internal class SummaryHeader(val view: View, val showStreak: (String) -> Unit)

/**
 * One cell of the stat strip; TalkBack reads [spokenLabel] instead of the short [label], and [spokenValue]
 * (when given) instead of [value].
 */
internal data class StatCell(val label: String, val value: String, val spokenLabel: String, val spokenValue: String? = null)

/**
 * Builds the summary's views from the theme tokens ([SwonalPalette], [SwonalFonts]), so every part
 * works in the dark and light themes with any accent. Accent text and marks use [SwonalPalette.accentInk]
 * (the accent on dark, a darker mix on light). Classic Views only; nothing here reads data or animates
 * by itself ([SummaryMotion] does that).
 */
internal class SummaryViews(private val ctx: Context, val p: SwonalPalette) {

    private val density = ctx.resources.displayMetrics.density

    fun dp(value: Int): Int = (value * density).toInt()

    fun text(value: CharSequence, sp: Float, face: Typeface, color: Int, lines: Int = 1): TextView = TextView(ctx).apply {
        text = value
        textSize = sp
        typeface = face
        setTextColor(color)
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
    }

    /** A number in tabular mono that is never cut short. */
    fun number(value: String, sp: Float, color: Int = p.textPrimary): TextView =
        text(value, sp, SwonalFonts.monoExtraBold(ctx), color).apply {
            fontFeatureSettings = "tnum"
            ellipsize = null
        }

    fun vertical(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    fun horizontal(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun matchWidth(topDp: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(topDp) }

    private fun wrap(startDp: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { marginStart = dp(startDp) }

    private fun icon(res: Int, color: Int, sizeDp: Int): Drawable? =
        ContextCompat.getDrawable(ctx, res)?.mutate()?.apply {
            setTint(color)
            setBounds(0, 0, dp(sizeDp), dp(sizeDp))
        }

    private fun iconView(res: Int, color: Int, sizeDp: Int): ImageView = ImageView(ctx).apply {
        setImageResource(res)
        setColorFilter(color)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp), Gravity.CENTER)
    }

    private fun rounded(color: Int, radiusDp: Float, oval: Boolean = false) = GradientDrawable().apply {
        if (oval) shape = GradientDrawable.OVAL else cornerRadius = radiusDp * density
        setColor(color)
    }

    /** [text] with its " · " separators read as pauses, not as a dot. */
    private fun spoken(text: String): String = text.replace(" · ", ", ")

    /** Hides [views] (and a group's children) from TalkBack: their parent reads one description for all of them. */
    private fun silence(vararg views: View) = views.forEach {
        it.importantForAccessibility = if (it is ViewGroup) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** A small uppercase section title, with an optional icon in the same color. */
    fun heading(value: String, color: Int, iconRes: Int? = null): TextView =
        text(value, HEADING_SP, SwonalFonts.interExtraBold(ctx), color).apply {
            letterSpacing = HEADING_TRACKING
            gravity = Gravity.CENTER_VERTICAL
            if (iconRes != null) {
                setCompoundDrawables(icon(iconRes, color, HEADING_ICON_DP), null, null, null)
                compoundDrawablePadding = dp(8)
            }
        }

    /** A small rounded label: success colors when [positive], muted otherwise. */
    fun chip(value: String, positive: Boolean): TextView =
        text(value, CHIP_SP, SwonalFonts.interExtraBold(ctx), if (positive) p.successText else p.textMuted).apply {
            ellipsize = null
            background = if (positive) {
                p.successPillDrawable(density, CHIP_RADIUS_DP, interactive = false)
            } else {
                p.elevatedPillDrawable(density, CHIP_RADIUS_DP, interactive = false)
            }
            setPadding(dp(9), dp(3), dp(9), dp(3))
        }

    fun card(): SummaryCardLayout = SummaryCardLayout(ctx).apply { background = p.dialogCardDrawable(density, CARD_RADIUS_DP) }

    /** Badge, "WORKOUT COMPLETE", the routine name and [subline] centered, with a 48 dp close button. */
    fun header(title: String, subline: String?, onClose: () -> Unit): SummaryHeader {
        val frame = FrameLayout(ctx)
        val column = vertical().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(CLOSE_SIZE_DP + 16), dp(24), dp(CLOSE_SIZE_DP + 16), dp(4))
        }
        column.addView(FrameLayout(ctx).apply {
            background = rounded(p.accentMuted, 0f, oval = true)
            addView(iconView(R.drawable.ic_check_circle, p.accentInk, BADGE_ICON_DP))
        }, LinearLayout.LayoutParams(dp(BADGE_DP), dp(BADGE_DP)))
        column.addView(text("WORKOUT COMPLETE", KICKER_SP, SwonalFonts.monoExtraBold(ctx), p.accentInk).apply {
            letterSpacing = KICKER_TRACKING
        }, wrap().apply { topMargin = dp(12) })
        column.addView(text(title, TITLE_SP, SwonalFonts.interBlack(ctx), p.textPrimary, lines = 2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }, matchWidth(4))
        val sub = text(subline.orEmpty(), SUBLINE_SP, SwonalFonts.interSemiBold(ctx), p.textMuted, lines = 2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = if (subline == null) View.GONE else View.VISIBLE
            contentDescription = subline?.let { spoken(it) }
        }
        column.addView(sub, matchWidth(6))
        frame.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        frame.addView(FrameLayout(ctx).apply {
            background = p.elevatedPillDrawable(density, 12f)
            contentDescription = "Close workout summary"
            isClickable = true
            isFocusable = true
            setOnClickListener { onClose() }
            addView(iconView(R.drawable.ic_close, p.textMuted, CLOSE_ICON_DP))
        }.also { PressFeedback.attachSingle(it) }, FrameLayout.LayoutParams(dp(CLOSE_SIZE_DP), dp(CLOSE_SIZE_DP), Gravity.TOP or Gravity.END)
            .apply { setMargins(dp(14), dp(14), dp(14), dp(14)) })
        return SummaryHeader(frame) { streak ->
            val line = SpannableStringBuilder()
            if (subline != null) line.append(subline).append(" · ")
            val start = line.length
            line.append("  ").append(streak)
            icon(R.drawable.ic_flame, p.warningText, STREAK_ICON_DP)?.let {
                line.setSpan(ImageSpan(it, ImageSpan.ALIGN_BASELINE), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            line.setSpan(ForegroundColorSpan(p.warningText), start, line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sub.text = line
            sub.contentDescription = spoken(listOfNotNull(subline, streak).joinToString(" · "))
            sub.visibility = View.VISIBLE
        }
    }

    /** The total weight, large, counting up, with "LB LIFTED" under it ([VsLastTimeChip] may add its chip below). */
    fun hero(value: Long, unit: String, motion: SummaryMotion): LinearLayout = vertical().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        layoutParams = matchWidth(SECTION_GAP_DP)
        contentDescription = "${groupedWhole(value)} ${if (unitWord(unit) == "kg") "kilograms" else "pounds"} lifted"
        val digits = number("", HERO_SP).apply { gravity = Gravity.CENTER }
        silence(digits)
        addView(digits, wrap())
        motion.countUp(digits, value)
        addView(horizontal().apply {
            addView(text("${unitWord(unit).uppercase(Locale.US)} LIFTED", HERO_LABEL_SP, SwonalFonts.monoBold(ctx), p.textMuted).apply {
                letterSpacing = HERO_LABEL_TRACKING
                silence(this)
            })
        }, wrap().apply { topMargin = dp(6) })
    }

    /** Equal cells side by side on one strip, split by hairlines. */
    fun statStrip(cells: List<StatCell>): View = horizontal().apply {
        background = p.elevatedPillDrawable(density, STRIP_RADIUS_DP, interactive = false)
        layoutParams = matchWidth(SECTION_GAP_DP)
        cells.forEachIndexed { i, cell ->
            if (i > 0) {
                addView(View(ctx).apply { setBackgroundColor(p.borderSubtle) },
                    LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(0, dp(10), 0, dp(10)) })
            }
            addView(vertical().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), dp(12), dp(8), dp(12))
                contentDescription = "${cell.spokenLabel} ${cell.spokenValue ?: if (cell.value == NO_VALUE) "none" else cell.value}"
                val value = number(cell.value, STAT_SP)
                val label = text(cell.label, STAT_LABEL_SP, SwonalFonts.interExtraBold(ctx), p.textMuted).apply { letterSpacing = HEADING_TRACKING }
                silence(value, label)
                addView(value, wrap())
                addView(label, wrap().apply { topMargin = dp(3) })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    /** [cells] in rows of [columns] equal columns, the last row padded with blanks. */
    fun grid(cells: List<View>, columns: Int, gapDp: Int): LinearLayout = vertical().apply {
        cells.chunked(columns).forEachIndexed { r, rowCells ->
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                for (c in 0 until columns) {
                    addView(rowCells.getOrNull(c) ?: View(ctx), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                        .apply { if (c > 0) marginStart = dp(gapDp) })
                }
            }, matchWidth(if (r > 0) gapDp else 0))
        }
    }

    /** "2 NEW PERSONAL RECORDS" and a card per record: two columns, or one full-width card alone. */
    fun prSection(cards: List<PrCardText>, motion: SummaryMotion): View = vertical().apply {
        layoutParams = matchWidth(SECTION_GAP_DP)
        val title = if (cards.size == 1) "1 NEW PERSONAL RECORD" else "${cards.size} NEW PERSONAL RECORDS"
        addView(heading(title, p.accentInk, R.drawable.ic_trophy))
        val views = cards.mapIndexed { i, card -> prCard(card).also { motion.pop(it, i) } }
        addView(grid(views, if (cards.size == 1) 1 else 2, CARD_GAP_DP), matchWidth(10))
    }

    private fun prCard(card: PrCardText): View = vertical().apply {
        background = p.accentMutedDrawable(density, CARD_TILE_RADIUS_DP, 1f, interactive = false)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        contentDescription = card.spoken
        val name = text(card.name, PR_NAME_SP, SwonalFonts.interExtraBold(ctx), p.textPrimary)
        val headline = number(card.headline, PR_HEADLINE_SP, p.accentInk)
        val unit = text(card.unitLabel, PR_UNIT_SP, SwonalFonts.interBold(ctx), p.textMuted)
        silence(name, headline, unit)
        addView(name, matchWidth())
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(headline, wrap())
            addView(unit, wrap(6))
        }, matchWidth(4))
        // Two lines, so a long "was … · est. 1RM …" wraps on a narrow card instead of cutting a number short.
        card.detail?.let { addView(text(it, DETAIL_SP, SwonalFonts.monoBold(ctx), p.textMuted, lines = 2).also { d -> silence(d) }, matchWidth(4)) }
    }

    /** A row for the Strength and heart-rate tiles; each tile carries its own top margin, so an empty row takes no room. */
    fun tileRow(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = matchWidth()
    }

    /** A tile for [tileRow]: it shares the row equally with the other tile, or fills it alone. */
    fun tile(): LinearLayout = vertical().apply {
        background = p.elevatedPillDrawable(density, CARD_TILE_RADIUS_DP, interactive = false)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { topMargin = dp(SECTION_GAP_DP) }
    }

    fun tileLabel(value: String, iconRes: Int, iconColor: Int): TextView =
        text(value, TILE_LABEL_SP, SwonalFonts.interExtraBold(ctx), p.textMuted).apply {
            letterSpacing = TILE_LABEL_TRACKING
            gravity = Gravity.CENTER_VERTICAL
            setCompoundDrawables(icon(iconRes, iconColor, TILE_ICON_DP), null, null, null)
            compoundDrawablePadding = dp(6)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    /** Opens a gap after [tile] when another tile shares its row (a lone tile fills the row edge to edge). */
    fun tileGap(tile: View) {
        val row = tile.parent as? ViewGroup ?: return
        (tile.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = if (row.childCount > 1) dp(CARD_GAP_DP) else 0
    }

    /** The Strength tile's trend line, in the accent. */
    fun sparkline(levels: FloatArray): View = SparklineView(ctx, levels, p.accentInk, p.accentMuted).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = matchWidth(8).apply { height = dp(SPARKLINE_HEIGHT_DP) }
    }

    /**
     * Average and peak heart rate, the time in each zone as a bar ([zoneColor] of zone 1..5) and the
     * zone with the most time.
     */
    fun heartRateTile(hr: HeartRateSummary, zoneColor: (Int) -> Int, motion: SummaryMotion): View = tile().apply {
        val dominant = dominantZoneText(hr.zoneMs)
        contentDescription = "Heart rate, average ${hr.averageBpm}, peak ${hr.peakBpm} beats per minute" +
            (dominant?.let { ", " + it.replace(" · ", ", ") } ?: "")
        addView(tileLabel("HEART RATE", R.drawable.ic_activity, p.criticalText))
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(number("${hr.averageBpm}", TILE_NUMBER_SP), wrap())
            addView(text("avg", DETAIL_SP, SwonalFonts.interBold(ctx), p.textMuted).apply { ellipsize = null }, wrap(6))
            addView(text("· ${hr.peakBpm} peak", DETAIL_SP, SwonalFonts.monoBold(ctx), p.textMuted).apply { ellipsize = null }, wrap(6))
            silence(this)
        }, matchWidth(8))
        if (dominant != null) {
            val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            hr.zoneMs.forEachIndexed { i, ms ->
                if (ms > 0L) {
                    bar.addView(View(ctx).apply { background = rounded(zoneColor(i + 1), BAR_RADIUS_DP) },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, ms.toFloat()).apply { if (bar.childCount > 0) marginStart = dp(2) })
                }
            }
            silence(bar)
            addView(bar, matchWidth(10).apply { height = dp(HR_BAR_HEIGHT_DP) })
            motion.grow(bar)
            addView(text(dominant, ZONE_SP, SwonalFonts.interSemiBold(ctx), p.textMuted, lines = 2).also { silence(it) }, matchWidth(8))
        }
    }

    /** One earned award: a medal, its title (up to two lines) and its points (never cut). */
    fun awardChip(title: String, points: String, spoken: String): View = horizontal().apply {
        background = p.elevatedPillDrawable(density, CHIP_CARD_RADIUS_DP, interactive = false)
        setPadding(dp(8), dp(8), dp(10), dp(8))
        contentDescription = spoken
        addView(FrameLayout(ctx).apply {
            background = rounded(p.accentMuted, AWARD_ICON_BOX_RADIUS_DP)
            addView(iconView(R.drawable.ic_award_medal, p.accentInk, AWARD_ICON_DP))
        }, LinearLayout.LayoutParams(dp(AWARD_ICON_BOX_DP), dp(AWARD_ICON_BOX_DP)))
        addView(vertical().apply {
            addView(text(title, AWARD_TITLE_SP, SwonalFonts.interExtraBold(ctx), p.textPrimary, lines = 2))
            addView(text(points, AWARD_POINTS_SP, SwonalFonts.monoBold(ctx), p.textMuted).apply { ellipsize = null })
            silence(this)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
    }

    /** The accent at a lower alpha for each next muscle segment, so neighbors differ in lightness. */
    private fun muscleColor(index: Int): Int = ColorMath.withAlpha(p.accentInk, MUSCLE_ALPHAS[index.coerceAtMost(MUSCLE_ALPHAS.size - 1)])

    /** "MUSCLES WORKED": one bar split by share, and a legend with each group's percentage. */
    fun muscleSection(split: MuscleSplit, motion: SummaryMotion): View = vertical().apply {
        layoutParams = matchWidth(SECTION_GAP_DP)
        val basis = if (split.bySets) "by sets" else "by volume"
        contentDescription = "Muscles worked $basis: " + split.shares.joinToString(", ") { "${it.name} ${it.label.replace("<", "under ")}" }
        val head = horizontal()
        head.addView(heading("MUSCLES WORKED", p.textMuted), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(text(basis, DETAIL_SP, SwonalFonts.monoBold(ctx), p.textMuted).apply { ellipsize = null }, wrap(8))
        val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        split.shares.forEachIndexed { i, share ->
            bar.addView(View(ctx).apply { background = rounded(muscleColor(i), BAR_RADIUS_DP) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, share.weight).apply { if (i > 0) marginStart = dp(2) })
        }
        val legend = split.shares.mapIndexed { i, share ->
            horizontal().apply {
                addView(View(ctx).apply { background = rounded(muscleColor(i), BAR_RADIUS_DP) },
                    LinearLayout.LayoutParams(dp(LEGEND_SWATCH_DP), dp(LEGEND_SWATCH_DP)))
                addView(text(share.name, LEGEND_SP, SwonalFonts.interBold(ctx), p.textPrimary),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
                addView(number(share.label, LEGEND_SP, p.textMuted), wrap(6))
            }
        }
        addView(head, matchWidth())
        addView(bar, matchWidth(10).apply { height = dp(MUSCLE_BAR_HEIGHT_DP) })
        addView(grid(legend, LEGEND_COLUMNS, 6), matchWidth(10))
        motion.grow(bar)
        for (i in 0 until childCount) silence(getChildAt(i))
    }

    /**
     * "Exercise breakdown": a ≥48 dp toggle row and, when [expanded], one row per exercise. [onToggle]
     * gets the new state, for the dialog to keep across recreation.
     */
    fun breakdown(lines: List<ExerciseLine>, expanded: Boolean, onToggle: (Boolean) -> Unit): View = vertical().apply {
        background = p.recessedStripDrawable(density, CHIP_CARD_RADIUS_DP)
        layoutParams = matchWidth(SECTION_GAP_DP)
        val count = if (lines.size == 1) "1 exercise" else "${lines.size} exercises"
        val chevron = iconView(R.drawable.ic_chevron_right, p.textMuted, CHEVRON_DP)
        val rows = vertical().apply { setPadding(dp(16), dp(4), dp(16), dp(10)) }
        lines.forEach { line -> rows.addView(exerciseRow(line), matchWidth()) }
        val toggle = horizontal().apply {
            minimumHeight = dp(TOGGLE_MIN_HEIGHT_DP)
            setPadding(dp(16), 0, dp(16), 0)
            isClickable = true
            isFocusable = true
            addView(text("Exercise breakdown", BREAKDOWN_TITLE_SP, SwonalFonts.interBold(ctx), p.textPrimary),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(text(count, BREAKDOWN_COUNT_SP, SwonalFonts.interSemiBold(ctx), p.textMuted).apply { ellipsize = null }, wrap(8))
            addView(chevron, LinearLayout.LayoutParams(dp(CHEVRON_DP), dp(CHEVRON_DP)).apply { marginStart = dp(8) })
            for (i in 0 until childCount) silence(getChildAt(i))
        }.also { PressFeedback.attachSingle(it) }
        fun show(open: Boolean) {
            rows.visibility = if (open) View.VISIBLE else View.GONE
            chevron.rotation = if (open) CHEVRON_UP else CHEVRON_DOWN
            toggle.contentDescription = "Exercise breakdown, $count, ${if (open) "expanded" else "collapsed"}"
        }
        show(expanded)
        toggle.setOnClickListener {
            val open = rows.visibility != View.VISIBLE
            show(open)
            onToggle(open)
        }
        addView(toggle, matchWidth())
        addView(rows, matchWidth())
    }

    private fun exerciseRow(line: ExerciseLine): View = horizontal().apply {
        minimumHeight = dp(ROW_MIN_HEIGHT_DP)
        contentDescription = line.spoken
        addView(text(line.name, ROW_SP, SwonalFonts.interBold(ctx), p.textPrimary),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (line.pr) {
            addView(text("PR", PR_TAG_SP, SwonalFonts.interBlack(ctx), p.accentTextColor).apply {
                ellipsize = null
                letterSpacing = PR_TAG_TRACKING
                background = p.accentPillDrawable(density, PR_TAG_RADIUS_DP, interactive = false)
                setPadding(dp(6), dp(2), dp(6), dp(2))
            }, wrap(8))
        }
        addView(text(line.sets, ROW_DETAIL_SP, SwonalFonts.monoBold(ctx), p.textMuted).apply { ellipsize = null },
            LinearLayout.LayoutParams(dp(SETS_COLUMN_DP), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
        addView(number(line.best, ROW_SP).apply {
            gravity = Gravity.END
            minWidth = dp(BEST_COLUMN_DP)
        }, wrap(8))
        for (i in 0 until childCount) silence(getChildAt(i))
    }

    /** A centered muted line, e.g. when the workout has no sets. */
    fun note(value: String): TextView = text(value, ZONE_SP, SwonalFonts.interSemiBold(ctx), p.textMuted, lines = 3).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        layoutParams = matchWidth(SECTION_GAP_DP)
    }

    companion object {
        /** The stat strip's value when there is none (no RPE logged). */
        const val NO_VALUE = "—"

        const val SECTION_GAP_DP = 14
        const val CARD_RADIUS_DP = 24f
        const val CLOSE_SIZE_DP = 48

        private const val CARD_GAP_DP = 12
        private const val CARD_TILE_RADIUS_DP = 18f
        private const val CHIP_CARD_RADIUS_DP = 14f
        private const val STRIP_RADIUS_DP = 16f
        private const val CHIP_RADIUS_DP = 12f
        private const val BAR_RADIUS_DP = 3f
        private const val PR_TAG_RADIUS_DP = 6f
        private const val AWARD_ICON_BOX_RADIUS_DP = 10f

        private const val BADGE_DP = 56
        private const val BADGE_ICON_DP = 32
        private const val CLOSE_ICON_DP = 18
        private const val STREAK_ICON_DP = 14
        private const val HEADING_ICON_DP = 16
        private const val TILE_ICON_DP = 14
        private const val AWARD_ICON_BOX_DP = 32
        private const val AWARD_ICON_DP = 16
        private const val CHEVRON_DP = 18
        private const val LEGEND_SWATCH_DP = 10
        private const val SPARKLINE_HEIGHT_DP = 30
        private const val HR_BAR_HEIGHT_DP = 8
        private const val MUSCLE_BAR_HEIGHT_DP = 12
        private const val TOGGLE_MIN_HEIGHT_DP = 56
        private const val ROW_MIN_HEIGHT_DP = 36
        private const val SETS_COLUMN_DP = 64
        private const val BEST_COLUMN_DP = 80
        private const val LEGEND_COLUMNS = 3

        private const val KICKER_SP = 12.5f
        private const val TITLE_SP = 28f
        private const val SUBLINE_SP = 14.5f
        private const val HERO_SP = 58f
        private const val HERO_LABEL_SP = 13f
        private const val STAT_SP = 22f
        private const val STAT_LABEL_SP = 11f
        private const val HEADING_SP = 12f
        private const val PR_NAME_SP = 15f
        private const val PR_HEADLINE_SP = 30f
        private const val PR_UNIT_SP = 13f
        private const val DETAIL_SP = 12.5f
        private const val TILE_LABEL_SP = 11.5f
        const val TILE_NUMBER_SP = 32f
        private const val ZONE_SP = 13f
        private const val CHIP_SP = 12.5f
        private const val AWARD_TITLE_SP = 13.5f
        private const val AWARD_POINTS_SP = 11.5f
        private const val LEGEND_SP = 13f
        private const val BREAKDOWN_TITLE_SP = 14.5f
        private const val BREAKDOWN_COUNT_SP = 13f
        private const val ROW_SP = 13.5f
        private const val ROW_DETAIL_SP = 12f
        private const val PR_TAG_SP = 10.5f

        private const val KICKER_TRACKING = 0.22f
        private const val HERO_LABEL_TRACKING = 0.24f
        private const val HEADING_TRACKING = 0.14f
        private const val TILE_LABEL_TRACKING = 0.12f
        private const val PR_TAG_TRACKING = 0.08f

        /** ic_chevron_right turned to point down (collapsed) or up (expanded). */
        private const val CHEVRON_DOWN = 90f
        private const val CHEVRON_UP = -90f

        /** Alpha of the accent for muscle segments 1..5, in bar order (largest first, a merged "Other" last). */
        private val MUSCLE_ALPHAS = floatArrayOf(1f, 0.8f, 0.62f, 0.46f, 0.34f)
    }
}
