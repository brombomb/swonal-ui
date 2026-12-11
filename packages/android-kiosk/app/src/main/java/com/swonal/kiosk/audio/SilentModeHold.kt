package com.swonal.kiosk.audio

import com.swonal.kiosk.net.KioskUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps Silent Mode's hold on the Tonal's DEVICE volume in step with the kiosk state: on while
 * [KioskUiState.silentModeActive] (the active lifter, or a Work-In partner, has Silent Mode on), off otherwise.
 *
 * Run in a process-lifetime scope on the main thread, not under an activity's lifecycle: the hold is a side
 * effect on the Tonal's volume, not UI, so a Companion lifter switch applies or releases it whatever screen
 * (another kiosk activity, or the stock Tonal UI) is in front.
 */
internal fun CoroutineScope.followSilentMode(states: Flow<KioskUiState>, setHold: (Boolean) -> Unit): Job =
    launch {
        states
            .map { it.silentModeActive }
            .distinctUntilChanged()
            .collect { setHold(it) }
    }
