package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run a ScrollView, so this guards the source instead: inside
 * `ScrollView(ctx).apply { setOnScrollChangeListener { ... -> scrollY = y } }` a bare `scrollY`
 * is the view's own setScrollY, not the page's retained field, so Back returns to the top.
 * The pages qualify it (`this@ExercisesTab.scrollY = y`).
 */
class ScrollListenerSourceTest {

    private val bareAssign = Regex("""setOnScrollChangeListener\s*\{[^}]*->\s*scrollY\s*=""")

    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText()

    @Test
    fun `the Exercises tab remembers its own scroll offset, not the view's`() {
        assertFalse(bareAssign.containsMatchIn(source("ExercisesTab.kt")))
    }

    @Test
    fun `the exercise history page remembers its own scroll offset, not the view's`() {
        assertFalse(bareAssign.containsMatchIn(source("ExerciseHistoryScreen.kt")))
    }
}
