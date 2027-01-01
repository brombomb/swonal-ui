package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TimedSetTimerTest {

    @Test
    fun `formatSeconds uses seconds-only abbreviation`() {
        assertEquals("30s", TimedSetFormat.formatSeconds(30))
        assertEquals("22s", TimedSetFormat.formatSeconds(22))
        assertEquals("8s", TimedSetFormat.formatSeconds(8))
        assertEquals("0s", TimedSetFormat.formatSeconds(0))
        assertEquals("90s", TimedSetFormat.formatSeconds(90))
        assertEquals("0s", TimedSetFormat.formatSeconds(-5))
    }

    @Test
    fun `nextFreeLiftDuration cycles presets and turns off`() {
        assertEquals(30, TimedSetFormat.nextFreeLiftDuration(null))
        assertEquals(45, TimedSetFormat.nextFreeLiftDuration(30))
        assertEquals(60, TimedSetFormat.nextFreeLiftDuration(45))
        assertEquals(90, TimedSetFormat.nextFreeLiftDuration(60))
        assertNull(TimedSetFormat.nextFreeLiftDuration(90))
    }

    @Test
    fun `isOffTonalTimed detects off-Tonal place independently of bodyweight attachment`() {
        val offTonalNonBw = Exercise(id = "p", name = "Band Pull-Apart", muscleGroup = "Back", accessory = Accessories.HANDLES, place = ExerciseFields.PLACE_OFF_TONAL)
        val bwWarmup = Exercise(id = "w", name = "Arm Circles", muscleGroup = "Shoulders", accessory = Accessories.BODYWEIGHT, place = ExerciseFields.PLACE_TONAL)
        val cableHold = Exercise(id = "c", name = "Iso Row", muscleGroup = "Back", accessory = Accessories.HANDLES, place = ExerciseFields.PLACE_TONAL)

        assertTrue(TimedSetFormat.isOffTonalTimed(offTonalNonBw))
        assertTrue(TimedSetFormat.isOffTonalTimed(bwWarmup))
        assertFalse(TimedSetFormat.isOffTonalTimed(cableHold))
    }

    @Test
    fun `resolveEffectiveTimedSeconds uses Free Lift duration only outside routines`() {
        assertEquals(45, TimedSetFormat.resolveEffectiveTimedSeconds(stepTargetSeconds = null, inRoutine = false, freeLiftTimedSeconds = 45))
        assertNull(TimedSetFormat.resolveEffectiveTimedSeconds(stepTargetSeconds = null, inRoutine = true, freeLiftTimedSeconds = 45))
        assertNull(TimedSetFormat.resolveEffectiveTimedSeconds(stepTargetSeconds = 0, inRoutine = true, freeLiftTimedSeconds = 45))
        assertEquals(30, TimedSetFormat.resolveEffectiveTimedSeconds(stepTargetSeconds = 30, inRoutine = true, freeLiftTimedSeconds = 45))
    }

    @Test
    fun `off-Tonal timed set runs 8-second count-in then work countdown then completes`() {
        val controller = TimedSetController(defaultCountInSeconds = 8)
        controller.syncContext("off-tonal-step", targetSeconds = 30, isOffTonal = true, blocked = false)

        val idle = controller.snapshot(0L)
        assertEquals(TimedSetPhase.IDLE, idle.phase)
        assertEquals("30s", idle.formattedSeconds())
        assertEquals("TIMED SET", idle.phaseLabel(weightEngaged = false))

        // Start -> enters 8s count-in
        val started = controller.startOrToggle(nowMs = 1_000L)
        assertEquals(TimedSetPhase.COUNT_IN, started.state.phase)
        assertEquals(8, started.state.displaySeconds)
        assertEquals("8s", started.state.formattedSeconds())
        assertEquals("GET READY", started.state.phaseLabel(weightEngaged = false))

        // Mid count-in (3s left -> emits TICK cue)
        val at3s = controller.tick(nowMs = 6_000L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.COUNT_IN, at3s.state.phase)
        assertEquals("3s", at3s.state.formattedSeconds())
        assertEquals(TimedSetCue.TICK, at3s.cue)

        // End of 8s count-in -> transitions automatically to 30s work countdown
        val workStart = controller.tick(nowMs = 9_000L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.WORK, workStart.state.phase)
        assertEquals("30s", workStart.state.formattedSeconds())
        assertEquals("TIME LEFT", workStart.state.phaseLabel(weightEngaged = false))
        assertEquals(TimedSetCue.FINAL, workStart.cue)

        // 8 seconds into work -> 22s remaining
        val midWork = controller.tick(nowMs = 17_000L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.WORK, midWork.state.phase)
        assertEquals("22s", midWork.state.formattedSeconds())

        // Work completes at 9_000 + 30_000 = 39_000
        val done = controller.tick(nowMs = 39_000L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.COMPLETED, done.state.phase)
        assertEquals("0s", done.state.formattedSeconds())
        assertEquals("TIME UP", done.state.phaseLabel(weightEngaged = false))
        assertEquals(TimedSetCue.FINAL, done.cue)
        assertEquals(39_000L, done.workCompletedAtMs)
    }

    @Test
    fun `off-Tonal count-in can be skipped immediately into work countdown`() {
        val controller = TimedSetController(defaultCountInSeconds = 8)
        controller.syncContext("off-tonal-skip", targetSeconds = 20, isOffTonal = true, blocked = false)

        controller.startOrToggle(nowMs = 1_000L)
        assertEquals(TimedSetPhase.COUNT_IN, controller.currentPhase())

        val skipped = controller.skipCountIn(nowMs = 3_000L)
        assertEquals(TimedSetPhase.WORK, skipped.state.phase)
        assertEquals("20s", skipped.state.formattedSeconds())
        assertEquals(TimedSetCue.FINAL, skipped.cue)
    }

    @Test
    fun `on-Tonal timed set starts automatically on weight engage and safely pauses on early disengage`() {
        val controller = TimedSetController(defaultCountInSeconds = 8)
        controller.syncContext("on-tonal-step", targetSeconds = 30, isOffTonal = false, blocked = false)

        // Weight off -> waits in IDLE, does not start
        val waiting = controller.tick(nowMs = 1_000L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.IDLE, waiting.state.phase)
        assertEquals("30s", waiting.state.formattedSeconds())
        assertEquals("ENGAGE", waiting.state.phaseLabel(weightEngaged = false))

        // Weight engages -> starts WORK immediately (no count-in)
        val engaged = controller.tick(nowMs = 2_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.WORK, engaged.state.phase)
        assertEquals("30s", engaged.state.formattedSeconds())
        assertEquals("TIME LEFT", engaged.state.phaseLabel(weightEngaged = true))

        // 8 seconds later -> 22s remaining
        val mid = controller.tick(nowMs = 10_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        assertEquals("22s", mid.state.formattedSeconds())

        // Early weight disengage -> safely pauses at 22s without counting down further
        val paused = controller.tick(nowMs = 10_100L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.PAUSED, paused.state.phase)
        assertEquals("22s", paused.state.formattedSeconds())
        assertEquals("PAUSED", paused.state.phaseLabel(weightEngaged = false))

        // Still paused 5 seconds later while weight stays off
        val stillPaused = controller.tick(nowMs = 15_100L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.PAUSED, stillPaused.state.phase)
        assertEquals("22s", stillPaused.state.formattedSeconds())

        // Weight re-engages -> resumes from remaining ~21.9s
        val resumed = controller.tick(nowMs = 16_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.WORK, resumed.state.phase)
        assertEquals("22s", resumed.state.formattedSeconds())

        // Completes at 16_000 + 21_900 = 37_900 -> shows RELEASE while weight still on, TIME UP after release
        val completedWhileOn = controller.tick(nowMs = 38_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.COMPLETED, completedWhileOn.state.phase)
        assertEquals("0s", completedWhileOn.state.formattedSeconds())
        assertEquals("RELEASE", completedWhileOn.state.phaseLabel(weightEngaged = true))

        val completedAfterOff = controller.tick(nowMs = 39_000L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.COMPLETED, completedAfterOff.state.phase)
        assertEquals("0s", completedAfterOff.state.formattedSeconds())
        assertEquals("TIME UP", completedAfterOff.state.phaseLabel(weightEngaged = false))
    }

    @Test
    fun `startOrToggle during count-in delegates to skipCountIn and emits FINAL cue`() {
        val controller = TimedSetController(defaultCountInSeconds = 8)
        controller.syncContext("off-tonal-start-now", targetSeconds = 25, isOffTonal = true, blocked = false)

        controller.startOrToggle(nowMs = 1_000L)
        assertEquals(TimedSetPhase.COUNT_IN, controller.currentPhase())

        val skipped = controller.startOrToggle(nowMs = 3_000L)
        assertEquals(TimedSetPhase.WORK, skipped.state.phase)
        assertEquals("25s", skipped.state.formattedSeconds())
        assertEquals(TimedSetCue.FINAL, skipped.cue)
    }

    @Test
    fun `manual pause on Tonal is preserved while weight stays engaged`() {
        val controller = TimedSetController(defaultCountInSeconds = 8)
        controller.syncContext("on-tonal-manual-pause", targetSeconds = 30, isOffTonal = false, blocked = false)

        controller.tick(nowMs = 1_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        val paused = controller.startOrToggle(nowMs = 6_000L)
        assertEquals(TimedSetPhase.PAUSED, paused.state.phase)
        assertEquals("25s", paused.state.formattedSeconds())

        // Subsequent ticks while weight is still engaged must NOT auto-resume
        val stillPaused = controller.tick(nowMs = 7_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.PAUSED, stillPaused.state.phase)
        assertEquals("25s", stillPaused.state.formattedSeconds())

        // Explicit resume restarts work countdown
        val resumed = controller.startOrToggle(nowMs = 8_000L)
        assertEquals(TimedSetPhase.WORK, resumed.state.phase)
        assertEquals("25s", resumed.state.formattedSeconds())
    }

    @Test
    fun `connected engaged weight tick clears manualStartedOnTonal so later disengage pauses`() {
        val controller = TimedSetController(defaultCountInSeconds = 8)
        controller.syncContext("on-tonal-manual-start", targetSeconds = 30, isOffTonal = false, blocked = false)

        val started = controller.startOrToggle(nowMs = 1_000L)
        assertEquals(TimedSetPhase.WORK, started.state.phase)

        // Real connected engaged weight arrives during WORK -> clears manual-start override
        val engaged = controller.tick(nowMs = 4_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.WORK, engaged.state.phase)
        assertEquals("27s", engaged.state.formattedSeconds())

        // Subsequent weight disengage automatically pauses
        val paused = controller.tick(nowMs = 6_000L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.PAUSED, paused.state.phase)
        assertEquals("25s", paused.state.formattedSeconds())
    }

    @Test
    fun `late completion tick records workDeadlineMs as completedAtMs`() {
        val controller = TimedSetController(defaultCountInSeconds = 8)
        controller.syncContext("late-tick", targetSeconds = 30, isOffTonal = false, blocked = false)

        controller.tick(nowMs = 1_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        // Deadline is 31_000L; tick arrives 40s late at 71_000L
        val done = controller.tick(nowMs = 71_000L, weightEnabled = false, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.COMPLETED, done.state.phase)
        assertEquals(31_000L, done.workCompletedAtMs)
        assertEquals(31_000L, controller.completedTimestampMs())
    }

    @Test
    fun `pause arriving after workDeadlineMs completes expired work instead of sticking at 1s`() {
        val controller = TimedSetController(defaultCountInSeconds = 8)
        controller.syncContext("expired-pause", targetSeconds = 30, isOffTonal = false, blocked = false)

        controller.tick(nowMs = 1_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        // Deadline is 31_000L; Pause arrives at 31_001L before the next tick
        val result = controller.startOrToggle(nowMs = 31_001L)
        assertEquals(TimedSetPhase.COMPLETED, result.state.phase)
        assertEquals("0s", result.state.formattedSeconds())
        assertEquals(TimedSetCue.FINAL, result.cue)
        assertEquals(31_000L, result.workCompletedAtMs)

        // Subsequent engaged ticks stay COMPLETED (never stuck in PAUSED at 1s)
        val afterTick = controller.tick(nowMs = 32_000L, weightEnabled = true, hardwareConnected = true, resting = false, blocked = false)
        assertEquals(TimedSetPhase.COMPLETED, afterTick.state.phase)
        assertEquals("0s", afterTick.state.formattedSeconds())
    }
}
