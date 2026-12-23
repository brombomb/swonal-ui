package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Exact target weight keypad dialog matching `KioskView.tsx`:
 * - Supports decimal `.` entry in KG mode (`0.5 kg` increments) and a range hint: the daemon's
 *   configured weight range ([WeightLimits]; `5–100 LB` / `2.5–45.5 KG` until it reports one)
 * - 6 quick presets for the unit and machine ([KeypadPresets]); those above the top of that range stay in the grid but can't be picked
 * - On a Smart Bar move ([BarWeight]) the value is the bar total ("LB TOTAL", range twice the per-arm one) and
 *   the motor gets half. The keypad reads the value the way it was opened: if the move becomes or stops being a
 *   bar move while it is open, the value is not sent.
 */
class WeightKeypadDialog : NumericKeypadDialog() {

    private var activeUnit: String = "LB"
    private var isKg: Boolean = false
    private var limits: WeightLimits = WeightLimits.MACHINE_DEFAULT
    private var machineModel: String? = null
    /** The lifter shown as the keypad opened: its unit is theirs, and its weight is set for them only. */
    private var openedFor: String? = null
    /** The move was a bar move when the keypad opened: the value typed is the bar total. */
    private var barTotal: Boolean = false

    override val headerTitle: String
        get() = "Set Target Weight (${BarWeight.unitLabel(activeUnit, barTotal)})"
    override val unitLabel: String
        get() = BarWeight.unitLabel(activeUnit, barTotal)
    override val rangeHint: String
        get() = "Valid range: " + BarWeight.shownLimits(limits, barTotal).rangeLabel(activeUnit, " – ") +
            (if (barTotal) " total, half on each arm" else "") + if (isKg) " (0.5 KG steps)" else ""
    override val submitLabel: String = "Set Weight"
    override val presets: List<Preset>
        get() = KeypadPresets.weights(activeUnit, machineModel, barTotal).map { Preset("$it", it.toDouble()) }
    override val allowDecimal: Boolean
        get() = isKg

    override fun prepare() {
        val ui = repo.uiStateFlow.value
        activeUnit = ui.activeUnit
        isKg = Units.isKg(activeUnit)
        limits = ui.weightLimits
        machineModel = ui.machineModel
        openedFor = ui.activeUser?.id
        barTotal = ui.activeBarMove
    }

    override fun initialDraft(): String =
        Units.formatDialWeightString(BarWeight.shownLb(repo.telemetryFlow.value.targetWeightLb, barTotal), activeUnit, exact = false)

    /** Presets above the daemon's live cap (twice it on a bar move) stay in the grid but can't be picked. */
    override fun isPresetEnabled(preset: Preset): Boolean =
        BarWeight.shownLimits(repo.uiStateFlow.value.weightLimits, barTotal).fitsMax(preset.value, activeUnit)

    /**
     * Set for the lifter the keypad opened for only (`repo.enterWeight`'s forLifterId): with another lifter shown now
     * nothing is sent, and it closes. Stays open while a switched-to lifter's weight still loads (`repo.enterWeight`
     * answers false), but only for a number typed, to set again in a moment. A preset, or the draft it opened on (the
     * dial then, which can be the previous lifter's load), closes it as before: left open, the next tap would send it.
     */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repo.uiStateFlow.collect { ui ->
                        if (ui.weightLimits != limits || ui.machineModel != machineModel) {
                            limits = ui.weightLimits
                            machineModel = ui.machineModel
                            refreshPresets()
                        }
                    }
                }
                dismissWhenWeightEngages(
                    telemetry = repo.telemetryFlow,
                    localTelemetry = repo.localDaemon.localTelemetry,
                    isEngaged = { repo.isWeightCurrentlyEngaged() },
                    dismiss = ::dismissForWeight
                )
            }
        }
    }

    private fun dismissForWeight() {
        if (!isAdded || isRemoving) return
        dismissAllowingStateLoss()
    }

    override fun onValueChosen(value: Double): Boolean {
        if (value <= 0.0) return false
        // A bar total is halved here, as typed; [enterWeight] sends nothing if the move stopped (or started) being a
        // bar move since the keypad opened ([barTotal]): the number would load twice or half what was meant.
        val set = repo.enterWeight(
            BarWeight.perArmFromShown(value, activeUnit, barTotal, repo.uiStateFlow.value.weightLimits),
            forLifterId = openedFor,
            typedAsBarTotal = barTotal
        )
        return closesOn(value, set, sameLifter = repo.uiStateFlow.value.activeUser?.id == openedFor)
    }
}

/**
 * Observes both telemetry streams while a keypad dialog is open and calls [dismiss] as soon as
 * either reports weight engaged (or [isEngaged] is already true), keeping the dialog and its draft
 * open while weight remains off.
 */
internal suspend fun dismissWhenWeightEngages(
    telemetry: Flow<TelemetryFrame>,
    localTelemetry: Flow<TelemetryFrame>,
    isEngaged: () -> Boolean,
    dismiss: () -> Unit
) = coroutineScope {
    val check: (TelemetryFrame) -> Unit = { frame ->
        if (frame.weightEnabled || isEngaged()) dismiss()
    }
    launch { telemetry.collect { check(it) } }
    launch { localTelemetry.collect { check(it) } }
    if (isEngaged()) dismiss()
}
