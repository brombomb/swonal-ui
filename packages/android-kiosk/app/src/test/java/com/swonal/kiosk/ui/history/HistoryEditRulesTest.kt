package com.swonal.kiosk.ui.history

import com.swonal.kiosk.db.history.HistoryEditStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HistoryEditRulesTest {

    @Test
    fun `controls show only for a past workout on an unlocked kiosk`() {
        assertTrue(HistoryEditRules.canEdit("w1", activeSessionId = null, authRequired = false))
        assertTrue(HistoryEditRules.canEdit("w1", activeSessionId = "w2", authRequired = false))
        assertFalse(HistoryEditRules.canEdit("w1", activeSessionId = "w1", authRequired = false))
        assertFalse(HistoryEditRules.canEdit("w1", activeSessionId = null, authRequired = true))
    }

    @Test
    fun `only changed values are saved`() {
        assertNull(HistoryEditRules.change(100.0, 100.0, 5, 5, "LB"))
        assertEquals(110.0 to null, HistoryEditRules.change(100.0, 110.0, 5, 5, "LB"))
        assertEquals(null to 6, HistoryEditRules.change(100.0, 100.0, 5, 6, "LB"))
        assertEquals(102.5 to 8, HistoryEditRules.change(100.0, 102.5, 5, 8, "LB"))
    }

    @Test
    fun `an unchanged kg weight is never rewritten through the unit round trip`() {
        // 101 lb shows as 45.8 kg; 45.8 kg back is 101.0 lb only by luck, so it must not be sent.
        val shown = HistoryEditRules.toDisplay(101.0, "KG")
        assertEquals(45.8, shown)
        assertEquals(null to 6, HistoryEditRules.change(101.0, shown, 5, 6, "KG"))
        // A changed kg weight goes back in lb.
        val (lb, reps) = HistoryEditRules.change(101.0, 50.0, 5, 5, "KG")!!
        assertEquals(110.2, lb)
        assertNull(reps)
    }

    @Test
    fun `steps stay within 0–200 lb and 1–500 reps`() {
        assertEquals(1.0 to 5.0, HistoryEditRules.weightSteps("LB"))
        assertEquals(0.5 to 2.5, HistoryEditRules.weightSteps("KG"))
        assertEquals(0.0, HistoryEditRules.stepWeight(3.0, -5.0, "LB"))
        assertEquals(200.0, HistoryEditRules.stepWeight(198.0, 5.0, "LB"))
        assertEquals(90.7, HistoryEditRules.stepWeight(90.0, 2.5, "KG"))
        assertTrue(HistoryEditRules.toLb(90.7, "KG") <= 200.0)
        assertEquals(1, HistoryEditRules.stepReps(3, -5))
        assertEquals(500, HistoryEditRules.stepReps(498, 5))
        assertEquals(12, HistoryEditRules.stepReps(7, 5))
    }

    @Test
    fun `weights read without a trailing zero`() {
        assertEquals("100", HistoryEditRules.formatWeight(100.0))
        assertEquals("102.5", HistoryEditRules.formatWeight(102.5))
        assertEquals("0.5", HistoryEditRules.formatWeight(0.5))
    }

    @Test
    fun `a deleted workout's page closes, a refused delete keeps it`() {
        assertTrue(HistoryEditRules.closesWorkout(HistoryEditKind.DELETE_WORKOUT, HistoryEditStatus.DONE))
        assertTrue(HistoryEditRules.closesWorkout(HistoryEditKind.DELETE_WORKOUT, HistoryEditStatus.NOT_FOUND))
        assertFalse(HistoryEditRules.closesWorkout(HistoryEditKind.DELETE_WORKOUT, HistoryEditStatus.IN_PROGRESS))
        assertFalse(HistoryEditRules.closesWorkout(HistoryEditKind.DELETE_SET, HistoryEditStatus.DONE))
    }

    @Test
    fun `messages for each outcome`() {
        assertNull(HistoryEditRules.refusalMessage(HistoryEditStatus.DONE, undo = false))
        assertEquals("Set deleted", HistoryEditRules.doneMessage(HistoryEditKind.DELETE_SET))
        assertTrue(HistoryEditRules.refusalMessage(HistoryEditStatus.IN_PROGRESS, undo = false)!!.contains("in progress"))
        assertTrue(HistoryEditRules.refusalMessage(HistoryEditStatus.NOT_FOUND, undo = true)!!.startsWith("Can't undo"))
        assertEquals("Those values can't be saved.", HistoryEditRules.refusalMessage(HistoryEditStatus.INVALID, undo = false))
    }
}
