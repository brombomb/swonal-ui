package com.swonal.kiosk.model

import com.swonal.kiosk.R
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ModeIconSpecTest {

    @Test
    fun `single weight modes resolve to their own monotone icon`() {
        val cases = listOf(
            "standard" to (ModeIconKey.STANDARD to R.drawable.ic_mode_standard),
            "eccentric" to (ModeIconKey.ECCENTRIC to R.drawable.ic_mode_eccentric),
            "chains" to (ModeIconKey.CHAINS to R.drawable.ic_mode_chains),
            "smart_flex" to (ModeIconKey.SMART_FLEX to R.drawable.ic_mode_smart_flex)
        )
        cases.forEach { (mode, expected) ->
            val pres = ModeIconSpec.resolveCollapsed(mode, 0)
            assertEquals(listOf(expected.first), pres.icons, mode)
            assertEquals(expected.second, pres.icons.single().drawableRes, mode)
            assertTrue(pres.contentDescription.contains(pres.label), pres.contentDescription)
        }
    }

    @Test
    fun `standard plus assist shows only the assist monotone icon`() {
        val spotter = ModeIconSpec.resolveCollapsed("spotter", 0)
        assertEquals(listOf(ModeIconKey.SPOTTER), spotter.icons)
        assertEquals(R.drawable.ic_mode_spotter, spotter.icons.single().drawableRes)
        assertNull(spotter.modifierBadge)
        assertEquals("Spotter", spotter.label)

        val burnout = ModeIconSpec.resolveCollapsed("burnout", 0)
        assertEquals(listOf(ModeIconKey.BURNOUT), burnout.icons)
        assertEquals(R.drawable.ic_mode_burnout, burnout.icons.single().drawableRes)
        assertNull(burnout.modifierBadge)
        assertEquals("Burnout", burnout.label)
    }

    @Test
    fun `combined weight plus assist modes show weight icon then assist icon`() {
        val chainsBurnout = ModeIconSpec.resolveCollapsed("chains+burnout", 25)
        assertEquals(listOf(ModeIconKey.CHAINS, ModeIconKey.BURNOUT), chainsBurnout.icons)
        assertEquals("+25%", chainsBurnout.modifierBadge)
        assertEquals("Chains + Burnout", chainsBurnout.label)
        assertTrue(chainsBurnout.contentDescription.contains("Chains + Burnout (+25%)"))

        val eccentricSpotter = ModeIconSpec.resolveCollapsed("ECCENTRIC+SPOTTER", 20)
        assertEquals(listOf(ModeIconKey.ECCENTRIC, ModeIconKey.SPOTTER), eccentricSpotter.icons)
        assertEquals("+20%", eccentricSpotter.modifierBadge)
        assertEquals("Eccentric + Spotter", eccentricSpotter.label)

        val smartFlexSpotter = ModeIconSpec.resolveCollapsed("smart_flex+spotter", 0)
        assertEquals(listOf(ModeIconKey.SMART_FLEX, ModeIconKey.SPOTTER), smartFlexSpotter.icons)
        assertNull(smartFlexSpotter.modifierBadge)
    }

    @Test
    fun `experimental and unknown modes fall back to experimental monotone icon`() {
        val bell = ModeIconSpec.resolveCollapsed("bell_eccentric", 15)
        assertEquals(listOf(ModeIconKey.EXPERIMENTAL), bell.icons)
        assertEquals(R.drawable.ic_mode_experimental, bell.icons.single().drawableRes)
        assertEquals("+15%", bell.modifierBadge)

        val reduction = ModeIconSpec.resolveCollapsed("eccentric_reduction", 20)
        assertEquals(listOf(ModeIconKey.EXPERIMENTAL), reduction.icons)
        assertEquals("-20%", reduction.modifierBadge)
    }

    @Test
    fun `fanout state transitions collapse on selection, outside tap, and weight engagement`() {
        // Weight off: toggle opens and closes
        assertTrue(ModeIconSpec.nextExpanded(false, ModeFanoutEvent.TOGGLE, weightEngaged = false))
        assertFalse(ModeIconSpec.nextExpanded(true, ModeFanoutEvent.TOGGLE, weightEngaged = false))

        // Selection, outside tap, dismiss all collapse
        assertFalse(ModeIconSpec.nextExpanded(true, ModeFanoutEvent.SELECT_MODE, weightEngaged = false))
        assertFalse(ModeIconSpec.nextExpanded(true, ModeFanoutEvent.OUTSIDE_TAP, weightEngaged = false))
        assertFalse(ModeIconSpec.nextExpanded(true, ModeFanoutEvent.DISMISS, weightEngaged = false))

        // Hardware safety: weight engaged ALWAYS forces collapsed, even on TOGGLE
        assertFalse(ModeIconSpec.nextExpanded(false, ModeFanoutEvent.TOGGLE, weightEngaged = true))
        assertFalse(ModeIconSpec.nextExpanded(true, ModeFanoutEvent.TOGGLE, weightEngaged = true))
        assertFalse(ModeIconSpec.nextExpanded(true, ModeFanoutEvent.WEIGHT_ENGAGED, weightEngaged = true))
        assertFalse(ModeIconSpec.nextExpanded(true, ModeFanoutEvent.WEIGHT_ENGAGED, weightEngaged = false))
    }

    @Test
    fun `WorkoutLayout compactModeIcons defaults to false and round-trips cleanly`() {
        assertFalse(WorkoutLayout.DEFAULT.compactModeIcons)
        assertEquals("""{"v":1,"cards":{}}""", WorkoutLayoutCodec.encode(WorkoutLayout.DEFAULT))

        val compact = WorkoutLayout.DEFAULT.withCompactModeIcons(true)
        assertFalse(compact.isDefault)
        assertTrue(compact.compactModeIcons)
        val encoded = WorkoutLayoutCodec.encode(compact)
        assertEquals("""{"v":1,"cards":{},"compactModeIcons":true}""", encoded)
        assertEquals(compact, WorkoutLayoutCodec.decode(encoded))

        // Preserved across card edits and reset back to DEFAULT when turned off
        val withCard = compact.with(WorkoutCard.UP_NEXT, CardMode.HIDDEN)
        assertTrue(withCard.compactModeIcons)
        assertEquals(withCard, WorkoutLayoutCodec.decode(WorkoutLayoutCodec.encode(withCard)))
        assertEquals(WorkoutLayout.DEFAULT, compact.withCompactModeIcons(false))

        // Unknown top-level fields survive keepFrom encoding
        val withFutureField = """{"v":1,"cards":{},"futureFlag":42}"""
        val merged = WorkoutLayoutCodec.encode(compact, keepFrom = withFutureField)
        assertTrue(merged.contains("\"compactModeIcons\":true"), merged)
        assertTrue(merged.contains("\"futureFlag\":42"), merged)
    }
}
