package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

/**
 * A number keypad opened from Settings ([AppSettingsDialog]). Safety: it covers WEIGHT OFF together with
 * Settings, so as soon as either telemetry stream reports weight engaged (or weight is already engaged when it
 * starts) it closes itself and Settings.
 */
abstract class SettingsKeypadDialog : NumericKeypadDialog() {

    override val dismissOnWeightEngaged: Boolean = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.telemetryFlow.collect { if (it.weightEnabled || repo.isWeightCurrentlyEngaged()) closeWithSettings() } }
                launch { repo.localDaemon.localTelemetry.collect { if (it.weightEnabled || repo.isWeightCurrentlyEngaged()) closeWithSettings() } }
                if (repo.isWeightCurrentlyEngaged()) closeWithSettings()
            }
        }
    }

    /** Closes this picker and Settings under it (shown in the same fragment manager), so WEIGHT OFF is exposed. */
    private fun closeWithSettings() {
        if (!isAdded || isRemoving) return
        val fm = parentFragmentManager
        dismissAllowingStateLoss()
        fm.fragments.filterIsInstance<AppSettingsDialog>()
            .filter { it.isAdded && !it.isRemoving }
            .forEach { it.dismissAllowingStateLoss() }
    }
}
