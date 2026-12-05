package com.swonal.kiosk.db.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.TimeZone

class HistoryRulesTest {

    private val min = 60_000L

    @Test
    fun `finished within 30 minutes of the last set ends at the finish`() {
        assertEquals(WorkoutTimes(50 * min, 50 * min, false), HistoryRules.workoutTimes(0, 50 * min, 40 * min))
        // Exactly 30 minutes still counts as finished.
        assertEquals(WorkoutTimes(70 * min, 70 * min, false), HistoryRules.workoutTimes(0, 70 * min, 40 * min))
    }

    @Test
    fun `left open or never finished ends at the last set and is approximate`() {
        assertEquals(WorkoutTimes(40 * min, 40 * min, true), HistoryRules.workoutTimes(0, 71 * min, 40 * min))
        assertEquals(WorkoutTimes(40 * min, 40 * min, true), HistoryRules.workoutTimes(0, null, 40 * min))
    }

    @Test
    fun `a finish stamped before the last set or start never shortens the workout below zero`() {
        assertEquals(WorkoutTimes(40 * min, 40 * min, false), HistoryRules.workoutTimes(0, 30 * min, 40 * min))
        assertEquals(WorkoutTimes(10 * min, 0, true), HistoryRules.workoutTimes(10 * min, null, 5 * min))
    }

    @Test
    fun `catalog muscle groups map to display groups`() {
        assertEquals("Legs (squat)", HistoryRules.displayMuscleGroup("Legs"))
        assertEquals("Legs (hinge)", HistoryRules.displayMuscleGroup("Legs / Posterior"))
        assertEquals("Chest", HistoryRules.displayMuscleGroup(" chest "))
        listOf("Back", "Shoulders", "Arms", "Core").forEach { assertEquals(it, HistoryRules.displayMuscleGroup(it)) }
        assertEquals("Other", HistoryRules.displayMuscleGroup("Full Body"))
        assertEquals("Other", HistoryRules.displayMuscleGroup(null))
    }

    @Test
    fun `set counts merge into display groups in display order`() {
        val merged = HistoryRules.setsPerDisplayGroup(mapOf("Full Body" to 2, "Legs" to 3, "Chest" to 4, null to 1, "Core" to 0))
        assertEquals(listOf("Chest" to 4, "Legs (squat)" to 3, "Other" to 3), merged.toList())
    }

    @Test
    fun `days group by local start day, so a late workout stays on the day it started`() {
        val tokyo = TimeZone.getTimeZone("Asia/Tokyo")
        // 2026-12-04 14:30 UTC = 23:30 Dec 4 in Tokyo; 15:30 UTC = 00:30 Dec 5.
        val lateDec4 = 1_796_394_600_000L
        fun w(start: Long, sets: Int) = WorkoutSummary("s$start", null, start, start + 60 * min, 60 * min, false, sets, sets * 5, sets * 100.0, 1)
        val days = HistoryRules.totalsByDay(listOf(w(lateDec4 + 60 * min, 1), w(lateDec4, 2), w(lateDec4 - 10 * 60 * min, 3)), tokyo)
        assertEquals(listOf(20261204, 20261205), days.map { it.dayKey })
        assertEquals(HistoryTotals(2, 5, 25, 500.0, 120 * min), days[0].totals)
        assertEquals(HistoryTotals(1, 1, 5, 100.0, 60 * min), days[1].totals)
    }
}
