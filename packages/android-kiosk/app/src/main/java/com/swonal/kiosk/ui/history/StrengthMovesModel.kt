package com.swonal.kiosk.ui.history

import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.strength.NotScoredReason
import com.swonal.kiosk.strength.StrengthEngine
import com.swonal.kiosk.strength.StrengthMoveScore
import com.swonal.kiosk.strength.StrengthRegion

/**
 * Pure text for the Strength tab's "what counts" section ([StrengthMovesSection], docs/history-design.md
 * §15): the lifter's scored moves per region, the moves that don't count and why, and how the Strength
 * Score works. Every number comes from the engine's [StrengthMoveScore]; nothing here recomputes a score.
 */
internal object StrengthMovesModel {
    const val TITLE = "What counts toward your Strength Score"
    const val NOT_SCORED_TITLE = "Not scored"
    const val HOW_TITLE = "How it works"
    const val UNKNOWN_NAME = "Unknown exercise"

    /** "How it works", in order. The window size comes from the engine, so the text follows the rule. */
    val HOW_IT_WORKS: List<String> = listOf(
        "Your Strength Score is the average of the parts you train (${regionList()}). Parts you haven't trained don't count yet.",
        "Each move counts its best estimated 1RM from its last ${StrengthEngine.WINDOW_WORKOUTS} workouts with a weighted set.",
        "Bodyweight, timed, off-Tonal and \"Full Body\" moves don't count.",
        "It's just for fun: your Strength Score never changes your weights."
    )

    /** One scored move: its name, rounded points, and "Est. 1RM 185 lb · 4 workouts" (workouts with a weighted set). */
    data class MoveLine(val name: String, val points: String, val detail: String, val description: String)

    /** One region's scored moves, in the report's order; [heading] is the region's label. */
    data class RegionMoves(val heading: String, val moves: List<MoveLine>)

    /** A move that doesn't count, with the reason shown for it. */
    data class NotScoredLine(val name: String, val reason: String, val description: String)

    /** The section; [regions] holds only regions with a scored move, in [StrengthRegion] order. */
    data class Section(val regions: List<RegionMoves>, val notScored: List<NotScoredLine>)

    /**
     * Groups [moves] (a [com.swonal.kiosk.strength.StrengthReport]'s, already in display order) by region,
     * keeping that order inside each region, and lists the not-scored moves in their own order. Strength
     * shows in [unit] through [Units.formatCompactWeight], as the rest of History shows weights; a Smart Bar move
     * ([isBarMove] by exercise id) as the bar total ([BarWeight]).
     */
    fun section(moves: List<StrengthMoveScore>, unit: String, isBarMove: (String) -> Boolean = { false }): Section {
        val regions = StrengthRegion.entries.mapNotNull { region ->
            moves.filter { it.group?.region == region }.mapNotNull { moveLine(it, unit, isBarMove(it.exerciseId)) }
                .takeIf { it.isNotEmpty() }
                ?.let { RegionMoves(region.label, it) }
        }
        val notScored = moves.mapNotNull { m ->
            m.notScored?.let { reason ->
                val name = nameOf(m)
                val text = reasonText(reason)
                NotScoredLine(name, text, "$name, not scored: $text")
            }
        }
        return Section(regions, notScored)
    }

    /**
     * The line for a scored move; null for a not-scored one. A scored move always has points and strength
     * (the engine's contract); one without them is left out rather than shown with made-up numbers.
     */
    private fun moveLine(m: StrengthMoveScore, unit: String, bar: Boolean): MoveLine? {
        if (m.notScored != null) return null
        val points = m.points ?: return null
        val strengthLb = m.strengthLb ?: return null
        val name = nameOf(m)
        val strength = "${BarWeight.compact(strengthLb, unit, bar)} ${BarWeight.unitWord(unit, bar)}"
        val workouts = workoutsText(m.workouts)
        return MoveLine(
            name = name,
            points = StrengthTabModel.number(points),
            detail = "Est. 1RM $strength · $workouts",
            description = "$name, ${pointsText(points)}, estimated 1RM $strength, $workouts"
        )
    }

    fun reasonText(reason: NotScoredReason): String = when (reason) {
        NotScoredReason.BODYWEIGHT -> "Bodyweight move"
        NotScoredReason.OFF_TONAL -> "Done off the Tonal"
        NotScoredReason.TIMED -> "Timed move"
        NotScoredReason.OTHER_GROUP -> "Custom move without a standard muscle group"
        NotScoredReason.NO_WEIGHT -> "No weighted sets yet"
        NotScoredReason.UNKNOWN_EXERCISE -> "Exercise no longer in the library"
    }

    /** "Upper body, Lower body and Core". */
    private fun regionList(): String {
        val labels = StrengthRegion.entries.map { it.label }
        return labels.dropLast(1).joinToString(", ") + " and " + labels.last()
    }

    /** "1 workout", "4 workouts". */
    fun workoutsText(count: Int): String = if (count == 1) "1 workout" else "${StrengthTabModel.number(count)} workouts"

    /** "1 point", "512 points". */
    fun pointsText(points: Int): String = if (points == 1) "1 point" else "${StrengthTabModel.number(points)} points"

    private fun nameOf(m: StrengthMoveScore): String = m.name?.takeIf { it.isNotBlank() } ?: UNKNOWN_NAME
}
