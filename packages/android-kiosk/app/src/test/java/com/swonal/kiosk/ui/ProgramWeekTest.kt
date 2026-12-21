package com.swonal.kiosk.ui

import com.swonal.kiosk.db.ProgramRun
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.calendarDays
import com.swonal.kiosk.db.localDay
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ProgramWeekTest {
    private val now = 1_798_000_000_000L
    private val start = localDay(now)
    private val plan = TrainingProgram("user", "Plan", List(12) { listOf("a", "b") }, createdAtMs = now)

    @Test
    fun fourTabsFollowSelectionAndClampAtBothEnds() {
        val calendar = ProgramWeek(plan, plan.calendarDays(start))
        assertEquals(0..3, calendar.tabs(0))
        assertEquals(4..7, calendar.tabs(5))
        assertEquals(8..11, calendar.tabs(11))
        assertEquals(start + 35, calendar.select(5))
    }

    @Test
    fun nextWorkoutTakesPriorityOverCompletedWorkoutOnSamePage() {
        val calendar = ProgramWeek(plan.copy(completed = 1), plan.calendarDays(start))
        assertEquals(start + 3, calendar.initial)
        assertEquals(calendar.initial, calendar.select(0))
    }

    @Test
    fun delayedSessionsAndExtrasRemainReachable() {
        val run = ProgramRun("root", now, extras = mapOf(0 to start + 30), extraTemplates = mapOf(0 to "extra"))
        val short = plan.copy(weeks = plan.weeks.take(1), run = run)
        val calendar = ProgramWeek(short, short.calendarDays(start + 10))
        assertEquals(5, calendar.count)
        assertEquals(1, calendar.page(calendar.initial))
        assertEquals(start + 14, calendar.select(2))
        assertEquals(start + 30, calendar.select(4))
        assertEquals(listOf(0), calendar.extras[start + 30])
    }

    @Test
    fun tilesKeepShortFocusNames() {
        assertEquals("Legs", programDayLabel("Legs & Core"))
        assertEquals("Upper Body", programDayLabel("Upper Body Sculpt & Eccentric"))
        assertEquals("Shoulders", programDayLabel("Shoulders"))
    }

    @Test
    fun emptyBuilderWeekHasSevenRestDays() {
        val draft = plan.copy(weeks = listOf(emptyList()))
        val calendar = ProgramWeek(draft, draft.calendarDays(start))
        assertEquals(0..0, calendar.tabs(0))
        assertEquals(start, calendar.initial)
        assertEquals(0, calendar.slots.size)
    }
}
