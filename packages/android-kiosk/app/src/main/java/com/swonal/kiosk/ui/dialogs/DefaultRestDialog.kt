package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.RestTimerSettings

/**
 * Picker for the active profile's Default Rest: the rest after a Free Lift set and for new
 * routine-builder blocks. Quick choices, or exact seconds on the shared keypad.
 */
class DefaultRestDialog : NumericKeypadDialog() {

    private var currentSec: Int = RestTimerSettings.DEFAULT_SECONDS

    override val headerTitle: String = "Default Rest"
    override val unitLabel: String = "SEC"
    // The shared keypad shows no range error: a longer value is saved as the maximum, so say so.
    override val rangeHint: String =
        "0 – ${RestTimerSettings.MAX_SECONDS} seconds  •  0 = no rest  •  more is saved as ${RestTimerSettings.MAX_SECONDS}"
    override val submitLabel: String = "Set Rest"
    override val presets: List<Preset> = RestTimerSettings.QUICK_CHOICES_SECONDS.map { sec ->
        Preset(if (sec == 0) "None" else "$sec s", sec.toDouble())
    }
    override val presetColumns: Int = 4
    override val maxDigits: Int = 3

    override fun prepare() {
        currentSec = repo.uiStateFlow.value.restTimerPrefs.defaultSec
    }

    override fun initialDraft(): String = currentSec.toString()

    override fun isPresetActive(preset: Preset): Boolean = preset.value.toInt() == currentSec

    override fun onValueChosen(value: Double): Boolean {
        repo.setDefaultRestSec(value.toInt())
        return true
    }
}
