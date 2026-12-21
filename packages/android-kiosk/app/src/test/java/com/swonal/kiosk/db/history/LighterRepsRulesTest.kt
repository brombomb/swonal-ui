package com.swonal.kiosk.db.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LighterRepsRulesTest {

    @Test
    fun `a set's rep total adds its lighter reps, none when not measured, never negative, within the 500-rep cap`() {
        assertEquals(20, HistoryRules.totalReps(8, 12))
        assertEquals(8, HistoryRules.totalReps(8, 0))
        assertEquals(8, HistoryRules.totalReps(8, null))
        assertEquals(6, HistoryRules.totalReps(0, 6))
        // A corrupt negative value never takes reps away.
        assertEquals(8, HistoryRules.totalReps(8, -3))
        // Only the lighter reps the 500-rep cap leaves after the full reps count.
        assertEquals(500, HistoryRules.totalReps(495, 12))
        assertEquals(500, HistoryRules.totalReps(500, 3))
        assertEquals(510, HistoryRules.totalReps(510, 3))
    }

    @Test
    fun `lighter reps are named by the set's assist, or lighter when its mode has none`() {
        assertEquals("12 Burnout", HistoryRules.lighterRepsLabel(12, "chains+burnout"))
        assertEquals("3 Spotter", HistoryRules.lighterRepsLabel(3, "SPOTTER"))
        assertEquals("4 Spotter", HistoryRules.lighterRepsLabel(4, " smart_flex+spotter "))
        assertEquals("1 Burnout", HistoryRules.lighterRepsLabel(1, "burnout"))
        assertEquals("5 lighter", HistoryRules.lighterRepsLabel(5, "chains"))
        assertEquals("5 lighter", HistoryRules.lighterRepsLabel(5, "standard"))
    }

    @Test
    fun `no label without lighter reps`() {
        assertNull(HistoryRules.lighterRepsLabel(0, "chains+burnout"))
        assertNull(HistoryRules.lighterRepsLabel(-1, "burnout"))
    }
}
