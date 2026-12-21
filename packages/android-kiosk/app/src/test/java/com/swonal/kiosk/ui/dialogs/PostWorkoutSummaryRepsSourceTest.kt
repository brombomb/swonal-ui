package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show the dialog, so this guards the source: the summary's SETS & REPS total counts
 * each own set's lighter reps through HistoryRules.totalReps (tested in LighterRepsRulesTest).
 */
class PostWorkoutSummaryRepsSourceTest {

    private val dialog = File("src/main/java/com/swonal/kiosk/ui/dialogs/PostWorkoutSummaryDialog.kt").readText().replace("\r\n", "\n")

    @Test
    fun `the rep total adds lighter reps`() {
        assertEquals(
            1,
            Regex("""val totalReps = ownSets\.sumOf \{ HistoryRules\.totalReps\(it\.repsCompleted, it\.assistedReps\) \}""").findAll(dialog).count(),
            "SETS & REPS must count lighter reps"
        )
    }
}
