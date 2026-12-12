package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardIcons
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.EarnedAward

/** The ring metal of an earned ladder's badge, by the highest tier reached ([AwardBadges.metalOf]). */
internal enum class AwardMetal { BRONZE, SILVER, GOLD }

/**
 * How an award's round icon badge looks ([awardIconBadge]): its [icon] ([AwardIcons.of]); [earned]
 * (accent-tinted, the icon at full opacity) or not yet (a neutral circle, the icon dimmed to
 * [AwardBadges.LOCKED_ICON_ALPHA]); and, for an earned ladder, the [metal] of its ring (null for a
 * badge, which takes the accent ring, and while not earned).
 */
internal data class AwardBadge(val id: AwardId, val icon: String, val earned: Boolean, val metal: AwardMetal?)

/**
 * Pure logic for the award icon badges, unit-tested without Android views: what each one shows, from
 * the earned awards the screen already has (no read of its own).
 */
internal object AwardBadges {

    /** The icon's alpha while the award isn't earned yet. */
    const val LOCKED_ICON_ALPHA = 0.35f

    /** Each earned award's highest tier ([EarnedAward.tier]: a ladder's tier or repeat, a badge's instance count). */
    fun highestTiers(earned: List<EarnedAward>): Map<AwardId, Int> {
        val top = HashMap<AwardId, Int>()
        for (award in earned) {
            val shown = top[award.id]
            if (shown == null || award.tier > shown) top[award.id] = award.tier
        }
        return top
    }

    /** [id]'s badge given the [highestTier] it has reached (null: not earned yet). */
    fun of(id: AwardId, highestTier: Int?): AwardBadge {
        val ladder = AwardCatalog.LADDERS.firstOrNull { it.id == id }
        val metal = if (ladder != null && highestTier != null) metalOf(ladder.tierCount, highestTier) else null
        return AwardBadge(id, AwardIcons.of(id), highestTier != null, metal)
    }

    /** [id]'s badge from the lifter's [highest] tiers ([highestTiers]). */
    fun of(id: AwardId, highest: Map<AwardId, Int>): AwardBadge = of(id, highest[id])

    /**
     * The ring metal of a ladder with [tierCount] listed tiers at [tier]: gold at the top tier and on its
     * endless repeats, silver from the [middleTier] up, bronze below it.
     */
    fun metalOf(tierCount: Int, tier: Int): AwardMetal = when {
        tier >= tierCount -> AwardMetal.GOLD
        tier >= middleTier(tierCount) -> AwardMetal.SILVER
        else -> AwardMetal.BRONZE
    }

    /**
     * The first tier past the lower half of a ladder's [tierCount] listed tiers: 4 of 6, 3 of 4, 2 of 3.
     * The lower half is bronze.
     */
    fun middleTier(tierCount: Int): Int = tierCount / 2 + 1
}
