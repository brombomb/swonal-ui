package com.swonal.kiosk.achievements

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The Tonal runs Android 6 (API 23): an emoji added after Unicode 8 draws as an empty box there, and one
 * whose default presentation is text can draw as a monochrome glyph. Every award icon must be a single
 * code point from Unicode 6.0 with default emoji presentation (Emoji_Presentation=Yes), with no variation
 * selector. The allowed set is hard-coded and checked by hand against the Unicode data; a new icon must be
 * added here after the same check.
 */
class AwardIconsTest {

    /** Vetted code points: Unicode 6.0, Emoji_Presentation=Yes. */
    private val allowed: Map<Int, String> = mapOf(
        0x1F5FB to "mount fuji",
        0x1F4C5 to "calendar",
        0x1F525 to "fire",
        0x1F3C6 to "trophy",
        0x1F30E to "earth globe americas",
        0x1F501 to "repeat button",
        0x1F528 to "hammer",
        0x1F31F to "glowing star",
        0x1F680 to "rocket",
        0x1F465 to "busts in silhouette",
        0x1F3AF to "direct hit",
        0x1F305 to "sunrise",
        0x1F4AA to "flexed biceps",
        0x1F52D to "telescope",
        0x1F4C8 to "chart increasing",
        0x1F199 to "UP! button",
        0x1F382 to "birthday cake"
    )

    private fun codePoints(s: String): List<Int> = s.codePoints().toArray().toList()

    @Test
    fun `every award has one icon, a single code point from the allowed set`() {
        for (id in AwardId.entries) {
            val icon = AwardIcons.of(id)
            val points = codePoints(icon)
            assertEquals(1, points.size, "$id's icon must be one code point: ${points.map { Integer.toHexString(it) }}")
            assertTrue(points.single() in allowed, "$id's icon U+${Integer.toHexString(points.single()).uppercase()} isn't vetted for Android 6")
        }
    }

    @Test
    fun `no icon carries a variation selector or a joiner`() {
        for (id in AwardId.entries) {
            val icon = AwardIcons.of(id)
            assertFalse(icon.contains('️') || icon.contains('︎'), "$id's icon has a variation selector")
            assertFalse(icon.contains('‍'), "$id's icon has a zero-width joiner")
        }
    }

    @Test
    fun `every award has its own icon`() {
        val icons = AwardId.entries.map { AwardIcons.of(it) }
        assertEquals(icons.size, icons.toSet().size, "two awards share an icon: $icons")
    }

    @Test
    fun `the owner's picks`() {
        val picks = mapOf(
            AwardId.TOTAL_WEIGHT to "🗻", AwardId.WORKOUTS to "📅", AwardId.WEEKLY_STREAK to "🔥",
            AwardId.PRS_SET to "🏆", AwardId.EXERCISES_TRIED to "🌎", AwardId.REPS to "🔁",
            AwardId.HEAVY_HITTER to "🔨", AwardId.PR_HAUL to "🌟", AwardId.BIG_DAY to "🚀",
            AwardId.WORK_IN to "👥", AwardId.FULL_BODY_WEEK to "🎯", AwardId.COMEBACK to "🌅",
            AwardId.STRONG_WEEK to "💪", AwardId.MODE_EXPLORER to "🔭", AwardId.NEW_HIGH to "📈",
            AwardId.LEVEL_UP to "🆙", AwardId.ANNIVERSARY to "🎂"
        )
        assertEquals(AwardId.entries.toSet(), picks.keys)
        for ((id, icon) in picks) assertEquals(icon, AwardIcons.of(id), "$id")
    }

    @Test
    fun `emoji that fail on Android 6 are not in the allowed set`() {
        val rejected = mapOf(
            0x1F947 to "1st place medal (Unicode 9)",
            0x1F948 to "2nd place medal (Unicode 9)",
            0x1F949 to "3rd place medal (Unicode 9)",
            0x1F91D to "handshake (Unicode 9)",
            0x1F9ED to "compass (Unicode 11)",
            0x2696 to "balance scale (text presentation)",
            0x1F3CB to "weight lifter (Unicode 7, text presentation)",
            0x1F5FA to "world map (Unicode 7, text presentation)"
        )
        for ((cp, name) in rejected) assertFalse(cp in allowed, "$name must not be allowed")
    }
}
