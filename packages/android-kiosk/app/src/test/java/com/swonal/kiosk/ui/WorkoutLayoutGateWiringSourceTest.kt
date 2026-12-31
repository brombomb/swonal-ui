package com.swonal.kiosk.ui

import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayout
import com.swonal.kiosk.ui.dialogs.WorkoutScreenRowsSync
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't construct an Activity (no Robolectric; android.jar's stubs throw), so this guards
 * the source instead. The repository tests (ScreenPrefsSyncRepositoryTest) offer the lifter's layout
 * to a WorkoutLayoutGate the way MainActivity does; this pins that MainActivity really does it: the
 * layout it lays out is only ever the gate's applied one, offered from [KioskUiState.workoutLayout]
 * (which every source, local or remote, writes) with the weight counted engaged unless live
 * telemetry confirms it off.
 */
class WorkoutLayoutGateWiringSourceTest {

    private val text = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()

    @Test
    fun `MainActivity offers the state's layout to the gate with the repository's weight-off check`() {
        listOf(
            "syncWorkoutLayout(ui, !telemetry.weightEnabled && app.repository.workoutScreenMayChange())",
            "if (!layoutGate.offer(screen.over(ui.workoutLayout), weightEngaged = !mayChange)) return coachChanged",
            "applyWorkoutLayout(layoutGate.applied)",
            "if (!repo.workoutScreenMayChange()) return",
            "private val shownLayout: WorkoutLayout get() = layoutGate.applied"
        ).forEach { line -> assertTrue(text.contains(line), "MainActivity.kt no longer has: $line") }
        // The layout is applied when the gate let it change and once at startup, and only ever the gate's.
        val calls = Regex("""(?<!fun )applyWorkoutLayout\(([^)]*)\)""").findAll(text).map { it.groupValues[1] }.toList()
        assertEquals(listOf("layoutGate.applied", "layoutGate.applied"), calls)
    }

    @Test
    fun `open Settings rows follow a layout that changed elsewhere`() {
        val shown = LinkedHashMap<WorkoutCard, String>()
        val rows = WorkoutScreenRowsSync("u-alex") { card, label -> shown[card] = label }
        rows.sync(mapOf("u-alex" to WorkoutLayout.DEFAULT.with(WorkoutCard.UP_NEXT, CardMode.COMPACT)))
        assertEquals("Compact", shown[WorkoutCard.UP_NEXT])
        assertEquals("Shown", shown[WorkoutCard.COACH])
        // Reset elsewhere (no entry), and another lifter's layout, leave this lifter at the default.
        rows.sync(mapOf("u-other" to WorkoutLayout.DEFAULT.with(WorkoutCard.COACH, CardMode.HIDDEN)))
        assertEquals("Shown", shown[WorkoutCard.UP_NEXT])
        assertEquals("Shown", shown[WorkoutCard.COACH])
        val dialog = File("src/main/java/com/swonal/kiosk/ui/dialogs/AppSettingsDialog.kt").readText()
        assertTrue(dialog.contains("liveLayoutRows?.sync(st.workoutLayoutByUser)"), "the dialog no longer follows state")
        assertTrue(dialog.contains("repo.resetWorkoutLayout(cardUserId)"), "the Reset row no longer clears everything")
    }
}
