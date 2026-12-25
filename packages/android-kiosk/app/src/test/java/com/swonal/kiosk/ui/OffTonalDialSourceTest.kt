package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't construct a View or an Activity (no Robolectric; android.jar's stubs throw), so this guards the
 * source of the load dial's off-Tonal look: the target and the OFF THE TONAL badge replace the number and the WEIGHT
 * OFF pill only while a frame reads the weight off with a known status, so the dial never hides a load; the badge
 * uses no theme pack color; and the old line in the small range-label slot is gone.
 */
class OffTonalDialSourceTest {

    private val dial = File("src/main/java/com/swonal/kiosk/ui/views/LoadDialView.kt").readText()
    private val activity = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()

    private fun body(text: String, start: String, end: String): String {
        val from = text.indexOf(start)
        assertTrue(from >= 0, "'$start' must be in the source")
        val to = text.indexOf(end, from + start.length)
        assertTrue(to > from, "'$end' must follow '$start'")
        return text.substring(from, to)
    }

    @Test
    fun `the off-Tonal look shows only with the weight off and a known motor status`() {
        val look = body(dial, "private val offTonalLook: Boolean", "/** Whether the dial looks engaged")
        assertTrue(
            look.contains("offTonalTarget != null && !weightEnabled && !statusUnknown"),
            "weight on or no status must show the usual dial:\n$look"
        )
        // The labels and the badge read the look, not the bare target.
        val labels = body(dial, "private fun refreshLabels()", "private fun animateEngagedLook()")
        assertTrue(labels.contains("offTonalTarget?.takeIf { offTonalLook }"), labels)
        // WEIGHT ON and the unknown status come before the off-Tonal labels: each branch is there (indexOf's -1 would
        // pass a plain order check), then in that order.
        val badge = labels.indexOf("offTonal != null -> OffTonal.DIAL_BADGE")
        for (branch in listOf("statusUnknown -> UNKNOWN_STATUS_PILL", "enabled -> \"WEIGHT ON\"")) {
            val at = labels.indexOf(branch)
            assertTrue(at >= 0, "'$branch' must be in refreshLabels:\n$labels")
            assertTrue(badge >= 0 && at < badge, "'$branch' must come before the off-Tonal badge:\n$labels")
        }
        val draw = body(dial, "override fun onDraw(canvas: Canvas)", "override fun onTouchEvent(")
        assertTrue(draw.contains("if (offTonalLook) {\n            drawOffTonalBadge("), draw)
    }

    @Test
    fun `the badge is the lifter's accent and the motor line the unit label's color, never a theme pack's pill colors`() {
        val badge = body(dial, "private fun drawOffTonalBadge(", "override fun onTouchEvent(")
        assertTrue(badge.contains("palette.accentMuted") && badge.contains("palette.accentInk"), badge)
        for (themed in listOf("bgElevated", "borderTopHighlight", "dialPillIdle", "warning", "accentPrimary")) {
            assertFalse(badge.contains(themed), "the off-Tonal badge must not use $themed:\n$badge")
        }
        // The dial taps with the look: the number isn't the keypad there.
        assertTrue(dial.contains("dialTapAction(startedForWeightOff, statusUnknown, weightEnabled, editTap, offTonalLook)"))
    }

    @Test
    fun `the kiosk sets the dial's target from the move shown, and the range slot no longer carries the off-Tonal line`() {
        val flat = activity.replace(Regex("\\s+"), " ")
        assertTrue(
            flat.contains(
                "binding.loadDialView.setOffTonalTarget( OffTonal.dialTarget( ui.activeExercise, ui.currentStep, " +
                    "ui.activeExercise?.let { app.repository.shownAttachmentFor(it, ui) }, ui.activeUnit, " +
                    "ui.activeAutoAdjustSetting ) )"
            ),
            "renderDiscreteUiState must set the dial's off-Tonal target"
        )
        // The shown lifter's own setting (null until read), from the UI state so its read redraws the dial; never
        // autoAdjustWeights, which keeps the previous lifter's value until the new one's is read after a switch.
        assertFalse(flat.contains("ui.activeUnit, ui.autoAdjustWeights)"), "the dial must not read a previous lifter's Auto-Adjust")
        assertFalse(activity.contains("OFF THE TONAL · TARGET"), "the range-label slot must not squeeze in the off-Tonal line")
        assertTrue(activity.contains("OffTonal.isOffTonal(ui.activeExercise) -> ui.weightLimits.rangeLabel(unit)"))
    }

    @Test
    fun `the dial's attachment and the Done off the Tonal card's come from one resolver`() {
        val repo = File("src/main/java/com/swonal/kiosk/net/SwonalRepository.kt").readText().replace(Regex("\\s+"), " ")
        // The dial no longer reads ui.activeAccessory, which misses the lifter's own pick (HANDLES on a Bodyweight move).
        assertFalse(activity.replace(Regex("\\s+"), " ").contains("ui.currentStep, ui.activeAccessory, ui.activeUnit"))
        assertTrue(
            repo.contains("fun shownAttachmentFor(ex: Exercise, ui: KioskUiState): String = attachmentWithPick(ui.shownAttachmentPick, ex, ui)"),
            "the dial reads the pick as the UI state mirrors it"
        )
        assertTrue(
            repo.contains("attachmentWithPick(lifterAttachmentPick?.let { it.exerciseId to it.accessory }, ex, ui)"),
            "the card's resolver and the dial's share one rule"
        )
        assertTrue(
            repo.contains("val bodyweight = attachmentOwedFor(exercise, ui).equals(Accessories.BODYWEIGHT, ignoreCase = true)"),
            "the card asks for reps only from the same resolver"
        )
        // Every pick and clearing is mirrored into the UI state, so the dial redraws on it.
        assertTrue(repo.contains("_uiStateFlow.update { it.copy(shownAttachmentPick = shown) }"))
    }
}
