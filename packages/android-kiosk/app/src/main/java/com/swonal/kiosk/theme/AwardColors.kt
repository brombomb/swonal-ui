package com.swonal.kiosk.theme

import com.swonal.kiosk.model.ColorMath

/**
 * The celebration gold (PR sparkle and awards) and the ladder badges' bronze and silver, defined once
 * with their dark and light variants. [GOLD] is a fill (confetti, sparkle, the medal) and looks the
 * same on both themes; [goldInk] and [metalInk] are for text and strokes on a card and go through
 * [ColorMath.mixAccentInkLight] on light, like the palette's accent ink (AGENTS.md §4).
 */
object AwardColors {
    const val GOLD: Int = 0xFFFFC94D.toInt()

    /** A ladder badge's ring below its middle tier. */
    const val BRONZE: Int = 0xFFD08A4E.toInt()

    /** A ladder badge's ring from its middle tier up to (not including) its top tier. */
    const val SILVER: Int = 0xFFC0C7D1.toInt()

    /** The medal's shine: white at about 60%. */
    const val SHINE: Int = 0x96FFFFFF.toInt()

    /** Gold for text and strokes: plain gold on dark, darkened for contrast on light. */
    fun goldInk(isDark: Boolean): Int = metalInk(GOLD, isDark)

    /**
     * [metal] ([BRONZE], [SILVER] or [GOLD]) for a ring or text on a card: plain on dark, darkened for
     * contrast on light, as [goldInk].
     */
    fun metalInk(metal: Int, isDark: Boolean): Int = if (isDark) metal else ColorMath.mixAccentInkLight(metal)
}
