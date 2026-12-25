package com.swonal.kiosk.model

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The one-time Smart Bar note: once per lifter with bar sets, on a bar move, never again after OK. */
class BarTotalNoticeTest {

    private val deadlift = Exercise(id = "dl", name = "Deadlift", muscleGroup = "Legs", accessory = "BAR")
    private val bench = Exercise(id = "bp", name = "Bench Press", muscleGroup = "Chest", accessory = "HANDLES")
    private val splitSquat = Exercise(id = "ss", name = "Split Squat", muscleGroup = "Legs", accessory = "BAR", unilateral = true)
    private val exercises = listOf(deadlift, bench, splitSquat)

    private val seen = mutableSetOf<String>()
    private val logged = mapOf(
        "alex" to setOf("dl", "bp"), // lifted a bar move before
        "blake" to setOf("bp", "ss") // handles and a one-side bar move only
    )
    private val notice = BarTotalNotice(
        isSeen = { it in seen },
        markSeen = { seen += it },
        loggedExerciseIds = { logged[it].orEmpty() }
    )

    private fun ask(user: String?, ex: Exercise?, locked: Boolean = false) =
        runBlocking { notice.lifterToNotify(user, ex, exercises, locked) }

    @Test
    fun `shown to a lifter with bar history on a bar move, once`() {
        assertEquals("alex", ask("alex", deadlift))
        // Not dismissed yet: still offered next time (it was hidden, not seen).
        assertEquals("alex", ask("alex", deadlift))
        notice.dismiss("alex")
        assertNull(ask("alex", deadlift))
        assertTrue("alex" in seen)
    }

    @Test
    fun `not shown to a lifter with no bar history`() {
        assertNull(ask("blake", deadlift))
        assertNull(ask("casey", deadlift)) // no sets at all
    }

    @Test
    fun `never on a move that isn't a bar move`() {
        assertNull(ask("alex", bench))
        assertNull(ask("alex", splitSquat))
        assertNull(ask("alex", null))
    }

    @Test
    fun `not while locked, nor with no lifter`() {
        assertNull(ask("alex", deadlift, locked = true))
        assertNull(ask(null, deadlift))
    }

    @Test
    fun `dismissing is per lifter`() {
        val withBar = BarTotalNotice({ it in seen }, { seen += it }, { setOf("dl") })
        withBar.dismiss("alex")
        assertNull(runBlocking { withBar.lifterToNotify("alex", deadlift, exercises, false) })
        assertEquals("taylor", runBlocking { withBar.lifterToNotify("taylor", deadlift, exercises, false) })
    }

    @Test
    fun `the note speaks the lifter's unit`() {
        assertTrue(BarTotalNotice.text("LB").contains("(40 → 80 lb total)"))
        assertTrue(BarTotalNotice.text("KG").contains("(20 → 40 kg total)"))
        assertTrue(BarTotalNotice.text("LB").startsWith("Bar moves now show the total on the bar, like stock Tonal."))
    }

    @Test
    fun `a note that is up follows a unit switch`() {
        // MainActivity can't run in unit tests: pin that the BarNoticeKey (which carries the unit) re-renders the
        // text of a note already up for the lifter, rather than returning early (safety review F8).
        val main = java.io.File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(main.contains("BarNoticeKey(ui.activeUser?.id, ui.activeExercise?.id, ui.activeBarMove, ui.authRequired, ui.activeUnit)"))
        assertTrue(
            Regex("""if \(card\.lifter == key\.userId\) \{\s*card\.updateText\(BarTotalNotice\.text\(key\.unit\)\)\s*return@collectLatest""")
                .containsMatchIn(main)
        )
        assertTrue(!main.contains("|| card.lifter == key.userId) return@collectLatest"))
        val card = java.io.File("src/main/java/com/swonal/kiosk/ui/BarTotalNoticeCard.kt").readText()
        assertTrue(card.contains("fun updateText(text: String)"))
    }
}
