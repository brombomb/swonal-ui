package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** How the activity drives a space the arm diagram and the demo share. */
class ArmDemoWiringTest {

    private fun source(path: String) = File("src/main/java/com/swonal/kiosk/$path").readText()
    private val activity = source("ui/MainActivity.kt")
    private fun function(signature: String) = activity.substringAfter(signature, "").substringBefore("\n    }")
    private val update = function("private fun updateArmDemo()")

    @Test
    fun `SAFETY the demo needs a live reading, and the swap sends the motor nothing`() {
        assertTrue("val live = !frame.snapshot && !frame.linkLost && repo.armReadingsLive()" in update)
        assertTrue("val arms = armsAsk(ex, live)" in update)
        assertTrue(
            "live && lastArmAlignmentExerciseId == ex.id && armsInPlace(lastArmAlignment, ex.sides) -> ArmsAsk.RIGHT" in
                function("private fun armsAsk(")
        )
        assertTrue("live && frame.weightEnabled" in update)
        val calls = Regex("""repo\.(\w+)""").findAll(update).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("uiStateFlow", "telemetryFlow", "armReadingsLive"), calls)
    }

    @Test
    fun `the video runs only while it shows, awake and in sight`() {
        assertTrue("!screenSleepController.isBlanked && cell.onScreen" in update)
        assertTrue("releaseFormDemoVideo()" in update.substringAfter("} else if"))
        assertTrue("if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return" in update)
        val stop = function("override fun onStop()")
        assertTrue("releaseFormDemoVideo()" in stop && "armDemoSwap.restartWait()" in stop && "screen.armDemo?.show(false)" in stop)
        // Coming back must not load a player for a demo card the layout doesn't show.
        assertTrue("if (screen.showsDemo && ui.showDemoPip" in function("override fun onStart()"))
        assertTrue("if (screen.armDemo == null) releaseFormDemoVideo()" in activity)
        assertTrue("armDemoUrl = mediaUrl?.takeIf { ui.showDemoPip && it.isNotBlank() }" in activity)
    }

    @Test
    fun `SAFETY neither the arm reading nor the video is taken over from another exercise`() {
        assertTrue("lastArmAlignmentExerciseId = ex?.id" in function("private fun renderArmAlignmentBadgeIfChanged("))
        assertTrue("armDemoMediaKey.startsWith(\"\${ex?.id}|\")" in update)
        assertTrue("val mediaKey = \"\${ex?.id}|\${ui.syncEpoch}\"" in activity)
    }

    @Test
    fun `the quiet wait starts over out of sight and when the pick is taken back`() {
        assertTrue("rebuildQuietTime.reset()" in function("override fun onStop()"))
        val rebuild = function("private fun rebuildForScreenLayout()")
        assertTrue("rebuildQuietTime.reset()" in rebuild.substringAfter("workoutScreenLayoutId == screenStyle.id", "").substringBefore("return"))
    }

    @Test
    fun `nothing of an earlier demo is left to show or blame`() {
        val stop = function("override fun onStop()")
        assertTrue("if (screen.armDemo != null) clearArmDemoPicture()" in stop)
        assertTrue("touching = false" in stop)
        assertTrue("clearArmDemoPicture()" in update.substringAfter("} else if", ""))
        assertTrue("binding.ivFormDemo.dispose()" in function("private fun clearArmDemoPicture()"))
        // The lifter's switch as it is now, not as it was when the address was read.
        assertTrue("url != null && ui.showDemoPip &&" in update)
        assertTrue("it.currentMediaItem?.localConfiguration?.uri?.toString() ?: lastMediaUrl" in activity)
    }

    @Test
    fun `the video draws as a view, so hiding what holds it hides it on Android 6 too`() {
        val player = File("src/main/res/layout/activity_kiosk.xml").readText().substringAfter("@+id/pvFormDemo", "").substringBefore("/>")
        assertTrue("app:surface_type=\"texture_view\"" in player, player)
    }

    @Test
    fun `the space only changes visibility`() {
        val cell = source("ui/ArmDemoCell.kt")
        assertFalse("GONE" in cell || "layoutParams" in cell)
    }
}
