package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Unit tests can't construct views, so this guards the source for how a layout's `when` is wired. */
class WhenWiringTest {

    private fun source(path: String) = File("src/main/java/com/swonal/kiosk/$path").readText()
    private val activity = source("ui/MainActivity.kt")
    private val gate = source("ui/views/RuleGate.kt")
    private val arranger = source("ui/WorkoutScreenArranger.kt")

    private fun function(signature: String) = activity.substringAfter(signature, "").substringBefore("\n    }")

    @Test
    fun `only a layout with rules gets gates`() {
        assertEquals(2, Regex("""if \(drawn\.rules\.isNotEmpty\(\)\) screen\.gates = WhenGates\(""").findAll(arranger).count())
        assertTrue("val gates = screen.gates ?: return" in function("private fun updateWhenRules()"))
    }

    @Test
    fun `SAFETY a closed gate keeps its room, and the app's own views keep their visibility`() {
        assertTrue("setVisibility(if (open) View.VISIBLE else View.INVISIBLE)" in gate)
        assertFalse(Regex("""(content|held)\??\.(visibility =[^=]|setVisibility)""").containsMatchIn(gate))
        assertTrue("content.visibility == View.GONE)) View.GONE" in gate)
        // The gate takes the view's own layout params, and a press held on it is canceled.
        assertTrue("parent.addView(this, index, outer)" in gate)
        assertTrue("MotionEvent.ACTION_CANCEL" in gate)
        val gates = source("ui/WhenGates.kt")
        assertFalse(".visibility" in gates)
        assertTrue("binding.mainColumn.replaceRow(view, it)" in gates)
        listOf("loadDialView", "centerLoadStage", "warningStack", "Banner").forEach { assertFalse(it in gates, it) }
    }

    @Test
    fun `SAFETY the rules read only live arms, and send the motor nothing`() {
        val update = function("private fun updateWhenRules()")
        assertTrue("val live = !frame.snapshot && !frame.linkLost && repo.armReadingsLive()" in update)
        assertTrue("armsAsk(ex, live)" in update)
        assertTrue("WhenRules.armUnlocked(live, frame.armPositions)" in update)
        val calls = Regex("""repo\.(\w+)""").findAll(update).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("uiStateFlow", "telemetryFlow", "armReadingsLive"), calls)
    }

    @Test
    fun `the rules are looked at on every frame, on a tick for old readings, and start over out of sight`() {
        assertTrue("updateWhenRules()" in function("private fun renderTelemetryHotPath("))
        val tick = activity.substringAfter("if (screen.armDemo != null || screen.gates != null)").substringBefore("delay(ARM_DEMO_CHECK_MS)")
        assertTrue("updateWhenRules()" in tick)
        assertTrue("screen.gates?.rules?.restartWait()" in function("override fun onStop()"))
    }

    @Test
    fun `a gate whose view is elsewhere takes no part, as if the view had simply left`() {
        assertTrue("content != null && (content.parent !== this || content.visibility == View.GONE)) View.GONE" in gate)
    }

    @Test
    fun `SAFETY the demo's tap is inside the layer a gate closes`() {
        val shared = source("ui/WorkoutScreenBuilder.kt").substringAfter("val demo = FrameLayout(context).apply {").substringBefore("\n        }")
        assertTrue("addView(tap, fill())" in shared)
        assertTrue("armDemo?.demo ?:" in source("ui/WhenGates.kt"))
    }

    @Test
    fun `the volume row's holder is looked for past its gate`() {
        assertTrue("((row.parent as? RuleGate) ?: row).parent" in function("private fun updateDeviceMuteTouchTarget()"))
        assertTrue("((row.parent as? RuleGate) ?: row).parent === box" in source("ui/WorkoutScreenBuilder.kt"))
    }
}
