package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't construct an Activity (no Robolectric), so this guards the source of when the arm guides may ask
 * for an arm to be moved: never while the weight is on, nor while a Weight On request is still unanswered.
 */
class ArmGuideWiringSourceTest {

    private val activity = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText().replace("\r\n", "\n")

    private fun body(start: String, end: String): String {
        val from = activity.indexOf(start)
        assertTrue(from >= 0, "'$start' must be in the source")
        val to = activity.indexOf(end, from + start.length)
        assertTrue(to > from, "'$end' must follow '$start'")
        return activity.substring(from, to)
    }

    @Test
    fun `the guides are down while the weight is on or a Weight On request is unanswered`() {
        val render = body("private fun renderArmGuides(", "private fun renderAccessoryButtonsIfChanged(")
        assertTrue(render.contains("armGuideWeightOn = armGuidesBlocked(frame.weightEnabled)"), render)
        assertTrue(render.contains("live = readingsLive && !armGuideWeightOn"), render)
        assertTrue(render.contains("postDelayed(armGuideRecheck, ARM_GUIDE_RECHECK_MS)"), render)
        val observed = body("private fun onWeightObserved(", "private fun applyWorkoutLayout(")
        assertTrue(observed.contains("armGuidesBlocked(engagedNow) != armGuideWeightOn"), observed)
    }

    @Test
    fun `the guides of a finished move go without waiting for a frame`() {
        val render = body("private fun renderArmGuides(", "private fun renderAccessoryButtonsIfChanged(")
        assertTrue(render.contains("postDelayed(armGuideRecheck, ArmGuideVisibility.MOVE_HOLD_MS)"), render)
        // Also while a tap hides them: only guides that are already fading need no second look
        assertTrue(render.contains("if (phase != ArmGuideVisibility.Phase.SET && (armGuideVisibility.leftMoving"), render)
    }

    @Test
    fun `the guides come back only once this Tonal confirms the weight off`() {
        val blocked = body("private fun armGuidesBlocked(", "\n    }")
        assertTrue(
            blocked.contains("engagedNow || repo.loadBlockedNow() || (armGuideWeightOn && !repo.workoutScreenMayChange())"),
            blocked
        )
    }

    @Test
    fun `a Weight On request from any source renders the guides without waiting for a frame`() {
        assertTrue(activity.contains("repo.engageRequestFlow.collect { renderArmGuides("))
    }

    @Test
    fun `a tap on the dial sends the weight command before it touches the guides`() {
        val tap = body("binding.loadDialView.onToggleWeight = {", "\n        }")
        val toggle = tap.indexOf("repo.toggleWeight()")
        assertTrue(toggle >= 0 && toggle < tap.indexOf("renderArmGuides("), tap)
    }
}
