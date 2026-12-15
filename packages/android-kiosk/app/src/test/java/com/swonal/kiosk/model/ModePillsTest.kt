package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** What a mode pill tap asks for, from every kind of mode shown ([ModePills]). */
class ModePillsTest {

    @Test
    fun `a weight pill replaces the weight part and keeps the assist`() {
        val table = listOf(
            // shown, tapped, next
            Triple("standard", "chains", "chains"),
            Triple("chains", "eccentric", "eccentric"),
            Triple("spotter", "chains", "chains+spotter"),
            Triple("burnout", "smart_flex", "smart_flex+burnout"),
            Triple("chains+burnout", "eccentric", "eccentric+burnout"),
            Triple("eccentric+spotter", "smart_flex", "smart_flex+spotter"),
            Triple("chains+spotter", "standard", "spotter"),
            Triple("smart_flex+burnout", "standard", "burnout"),
            // Standard keeps a plain assist on, too.
            Triple("spotter", "standard", "spotter"),
            Triple("burnout", "standard", "burnout"),
            Triple("chains+burnout", "chains", "chains+burnout")
        )
        table.forEach { (shown, tapped, next) -> assertEquals(next, ModePills.next(shown, tapped), "$shown + $tapped") }
    }

    @Test
    fun `an assist pill turns its assist on, replacing the other, or off when it is the one on`() {
        val table = listOf(
            Triple("standard", "spotter", "spotter"),
            Triple("standard", "burnout", "burnout"),
            Triple("chains", "burnout", "chains+burnout"),
            Triple("eccentric", "spotter", "eccentric+spotter"),
            Triple("smart_flex", "burnout", "smart_flex+burnout"),
            Triple("spotter", "burnout", "burnout"),
            Triple("chains+spotter", "burnout", "chains+burnout"),
            Triple("eccentric+burnout", "spotter", "eccentric+spotter"),
            // The lit one again: off, the weight mode stays.
            Triple("spotter", "spotter", "standard"),
            Triple("burnout", "burnout", "standard"),
            Triple("chains+burnout", "burnout", "chains"),
            Triple("smart_flex+spotter", "spotter", "smart_flex"),
            Triple("eccentric+spotter", "spotter", "eccentric")
        )
        table.forEach { (shown, tapped, next) -> assertEquals(next, ModePills.next(shown, tapped), "$shown + $tapped") }
    }

    @Test
    fun `an experimental mode drops the assist, and an assist is never added to one`() {
        Units.EXPERIMENTAL_DYNAMIC_MODES.forEach { experimental ->
            assertEquals(experimental, ModePills.next("chains+burnout", experimental))
            assertEquals(experimental, ModePills.next("spotter", experimental))
            assertNull(ModePills.next(experimental, "spotter"), experimental)
            assertNull(ModePills.next(experimental, "burnout"), experimental)
            assertNull(ModePills.next(experimental, "spotter", toggle = false), experimental)
            // A weight pill leaves the experimental mode, with no assist.
            assertEquals("chains", ModePills.next(experimental, "chains"))
        }
    }

    @Test
    fun `turning an assist on never turns it off`() {
        assertEquals("spotter", ModePills.next("spotter", "spotter", toggle = false))
        assertEquals("chains+spotter", ModePills.next("chains+spotter", "spotter", toggle = false))
        assertEquals("chains+spotter", ModePills.next("CHAINS+SPOTTER", "spotter", toggle = false))
        assertEquals("chains+spotter", ModePills.next("chains", "spotter", toggle = false))
        assertEquals("spotter", ModePills.next("standard", "spotter", toggle = false))
        assertEquals("eccentric+spotter", ModePills.next("eccentric+burnout", "spotter", toggle = false))
    }

    @Test
    fun `modes are read whatever their case`() {
        assertEquals("chains+burnout", ModePills.next("CHAINS", "Burnout"))
        assertEquals("chains", ModePills.next("Chains+Burnout", "BURNOUT"))
    }

    @Test
    fun `a mode the kiosk doesn't know takes an assist alone, as before`() {
        assertEquals("spotter", ModePills.next("mystery", "spotter"))
        assertEquals("chains", ModePills.next("mystery", "chains"))
    }

    @Test
    fun `an assist tap keeps the shown modifier exactly, a new weight mode takes its default`() {
        // shown, shown %, next, tapped pill, %
        // An assist on, swapped or off: the shown %, 0 included (never the default, which can be heavier).
        assertEquals(40, ModePills.modifierPct("chains", 40, "chains+spotter", "spotter"))
        assertEquals(80, ModePills.modifierPct("chains+burnout", 80, "chains", "burnout"))
        assertEquals(80, ModePills.modifierPct("chains+spotter", 80, "chains+burnout", "burnout"))
        assertEquals(0, ModePills.modifierPct("chains", 0, "chains+spotter", "spotter"))
        assertEquals(0, ModePills.modifierPct("chains+spotter", 0, "chains", "spotter"))
        assertEquals(0, ModePills.modifierPct("smart_flex+burnout", 0, "smart_flex+spotter", "spotter"))
        assertEquals(3, ModePills.modifierPct("eccentric", 3, "eccentric+burnout", "burnout"))
        assertEquals(0, ModePills.modifierPct("standard", 0, "burnout", "burnout"))
        // The lit weight pill again: main's rule, the shown % when above 0, else the default.
        assertEquals(30, ModePills.modifierPct("eccentric+burnout", 30, "eccentric+burnout", "eccentric"))
        assertEquals(25, ModePills.modifierPct("chains+burnout", 0, "chains+burnout", "chains"))
        // Another weight part: its default.
        assertEquals(25, ModePills.modifierPct("chains+spotter", 80, "eccentric+spotter", "eccentric"))
        assertEquals(0, ModePills.modifierPct("chains+spotter", 80, "spotter", "standard"))
        assertEquals(25, ModePills.modifierPct("spotter", 0, "smart_flex+spotter", "smart_flex"))
    }

    @Test
    fun `a mode picked alone keeps the shown % only when it is the mode shown, as before`() {
        assertEquals(60, ModePills.alonePct("chains", 60, "chains"))
        assertEquals(100, ModePills.alonePct("Chains", 120, "chains"))
        assertEquals(25, ModePills.alonePct("chains+burnout", 40, "chains"))
        assertEquals(0, ModePills.alonePct("chains+spotter", 40, "spotter"))
        assertEquals(25, ModePills.alonePct("chains", 0, "chains"))
        assertEquals(0, ModePills.alonePct("spotter", 0, "standard"))
    }

    @Test
    fun `a mode with no assist shown taps to the pill's own mode and modifier, as before`() {
        // Main's rule: the tapped mode itself, at the shown % if it is the same mode (clamped), else its default.
        fun mainPct(shown: String, shownPct: Int, tapped: String): Int =
            if (shown == tapped && shownPct > 0) Units.clampModifierPctForMode(tapped, shownPct) else Units.dynamicModeDefaultPct(tapped)

        val noAssist = ModeCombos.WEIGHT_MODES + Units.EXPERIMENTAL_DYNAMIC_MODES
        noAssist.forEach { shown ->
            noAssist.forEach { tapped ->
                assertEquals(tapped, ModePills.next(shown, tapped), "$shown + $tapped")
                listOf(0, 25, 60, 100).forEach { pct ->
                    assertEquals(mainPct(shown, pct, tapped), ModePills.modifierPct(shown, pct, tapped, tapped), "$shown $pct% + $tapped")
                }
            }
        }
        // Standard taps to a single Spotter or Burnout, as before.
        assertEquals("spotter", ModePills.next("standard", "spotter"))
        assertEquals("burnout", ModePills.next("standard", "burnout"))
    }
}
