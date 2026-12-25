package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.TelemetryFrame
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class WeightKeypadSafetyTest {

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `weight keypad stays open while weight is off and dismisses when either telemetry stream engages`() = runTest {
        val telemetry = MutableSharedFlow<TelemetryFrame>()
        val localTelemetry = MutableSharedFlow<TelemetryFrame>()
        var engaged = false
        var dismissed = 0

        val job = launch {
            dismissWhenWeightEngages(
                telemetry = telemetry,
                localTelemetry = localTelemetry,
                isEngaged = { engaged },
                dismiss = { dismissed++ }
            )
        }
        runCurrent()
        assertEquals(0, dismissed)

        // Weight-off frames on both streams leave the keypad and its typed draft open.
        telemetry.emit(TelemetryFrame(weightEnabled = false, targetWeightLb = 50.0))
        localTelemetry.emit(TelemetryFrame(weightEnabled = false, targetWeightLb = 50.0))
        runCurrent()
        assertEquals(0, dismissed)

        // Engagement on the repository telemetry stream dismisses it.
        engaged = true
        telemetry.emit(TelemetryFrame(weightEnabled = true, targetWeightLb = 50.0))
        runCurrent()
        assertEquals(1, dismissed)
        job.cancel()

        // Engagement on the local daemon stream also dismisses it.
        dismissed = 0
        engaged = false
        val localJob = launch {
            dismissWhenWeightEngages(
                telemetry = telemetry,
                localTelemetry = localTelemetry,
                isEngaged = { engaged },
                dismiss = { dismissed++ }
            )
        }
        runCurrent()
        localTelemetry.emit(TelemetryFrame(weightEnabled = true, targetWeightLb = 50.0))
        runCurrent()
        assertEquals(1, dismissed)
        localJob.cancel()

        // Even a frame with weightEnabled=false dismisses if isWeightCurrentlyEngaged() reports engaged.
        dismissed = 0
        engaged = true
        val initialJob = launch {
            dismissWhenWeightEngages(
                telemetry = telemetry,
                localTelemetry = localTelemetry,
                isEngaged = { engaged },
                dismiss = { dismissed++ }
            )
        }
        runCurrent()
        assertEquals(1, dismissed)
        initialJob.cancel()
    }

    @Test
    fun `WeightKeypadDialog observes both telemetry streams with repeatOnLifecycle and dismisses on engage`() {
        val src = File("src/main/java/com/swonal/kiosk/ui/dialogs/WeightKeypadDialog.kt")
            .readText()
            .replace("\r\n", "\n")
        assertTrue("viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED)" in src)
        assertTrue("repo.telemetryFlow" in src)
        assertTrue("repo.localDaemon.localTelemetry" in src)
        assertTrue("repo.isWeightCurrentlyEngaged()" in src)
        assertTrue("dismissAllowingStateLoss()" in src)
    }

    @Test
    fun `SAFETY WeightKeypadDialog halves a bar total as typed and has the repository check the move is still one`() {
        val src = File("src/main/java/com/swonal/kiosk/ui/dialogs/WeightKeypadDialog.kt")
            .readText()
            .replace("\r\n", "\n")
        // The move as the keypad opened decides how the number reads (total or per arm) ...
        assertTrue("barTotal = ui.activeBarMove" in src)
        assertTrue("BarWeight.perArmFromShown(value, activeUnit, barTotal, repo.uiStateFlow.value.weightLimits)" in src)
        // ... and repo.enterWeight sends nothing if the move changed since (BarTotalRepositoryTest covers that side).
        assertTrue("typedAsBarTotal = barTotal" in src)
        assertTrue("forLifterId = openedFor" in src)
        // The range and presets are the bar's on a bar move: twice the motor's per-cable range (200 lb total
        // on a Tonal 1, 250 on a Tonal 2).
        assertTrue("BarWeight.shownLimits(limits, barTotal)" in src)
    }
}
