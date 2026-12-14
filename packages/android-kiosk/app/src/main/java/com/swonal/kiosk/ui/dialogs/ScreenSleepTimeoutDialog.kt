package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import com.swonal.kiosk.util.ScreenSleepPolicy

/**
 * Keypad for Settings' "Sleep screen after inactivity": quick choices, or any whole number of minutes
 * (0 = Off; more than [ScreenSleepPolicy.MAX_TIMEOUT_MINUTES] is saved as the maximum). Saves the
 * device-local pref, then posts [RESULT_KEY] so Settings refreshes its row. Reads the pref in [prepare],
 * so it needs no arguments to be recreated.
 */
class ScreenSleepTimeoutDialog : SettingsKeypadDialog() {

    private var currentMinutes: Int = 0

    override val headerTitle: String = "Sleep Screen After Inactivity"
    override val unitLabel: String = "MIN"
    override val rangeHint: String = ScreenSleepPolicy.RANGE_HINT
    override val submitLabel: String = "Set Sleep Timer"
    override val presets: List<Preset> = ScreenSleepPolicy.QUICK_CHOICES_MINUTES.map { m ->
        Preset(if (m == 0) "Off" else "$m", m.toDouble())
    }
    override val presetColumns: Int = 4
    override val presetHeightDp: Int = 48
    override val maxDigits: Int = 3

    override fun prepare() {
        currentMinutes = app.prefs.screenSleepTimeoutMinutes
    }

    override fun initialDraft(): String = currentMinutes.toString()

    override fun isPresetActive(preset: Preset): Boolean = preset.value.toInt() == currentMinutes

    override fun onValueChosen(value: Double): Boolean {
        val minutes = ScreenSleepPolicy.chooseTimeout(value) ?: return false
        app.prefs.screenSleepTimeoutMinutes = minutes
        parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle())
        return true
    }

    companion object {
        const val TAG = "screen_sleep_timeout"
        const val RESULT_KEY = "screen_sleep_timeout_set"
    }
}
