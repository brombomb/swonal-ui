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

/** What the lifter is told when the "No reps counted" dialog closes for safety: its count isn't logged. */
internal const val REP_PROMPT_CLOSED_NOTICE = "The set ended or the weight may be on. Nothing was logged from the rep prompt."

/**
 * The dialog's own safety close: closes its prompt ([closePrompt], so its count isn't logged), then,
 * if the dialog is still shown ([stillShown]), tells the lifter ([notify]) before it is dismissed
 * ([dismiss]). The Activity's close of the same prompt then finds no dialog and says nothing, so the
 * lifter is told once. A dialog already being dismissed (by the Activity, which told the lifter) is
 * not shown any more, so it says nothing either.
 */
internal fun closeRepPromptForSafety(closePrompt: () -> Unit, stillShown: Boolean, notify: () -> Unit, dismiss: () -> Unit) {
    closePrompt()
    if (stillShown) notify()
    dismiss()
}
