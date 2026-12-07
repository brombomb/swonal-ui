package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.history.HistoryCalendar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.Locale

/** The Lifetime tab's award line: its text, and no line for a failed read. */
class LifetimeAwardsLineTest {

    private fun state(score: Int, longest: Int) = AwardState(
        earned = emptyList(), progress = emptyList(), score = score,
        streak = HistoryCalendar.Streak(current = 0, longest = longest),
        thisWeekHasWorkout = false, strongWeekDaysThisWeek = 0, fullBodyGroupsThisWeek = emptySet(),
        modesUsed = emptySet(), partnerWorkouts = 0
    )

    @Test
    fun `a failed read gives no line`() {
        assertNull(lifetimeAwardsText(null))
    }

    @Test
    fun `score and longest streak, grouped, plural weeks`() {
        val t = lifetimeAwardsText(state(score = 12_345, longest = 12))!!
        assertEquals("Award score", t.label)
        assertEquals("12,345 · longest streak 12 weeks", t.value)
        assertEquals("Award score 12,345 · longest streak 12 weeks", t.full)
        assertEquals("Award score 12,345, longest streak 12 weeks", t.spoken)
    }

    @Test
    fun `one week is singular`() {
        assertEquals("25 · longest streak 1 week", lifetimeAwardsText(state(score = 25, longest = 1))!!.value)
    }

    @Test
    fun `nothing counted yet gives no line`() {
        assertNull(lifetimeAwardsText(state(score = 0, longest = 0)))
    }

    @Test
    fun `a streak without points still shows, and points without a streak read zero plural weeks`() {
        assertEquals("0 · longest streak 2 weeks", lifetimeAwardsText(state(score = 0, longest = 2))!!.value)
        assertEquals("10 · longest streak 0 weeks", lifetimeAwardsText(state(score = 10, longest = 0))!!.value)
    }

    @Test
    fun `a long streak is grouped too`() {
        assertEquals("1,000 · longest streak 1,040 weeks", lifetimeAwardsText(state(score = 1_000, longest = 1_040))!!.value)
    }

    @Test
    fun `numbers use ASCII digits and grouping whatever the device locale`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ar", "EG"))
            assertEquals("1,250 · longest streak 52 weeks", lifetimeAwardsText(state(score = 1_250, longest = 52))!!.value)
        } finally {
            Locale.setDefault(saved)
        }
    }
}
