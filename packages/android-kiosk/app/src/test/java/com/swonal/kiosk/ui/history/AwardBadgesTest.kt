package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardIcons
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.EarnedAward
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AwardBadgesTest {

    private fun ladder(id: AwardId) = AwardCatalog.LADDERS.single { it.id == id }

    private fun tier(id: AwardId, number: Int, sessionId: String = "s", startMs: Long = 0L): EarnedAward {
        val l = ladder(id)
        return EarnedAward(id, number, l.thresholdOf(number)!!, l.pointsOf(number)!!, sessionId, startMs, weekKey = null)
    }

    private fun badge(id: AwardId, instance: Int) = EarnedAward(id, instance, null, AwardCatalog.badgePoints(id), "s", 0L, null)

    @Test
    fun `a locked icon is dimmed to about 35 percent`() {
        assertEquals(0.35f, AwardBadges.LOCKED_ICON_ALPHA)
    }

    @Test
    fun `the middle tier is the first past the lower half`() {
        assertEquals(2, AwardBadges.middleTier(3))
        assertEquals(3, AwardBadges.middleTier(4))
        assertEquals(4, AwardBadges.middleTier(6))
    }

    @Test
    fun `ladder rings - bronze below the middle tier, silver from it, gold at the top and on repeats`() {
        // Total weight and Workouts: 6 tiers.
        assertEquals(
            listOf(AwardMetal.BRONZE, AwardMetal.BRONZE, AwardMetal.BRONZE, AwardMetal.SILVER, AwardMetal.SILVER, AwardMetal.GOLD, AwardMetal.GOLD),
            (1..7).map { AwardBadges.metalOf(6, it) }
        )
        // Weekly streak, PRs set, Exercises tried, Reps: 4 tiers.
        assertEquals(
            listOf(AwardMetal.BRONZE, AwardMetal.BRONZE, AwardMetal.SILVER, AwardMetal.GOLD, AwardMetal.GOLD),
            (1..5).map { AwardBadges.metalOf(4, it) }
        )
        // Heavy hitter: 3 tiers.
        assertEquals(listOf(AwardMetal.BRONZE, AwardMetal.SILVER, AwardMetal.GOLD), (1..3).map { AwardBadges.metalOf(3, it) })
    }

    @Test
    fun `every ladder reaches each metal`() {
        for (l in AwardCatalog.LADDERS) {
            val metals = (1..l.tierCount).map { AwardBadges.metalOf(l.tierCount, it) }.toSet()
            assertEquals(AwardMetal.entries.toSet(), metals, "${l.id}")
        }
    }

    @Test
    fun `a badge is the award's icon, earned with its tier's metal or locked without one`() {
        val locked = AwardBadges.of(AwardId.REPS, null as Int?)
        assertEquals(AwardBadge(AwardId.REPS, AwardIcons.of(AwardId.REPS), earned = false, metal = null), locked)
        val reps = ladder(AwardId.REPS)
        assertEquals(AwardMetal.GOLD, AwardBadges.of(AwardId.REPS, reps.tierCount + 3).metal)
        assertTrue(AwardBadges.of(AwardId.REPS, 1).earned)
        // A badge takes the accent ring: no metal, earned or not.
        assertEquals(AwardBadge(AwardId.BIG_DAY, AwardIcons.of(AwardId.BIG_DAY), earned = true, metal = null), AwardBadges.of(AwardId.BIG_DAY, 12))
        assertFalse(AwardBadges.of(AwardId.BIG_DAY, null as Int?).earned)
    }

    @Test
    fun `highest tiers come from every earning, in any order`() {
        val earned = listOf(
            tier(AwardId.WORKOUTS, 1), badge(AwardId.BIG_DAY, 1), tier(AwardId.WORKOUTS, 3),
            badge(AwardId.BIG_DAY, 2), tier(AwardId.WORKOUTS, 2)
        )
        val highest = AwardBadges.highestTiers(earned)
        assertEquals(mapOf(AwardId.WORKOUTS to 3, AwardId.BIG_DAY to 2), highest)
        assertEquals(AwardMetal.BRONZE, AwardBadges.of(AwardId.WORKOUTS, highest).metal)
        assertNull(AwardBadges.of(AwardId.REPS, highest).metal)
        assertFalse(AwardBadges.of(AwardId.REPS, highest).earned)
        assertTrue(AwardBadges.highestTiers(emptyList()).isEmpty())
    }

    @Test
    fun `the collection's rows and tiles carry their badges`() {
        val earned = listOf(tier(AwardId.HEAVY_HITTER, 1), tier(AwardId.HEAVY_HITTER, 2), badge(AwardId.STRONG_WEEK, 1))
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val ladders = AwardsCollectionModel.ladders(earned, emptyList(), "LB", utc)
        assertEquals(AwardCatalog.LADDERS.map { it.id }, ladders.map { it.badge.id })
        assertEquals(AwardMetal.SILVER, ladders.single { it.id == AwardId.HEAVY_HITTER }.badge.metal)
        assertFalse(ladders.single { it.id == AwardId.TOTAL_WEIGHT }.badge.earned)
        val tiles = AwardsCollectionModel.badges(earned, emptyList(), "LB", utc)
        assertEquals(AwardsCollectionModel.BADGES, tiles.map { it.badge.id })
        assertTrue(tiles.single { it.id == AwardId.STRONG_WEEK }.badge.earned)
        assertFalse(tiles.single { it.id == AwardId.COMEBACK }.badge.earned)
    }

    @Test
    fun `no spoken text contains an icon`() {
        val icons = AwardId.entries.map { AwardIcons.of(it) }
        val earned = listOf(tier(AwardId.WORKOUTS, 1), badge(AwardId.BIG_DAY, 1))
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val spoken = AwardsCollectionModel.ladders(earned, emptyList(), "LB", utc).map { it.description } +
            AwardsCollectionModel.badges(earned, emptyList(), "LB", utc).map { it.description } +
            AwardsTabModel.trophyCase(earned, "LB").map { it.description }
        for (s in spoken) assertFalse(icons.any { s.contains(it) }, "an icon is read out: $s")
    }
}
