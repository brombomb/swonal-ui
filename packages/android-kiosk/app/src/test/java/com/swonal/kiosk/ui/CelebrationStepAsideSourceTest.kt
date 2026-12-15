package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run the activity, so this guards MainActivity's wiring of the pop-up step-aside
 * (design S3, S6, T7-T9): a tap passes through and hides the pop-up and stops its sound, a lift does the
 * same, the lock stops it, no new pop-up starts mid-rep, and an award's sound plays only while its
 * pop-up still shows.
 */
class CelebrationStepAsideSourceTest {

    private val main = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText().replace("\r\n", "\n")

    private fun body(signature: String): String {
        val start = main.indexOf(signature)
        assertTrue(start >= 0, "missing $signature")
        return main.substring(start).substringBefore("\n    }\n")
    }

    @Test
    fun `a tap is always passed on unchanged, and hides the pop-up and stops its sound while one shows (S3, T7)`() {
        val touch = body("override fun dispatchTouchEvent(ev: MotionEvent): Boolean {")
        // One exit only: the event itself, never consumed or altered.
        assertEquals(1, Regex("\\breturn\\b").findAll(touch).count(), touch)
        assertTrue(touch.trimEnd().endsWith("return super.dispatchTouchEvent(ev)"), touch)
        assertFalse(Regex("ev\\.(set|offset|recycle)|MotionEvent\\.obtain").containsMatchIn(touch), touch)
        assertTrue(touch.contains("ev.actionMasked == MotionEvent.ACTION_DOWN && prCelebration?.visibility == View.VISIBLE"), touch)
        // Nothing it calls can throw out of it.
        assertTrue(touch.contains("runCatching { stepCelebrationAside() }"), touch)
    }

    @Test
    fun `every telemetry frame checks for a lift, which hides the pop-up and stops its sound (T1, T3)`() {
        val collector = main.substringAfter("repo.telemetryFlow.collect { frame ->").substringBefore("\n                    }\n")
        // With the weight as any telemetry has it (both streams), on every frame, and last: the
        // weight's own dismissals (menus, the summary) run first, so nothing here can hold them up.
        assertTrue(collector.contains("val engagedNow = frame.weightEnabled || repo.isWeightCurrentlyEngaged()"), collector)
        assertTrue(
            collector.trimEnd().endsWith(
                "lastObservedWeightEngaged = engagedNow\n" +
                    "                        // After the weight's own dismissals above, so nothing here can hold them up.\n" +
                    "                        stepCelebrationAsideIfLifting(frame, engagedNow)"
            ),
            collector
        )
        assertTrue(collector.indexOf("dismissWorkoutSummaryForWeight()") in 0 until collector.indexOf("stepCelebrationAsideIfLifting"), collector)
        val aside = body("private fun stepCelebrationAsideIfLifting(frame: TelemetryFrame, weightOn: Boolean) {")
        assertTrue(aside.contains("val replayed = frame.snapshot || frame.linkLost"), aside)
        // Motion is noted on every frame (for "mid-rep"), the lift checked only while a pop-up shows.
        val note = aside.indexOf("celebrationGuard.noteMotion(weightOn, l.velocity, r.velocity, replayed, SystemClock.elapsedRealtime())")
        val visible = aside.indexOf("if (prCelebration?.visibility != View.VISIBLE) return")
        assertTrue(note in 0 until visible, aside)
        assertTrue(aside.contains("celebrationGuard.onFrame(weightOn, l.position, r.position, replayed)"), aside)
        assertTrue(aside.contains("stepCelebrationAside()"), aside)
        val stepAside = body("private fun stepCelebrationAside() {")
        assertTrue(stepAside.contains("prCelebration?.dismiss()\n        app.soundEngine.stopCelebrationCues()"), stepAside)
    }

    @Test
    fun `no new pop-up starts mid-rep, the one still up takes its award line, and a fresh one starts the lift watch (T4)`() {
        val celebrate = main.substringAfter("is KioskEffect.CelebratePr -> ").substringBefore("is KioskEffect.DismissRepPrompt")
        assertTrue(celebrate.startsWith("if (!repo.uiStateFlow.value.authRequired) {"), celebrate)
        assertTrue(celebrate.contains("val weightOn = frame.weightEnabled || repo.isWeightCurrentlyEngaged()"), celebrate)
        assertTrue(celebrate.contains("val replayed = frame.snapshot || frame.linkLost"), celebrate)
        assertTrue(celebrate.contains("val visible = prCelebration?.visibility == View.VISIBLE"), celebrate)
        // An update for the pop-up still up (same key and style) is never held back: handles settling don't
        // hide it. A first-time note turning into an award card (same key, new style) is a new pop-up.
        assertTrue(celebrate.contains("val style = PrCelebration.styleOf(effect.event)"), celebrate)
        assertTrue(
            celebrate.contains(
                "val update = visible && effect.event.key != null && effect.event.key == celebrationKey &&\n" +
                    "                                    style == celebrationStyle"
            ),
            celebrate
        )
        val gate = celebrate.indexOf("if (!update && celebrationGuard.liftingNow(weightOn, l.velocity, r.velocity, replayed, now)) {")
        // Mid-rep: an older pop-up goes, but the set's own sound is never cut.
        val aside = celebrate.indexOf("if (visible) prCelebration?.dismiss()\n                                } else {")
        val show = celebrate.indexOf("prCelebration?.show(effect.event, currentPalette, accent)")
        assertTrue(gate in 0 until aside && aside < show, celebrate)
        assertFalse(celebrate.contains("stepCelebrationAside()"), celebrate)
        assertFalse(celebrate.contains("stopCelebrationCues"), celebrate)
        assertTrue(celebrate.contains("celebrationKey = effect.event.key\n                                    celebrationStyle = style"), celebrate)
        assertTrue(celebrate.contains("if (!visible) celebrationGuard.onShown(weightOn, l.position, r.position, replayed)"), celebrate)
    }

    @Test
    fun `an award sound plays only while its pop-up shows and the kiosk is unlocked (T7, T8, T9)`() {
        val playCue = main.substringAfter("is KioskEffect.PlayCue -> {").substringBefore("is KioskEffect.ShowWorkoutSummary")
        assertTrue(
            playCue.contains(
                "val awardHidden = effect.cue in SwonalSoundEngine.AWARD_CUES &&\n" +
                    "                                    (prCelebration?.visibility != View.VISIBLE || repo.uiStateFlow.value.authRequired)"
            ),
            playCue
        )
        assertTrue(playCue.contains("if (!awardHidden) playRepositoryCue(effect.cue)"), playCue)
        // No music dip of its own: a second dip while the set's runs would leave the music low.
        assertFalse(playCue.contains("duckMusic"), playCue)
        assertEquals(1, Regex("playRepositoryCue\\(").findAll(playCue).count(), playCue)
    }

    @Test
    fun `the lock hides the pop-up and stops its sound (T8, S6)`() {
        val render = body("private fun renderDiscreteUiState(ui: KioskUiState, telemetry: TelemetryFrame) {")
        // Only when it hides a pop-up: this runs on every state change while locked.
        assertTrue(render.contains("if (prCelebration?.visibility == View.VISIBLE) stepCelebrationAside()"), render)
        assertFalse(render.contains("stopCelebrationCues"), render)
    }
}
