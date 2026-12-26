package com.swonal.kiosk.theme

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A pack's font and corners only change while live telemetry confirms the weight off. */
class ThemeStyleGateTest {

    private val inter = ThemeStyle.DEFAULT
    private val atkinson = ThemeStyle.of(ThemePacks.HIGH_CONTRAST)
    private val barlow = ThemeStyle.of(ThemePacks.MIDNIGHT)

    @BeforeEach
    @AfterEach
    fun reset() = ThemeStyleGate.resetForTest()

    @Test
    fun `the decision`() {
        // Confirmed off: the pack's style, whatever showed before.
        assertEquals(atkinson, ThemeStyleGate.decide(null, atkinson, weightConfirmedOff = true))
        assertEquals(atkinson, ThemeStyleGate.decide(barlow, atkinson, weightConfirmedOff = true))
        // Not confirmed off (engaged, unknown, no live frame): whatever is showing stays.
        assertEquals(barlow, ThemeStyleGate.decide(barlow, atkinson, weightConfirmedOff = false))
        assertEquals(inter, ThemeStyleGate.decide(inter, atkinson, weightConfirmedOff = false))
        // Nothing shown yet and not confirmed off (the kiosk may have restarted mid-set): Inter, standard.
        assertEquals(inter, ThemeStyleGate.decide(null, atkinson, weightConfirmedOff = false))
    }

    @Test
    fun `the published style follows what the screens show`() {
        // Screens open over the main one (History, the music picker, Settings) redraw from this.
        assertEquals(inter, ThemeStyleGate.shownFlow.value)
        ThemeStyleGate.update(atkinson, weightConfirmedOff = false)
        assertEquals(inter, ThemeStyleGate.shownFlow.value) // held: nothing to redraw
        ThemeStyleGate.update(atkinson, weightConfirmedOff = true)
        assertEquals(atkinson, ThemeStyleGate.shownFlow.value) // released by a frame
        ThemeStyleGate.update(barlow, weightConfirmedOff = false)
        assertEquals(atkinson, ThemeStyleGate.shownFlow.value)
        assertEquals(ThemeStyleGate.shown, ThemeStyleGate.shownFlow.value)
        ThemeStyleGate.resetForTest()
        assertEquals(inter, ThemeStyleGate.shownFlow.value)
    }

    @Test
    fun `startup shows Inter until the first frame confirms the weight off`() {
        assertEquals(inter, ThemeStyleGate.shown)
        assertEquals(inter, ThemeStyleGate.update(atkinson, weightConfirmedOff = false))
        assertEquals(inter, ThemeStyleGate.update(atkinson, weightConfirmedOff = false))
        assertEquals(atkinson, ThemeStyleGate.update(atkinson, weightConfirmedOff = true))
        assertEquals(atkinson, ThemeStyleGate.shown)
    }

    @Test
    fun `a Work-In switch to a lifter on another pack mid-set waits for weight off`() {
        ThemeStyleGate.update(barlow, weightConfirmedOff = true) // lifter A, Midnight
        // The set ends, rotation makes lifter B (High Contrast) active with the weight still on.
        assertEquals(barlow, ThemeStyleGate.update(atkinson, weightConfirmedOff = false))
        assertEquals(barlow, ThemeStyleGate.shown)
        // B's colors may already show, but not the font or corners. Weight off: now they apply.
        assertEquals(atkinson, ThemeStyleGate.update(atkinson, weightConfirmedOff = true))
        // Back to A while engaged: held again.
        assertEquals(atkinson, ThemeStyleGate.update(barlow, weightConfirmedOff = false))
    }

    @Test
    fun `isShowing compares the shown style with a pack's`() {
        // Before anything is shown: Inter and standard, so Classic only.
        assertTrue(ThemeStyleGate.isShowing(ThemePacks.CLASSIC))
        assertFalse(ThemeStyleGate.isShowing(ThemePacks.MIDNIGHT))
        ThemeStyleGate.update(barlow, weightConfirmedOff = true)
        assertTrue(ThemeStyleGate.isShowing(ThemePacks.MIDNIGHT))
        // Same font, other corners (Graphite is Inter, round): not showing.
        ThemeStyleGate.update(inter, weightConfirmedOff = true)
        assertFalse(ThemeStyleGate.isShowing(ThemePacks.GRAPHITE))
        for (pack in ThemePacks.BUILT_IN) assertEquals(ThemeStyleGate.shown == ThemeStyle.of(pack), ThemeStyleGate.isShowing(pack), pack.id)
    }

    @Test
    fun `withStyle changes only font and corners`() {
        val p = SwonalThemeTokens.resolve("dark", "#FF007A", true, ThemePacks.HIGH_CONTRAST)
        val held = p.withStyle(barlow)
        assertEquals(p.copy(fontFamily = ThemeFontFamily.BARLOW, corners = ThemeCorners.SHARP), held)
        assertSame(p, p.withStyle(atkinson))
        assertEquals(ThemeCorners.STANDARD, held.standardCorners().corners)
        assertEquals(held.copy(corners = ThemeCorners.STANDARD), held.standardCorners())
    }
}
