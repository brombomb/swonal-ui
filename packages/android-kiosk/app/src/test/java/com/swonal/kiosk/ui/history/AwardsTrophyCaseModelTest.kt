package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardIcons
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardProgress
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.EarnedAward
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Awards tab's trophy case rows ([AwardsTabModel.trophyCase]) and the Next up rows' badges. */
class AwardsTrophyCaseModelTest {

    private fun ladder(id: AwardId) = AwardCatalog.LADDERS.single { it.id == id }

    private fun tier(id: AwardId, number: Int, sessionId: String, startMs: Long): EarnedAward {
        val l = ladder(id)
        return EarnedAward(id, number, l.thresholdOf(number)!!, l.pointsOf(number)!!, sessionId, startMs, weekKey = null)
    }

    private fun badge(id: AwardId, instance: Int, sessionId: String, startMs: Long) =
        EarnedAward(id, instance, null, AwardCatalog.badgePoints(id), sessionId, startMs, weekKey = null)

    @Test
    fun `nothing earned - no tiles, and the line says the first award is one workout away`() {
        assertTrue(AwardsTabModel.trophyCase(emptyList(), "LB").isEmpty())
        assertEquals("Your first award is one workout away.", AwardsTabModel.TROPHY_CASE_EMPTY)
        // It is true: the Workouts ladder's first tier is one workout.
        assertEquals(1L, ladder(AwardId.WORKOUTS).thresholdOf(1))
    }

    @Test
    fun `tiles are ordered by the latest earning, newest first`() {
        // Engine order: workouts oldest first.
        val earned = listOf(
            tier(AwardId.WORKOUTS, 1, "w1", 1_000),
            badge(AwardId.BIG_DAY, 1, "w1", 1_000),
            tier(AwardId.TOTAL_WEIGHT, 1, "w2", 2_000),
            badge(AwardId.STRONG_WEEK, 1, "w3", 3_000),
            badge(AwardId.BIG_DAY, 2, "w4", 4_000)
        )
        val rows = AwardsTabModel.trophyCase(earned, "LB")
        // Big day was earned again last, so it leads; Workouts (w1 only) is the oldest.
        assertEquals(listOf(AwardId.BIG_DAY, AwardId.STRONG_WEEK, AwardId.TOTAL_WEIGHT, AwardId.WORKOUTS), rows.map { it.id })
    }

    @Test
    fun `awards earned in the same workout keep award order`() {
        val earned = listOf(
            tier(AwardId.WORKOUTS, 1, "w1", 1_000),
            badge(AwardId.STRONG_WEEK, 1, "w2", 2_000),
            tier(AwardId.PRS_SET, 1, "w2", 2_000),
            badge(AwardId.BIG_DAY, 1, "w2", 2_000)
        )
        assertEquals(
            listOf(AwardId.PRS_SET, AwardId.BIG_DAY, AwardId.STRONG_WEEK, AwardId.WORKOUTS),
            AwardsTabModel.trophyCase(earned, "LB").map { it.id }
        )
    }

    @Test
    fun `two workouts starting at the same time order as the engine does, by session id`() {
        val earned = listOf(badge(AwardId.BIG_DAY, 1, "a", 5_000), badge(AwardId.COMEBACK, 1, "b", 5_000))
        assertEquals(listOf(AwardId.COMEBACK, AwardId.BIG_DAY), AwardsTabModel.trophyCase(earned, "LB").map { it.id })
    }

    @Test
    fun `a ladder shows its highest tier reached`() {
        val earned = (1..4).map { tier(AwardId.TOTAL_WEIGHT, it, "w$it", it * 1_000L) }
        val row = AwardsTabModel.trophyCase(earned, "LB").single()
        assertEquals("Total weight", row.name)
        assertEquals("1,000,000 lb", row.detail)
        assertEquals("Total weight, 1,000,000 lb.", row.description)
        assertEquals(AwardBadge(AwardId.TOTAL_WEIGHT, AwardIcons.of(AwardId.TOTAL_WEIGHT), earned = true, metal = AwardMetal.SILVER), row.badge)
    }

    @Test
    fun `a ladder past its top tier shows its latest repeat, in gold`() {
        val l = ladder(AwardId.TOTAL_WEIGHT)
        val earned = (1..l.tierCount + 2).map { tier(AwardId.TOTAL_WEIGHT, it, "w$it", it * 1_000L) }
        val row = AwardsTabModel.trophyCase(earned, "LB").single()
        val top = earned.last()
        assertEquals(AwardText.tierLabel(top, "LB"), row.detail)
        assertEquals("${String.format(java.util.Locale.US, "%,d", l.thresholdOf(l.tierCount + 2))} lb", row.detail)
        assertEquals(AwardMetal.GOLD, row.badge.metal)
    }

    @Test
    fun `a ladder's label follows the lifter's unit`() {
        val row = AwardsTabModel.trophyCase(listOf(tier(AwardId.HEAVY_HITTER, 2, "w", 0L)), "KG").single()
        assertEquals(AwardText.tierLabel(tier(AwardId.HEAVY_HITTER, 2, "w", 0L), "KG"), row.detail)
        assertTrue(row.detail.endsWith(" kg"))
    }

    @Test
    fun `a badge shows how many times it was earned`() {
        val bigDays = (1..12).map { badge(AwardId.BIG_DAY, it, "w$it", it * 1_000L) }
        val row = AwardsTabModel.trophyCase(bigDays, "LB").single()
        assertEquals("Big day", row.name)
        assertEquals("×12", row.detail)
        assertEquals("Big day, earned 12 times.", row.description)
        assertEquals(AwardBadge(AwardId.BIG_DAY, AwardIcons.of(AwardId.BIG_DAY), earned = true, metal = null), row.badge)
        val once = AwardsTabModel.trophyCase(listOf(badge(AwardId.COMEBACK, 1, "w", 0L)), "LB").single()
        assertEquals("×1", once.detail)
        assertEquals("Comeback, earned 1 time.", once.description)
        val many = AwardsTabModel.trophyCase((1..1_200).map { badge(AwardId.STRONG_WEEK, it, "w$it", it.toLong()) }, "LB").single()
        assertEquals("×1,200", many.detail)
        assertEquals("Strong week, earned 1,200 times.", many.description)
    }

    @Test
    fun `one tile per earned award, at most every award`() {
        val earned = AwardId.entries.flatMapIndexed { i, id ->
            if (AwardCatalog.LADDERS.any { it.id == id }) listOf(tier(id, 1, "w$i", i.toLong())) else listOf(badge(id, 1, "w$i", i.toLong()))
        }
        val rows = AwardsTabModel.trophyCase(earned, "LB")
        assertEquals(AwardId.entries.size, rows.size)
        assertEquals(AwardId.entries.reversed(), rows.map { it.id })
        assertTrue(rows.all { it.badge.earned })
    }

    @Test
    fun `next up rows carry their award's badge from the earned list`() {
        val progress = listOf(AwardProgress(AwardId.WORKOUTS, 7.0, 10.0), AwardProgress(AwardId.WORK_IN, 2.0, 10.0))
        val rows = AwardsTabModel.nextUp(progress, listOf(tier(AwardId.WORKOUTS, 1, "w", 0L)), "LB")
        val workouts = rows.single { it.id == AwardId.WORKOUTS }.badge
        assertTrue(workouts.earned)
        assertEquals(AwardMetal.BRONZE, workouts.metal)
        val workIn = rows.single { it.id == AwardId.WORK_IN }.badge
        assertFalse(workIn.earned)
        assertEquals(AwardIcons.of(AwardId.WORK_IN), workIn.icon)
        // The spoken text is unchanged by the badge.
        assertEquals("Workouts: 7 of 10, next award 25 points", rows.single { it.id == AwardId.WORKOUTS }.description)
    }

    @Test
    fun `the grid fits as many columns as tiles of the minimum width allow, at least one`() {
        assertEquals(7, AwardsTabModel.gridColumns(widthPx = 1_150, minTilePx = 150, gapPx = 10))
        assertEquals(6, AwardsTabModel.gridColumns(widthPx = 1_109, minTilePx = 150, gapPx = 10))
        assertEquals(1, AwardsTabModel.gridColumns(widthPx = 100, minTilePx = 150, gapPx = 10))
        assertEquals(1, AwardsTabModel.gridColumns(widthPx = 0, minTilePx = 150, gapPx = 10))
        assertEquals(1, AwardsTabModel.gridColumns(widthPx = 500, minTilePx = 0, gapPx = 10))
    }
}
