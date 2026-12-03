package com.swonal.kiosk.ui.dialogs

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge

/** How often an open "No reps counted" dialog checks whether it may stay open ([guardRepPrompt]). */
internal const val REP_PROMPT_CHECK_MS = 250L

/**
 * Keeps the "No reps counted" dialog (it covers WEIGHT OFF) from staying open once it may not
 * ([com.swonal.kiosk.net.SwonalRepository.repPromptMayStayOpen]): checks at once, every
 * [intervalMs] and on every frame of [frames], and calls [close] once on the first check that
 * fails, then returns. Runs from the dialog's onStart until its onStop, so it doesn't depend on a
 * one-shot effect the Activity may have missed while stopped.
 */
internal suspend fun guardRepPrompt(
    mayStayOpen: () -> Boolean,
    frames: List<Flow<Any?>>,
    close: () -> Unit,
    intervalMs: Long = REP_PROMPT_CHECK_MS
) {
    val ticks = flow {
        while (true) {
            emit(Unit)
            delay(intervalMs)
        }
    }
    merge(ticks, *frames.toTypedArray()).first { !mayStayOpen() }
    close()
}
