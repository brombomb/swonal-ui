package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run a ScrollView, so this guards the source instead: inside
 * `ScrollView(ctx).apply { setOnScrollChangeListener { ... -> scrollY = y } }` a bare `scrollY`
 * is the view's own setScrollY, not the tab's retained field, so Back returns the PRs tab to the
 * top. The tab qualifies it (`this@PrsTab.scrollY = y`).
 */
class PrsTabScrollSourceTest {

    private val bareAssign = Regex("""setOnScrollChangeListener\s*\{[^}]*->\s*scrollY\s*=""")
    private val qualifiedAssign = Regex("""setOnScrollChangeListener\s*\{[^}]*->\s*this@PrsTab\.scrollY\s*=""")

    @Test
    fun `the PRs tab remembers its own scroll offset, not the view's`() {
        val src = File("src/main/java/com/swonal/kiosk/ui/history/PrsTab.kt").readText()
        assertFalse(bareAssign.containsMatchIn(src), "a bare scrollY in the scroll listener writes the ScrollView's own")
        assertTrue(qualifiedAssign.containsMatchIn(src), "the scroll listener must save into PrsTab.scrollY")
    }
}
