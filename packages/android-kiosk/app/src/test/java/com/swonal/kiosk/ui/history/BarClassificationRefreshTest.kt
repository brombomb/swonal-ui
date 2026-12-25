package com.swonal.kiosk.ui.history

import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Exercise
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * A move another client makes a Smart Bar move, or no longer one, reads its stored weights differently (bar totals or
 * per arm): History draws the page shown again, and the Strength tab doesn't keep its old rendering (CodeRabbit #380).
 * Unit tests can't show History, so the wiring is checked in its source; [BarWeight.barMoveIds] itself is tested here.
 */
class BarClassificationRefreshTest {

    private fun source(path: String) =
        File("src/main/java/com/swonal/kiosk/ui/history/$path").readText().replace("\r\n", "\n")

    @Test
    fun `barMoveIds lists the bar moves alone`() {
        val bar = Exercise(id = "dl", name = "Deadlift", muscleGroup = "Legs", accessory = "BAR", unilateral = false)
        val handles = Exercise(id = "bp", name = "Bench Press", muscleGroup = "Chest", accessory = "HANDLES", unilateral = false)
        val oneArm = Exercise(id = "row", name = "Row", muscleGroup = "Back", accessory = "BAR", unilateral = true)
        assertEquals(setOf("dl"), BarWeight.barMoveIds(listOf(bar, handles, oneArm)))
        // The same move changed to handles: the set changes, so the page is drawn again.
        assertEquals(emptySet<String>(), BarWeight.barMoveIds(listOf(bar.copy(accessory = "HANDLES"), handles)))
    }

    @Test
    fun `History draws the page shown again when the bar moves change`() {
        val history = source("HistoryScreen.kt")
        assertTrue(".map { BarWeight.barMoveIds(it) }" in history)
        assertTrue(".collect { ids -> if (renderedBarMoves != null && ids != renderedBarMoves) refreshPage() }" in history)
        // Recorded with each page drawn (each page reads the moves as it is made).
        assertTrue("renderedBarMoves = BarWeight.barMoveIds(it.exercises)" in history)
    }

    @Test
    fun `the Strength tab's rendered state includes the bar moves`() {
        val strength = source("StrengthTab.kt")
        assertTrue("StrengthShown(report, key.unit, card, BarWeight.barMoveIds(key.exercises))" in strength)
        assertEquals(2, Regex("""StrengthShown\(report, key\.unit, card, BarWeight\.barMoveIds\(key\.exercises\)\)""").findAll(strength).count())
    }
}
