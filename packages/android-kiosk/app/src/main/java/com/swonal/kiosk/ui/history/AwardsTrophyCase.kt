package com.swonal.kiosk.ui.history

import android.annotation.SuppressLint
import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.theme.SwonalFonts

/**
 * The Awards tab's Trophy case: every award the lifter has earned, the most recently earned first, as a
 * wrapping grid of tiles ([AwardTileGrid]), appended to [AwardsTab]'s body right after the Weekly streak
 * section in the same render pass, from the same [AwardState] and load key (no read of its own). Each tile
 * is the award's icon badge ([awardIconBadge]), its name and its highest tier or count
 * ([AwardsTabModel.trophyCase]); a tile is one tappable card, D-pad focusable with a focus ring
 * ([tappableCard]) and one TalkBack stop ([readAsOneStop]), that opens the award's panel as the Ladders and
 * Badges cards do ([openAwardPanel]). With nothing earned yet it shows [AwardsTabModel.TROPHY_CASE_EMPTY].
 *
 * @param sectionTitle the tab's own section heading, so this section looks like the ones around it.
 */
internal class AwardsTrophyCase(
    private val host: HistoryHost,
    private val sectionTitle: (String) -> TextView
) {
    private val ctx = host.context
    private val p = host.palette
    private val density = ctx.resources.displayMetrics.density

    /** Adds the Trophy case section to [body]: weights in [key]'s unit. */
    fun render(body: LinearLayout, state: AwardState, key: AwardsTabModel.LoadKey) {
        body.addView(sectionTitle(TITLE).apply { setPadding(0, host.dp(16), 0, host.dp(10)) })
        val trophies = AwardsTabModel.trophyCase(state.earned, key.unit)
        if (trophies.isEmpty()) {
            body.addView(line(AwardsTabModel.TROPHY_CASE_EMPTY, EMPTY_SP, p.textMuted, bold = false).apply {
                gravity = Gravity.START
                maxLines = 2
                setPadding(0, 0, 0, host.dp(10))
            })
            return
        }
        val grid = AwardTileGrid(ctx, host.dp(TILE_MIN_WIDTH_DP), host.dp(TILE_GAP_DP))
        trophies.forEach { trophy -> grid.addView(tile(trophy) { openAwardPanel(host, it, state, key) }) }
        body.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = host.dp(10) })
    }

    /** The award's icon badge over its name and its tier or count, centered. */
    private fun tile(trophy: AwardsTabModel.Trophy, open: (AwardId) -> Unit): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        minimumHeight = host.dp(TILE_MIN_HEIGHT_DP)
        setPadding(host.dp(10), host.dp(12), host.dp(10), host.dp(12))
        addView(awardIconBadge(ctx, p, density, trophy.badge, host.dp(ICON_DP)), LinearLayout.LayoutParams(host.dp(ICON_DP), host.dp(ICON_DP)))
        addView(line(trophy.name, NAME_SP, p.textPrimary, bold = true).apply { setPadding(0, host.dp(8), 0, 0) })
        addView(line(trophy.detail, DETAIL_SP, p.textMuted, bold = false).apply { setPadding(0, host.dp(2), 0, 0) })
        tappableCard(this, p, density, CARD_RADIUS_DP, { p.surfaceCardDrawable(density, CARD_RADIUS_DP) }) { open(trophy.id) }
        readAsOneStop(this, trophy.description)
    }

    private fun line(value: String, sizeSp: Float, color: Int, bold: Boolean): TextView = TextView(ctx).apply {
        text = value
        textSize = sizeSp
        typeface = if (bold) SwonalFonts.interBold(ctx) else SwonalFonts.interSemiBold(ctx)
        setTextColor(color)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private companion object {
        const val TITLE = "Trophy case"
        const val CARD_RADIUS_DP = 16f

        /**
         * A tile's narrowest: the grid fits as many columns as this allows. The Tonal's portrait screen
         * (1080 px at 213 dpi, about 810 dp) fits 4, so the 14 awards take 4 rows.
         */
        const val TILE_MIN_WIDTH_DP = 150
        const val TILE_GAP_DP = 10

        /** Above the 48 dp touch target, with room for the badge, the name and the tier. */
        const val TILE_MIN_HEIGHT_DP = 112
        const val ICON_DP = 48
        const val NAME_SP = 15f
        const val DETAIL_SP = 13f
        const val EMPTY_SP = 14f
    }
}

/**
 * A wrapping grid of equal tiles: as many columns as fit tiles at least [minTilePx] wide with [gapPx]
 * between them ([AwardsTabModel.gridColumns]); each row as tall as its tallest tile, so a row's tiles line
 * up. Children are laid out in order, start to end and top to bottom (mirrored right to left).
 */
@SuppressLint("ViewConstructor")
internal class AwardTileGrid(context: Context, private val minTilePx: Int, private val gapPx: Int) : ViewGroup(context) {

    private var columns = 1
    private var tilePx = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val shown = shownChildren()
        val inner = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            // No width to fit: one row of the narrowest tiles.
            shown.size * minTilePx + (shown.size - 1).coerceAtLeast(0) * gapPx
        } else {
            MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        }
        columns = AwardsTabModel.gridColumns(inner, minTilePx, gapPx)
        tilePx = ((inner - (columns - 1) * gapPx) / columns).coerceAtLeast(0)
        val tileWidth = MeasureSpec.makeMeasureSpec(tilePx, MeasureSpec.EXACTLY)
        var height = paddingTop + paddingBottom
        shown.chunked(columns).forEachIndexed { row, tiles ->
            tiles.forEach { it.measure(tileWidth, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)) }
            val rowPx = tiles.maxOf { it.measuredHeight }
            // Again at the row's height, so every tile of a row is drawn as tall.
            tiles.forEach { it.measure(tileWidth, MeasureSpec.makeMeasureSpec(rowPx, MeasureSpec.EXACTLY)) }
            height += rowPx + if (row > 0) gapPx else 0
        }
        setMeasuredDimension(
            resolveSize(inner + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(height, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        var top = paddingTop
        shownChildren().chunked(columns).forEach { tiles ->
            tiles.forEachIndexed { col, tile ->
                val offset = col * (tilePx + gapPx)
                val left = if (rtl) r - l - paddingRight - offset - tilePx else paddingLeft + offset
                tile.layout(left, top, left + tilePx, top + tile.measuredHeight)
            }
            top += tiles.maxOf { it.measuredHeight } + gapPx
        }
    }

    private fun shownChildren(): List<View> = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != View.GONE }
}
