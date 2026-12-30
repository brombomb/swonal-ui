package com.swonal.kiosk.ui.history

import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.db.history.HistoryEditResult
import com.swonal.kiosk.db.history.HistoryEditStatus
import com.swonal.kiosk.db.history.HistoryUndo
import com.swonal.kiosk.engine.deleteHistorySet
import com.swonal.kiosk.engine.deleteHistoryWorkout
import com.swonal.kiosk.engine.editHistorySet
import com.swonal.kiosk.engine.undoHistoryEdit
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs the History edits the dialogs confirm (design §13) through the repository's engine, which
 * refuses the workout in progress, then offers Undo for [HistoryEditRules.UNDO_MS] in [undoBar].
 * [onChanged] re-renders the screen so totals and PR badges are read again, closing the page of a
 * workout that is gone (given its id).
 */
internal class HistoryEditor(
    private val repo: SwonalRepository,
    private val undoBar: HistoryUndoBar,
    private val message: (String) -> Unit,
    private val onChanged: (closeWorkout: String?) -> Unit
) {
    /** Runs the request in [result] (from [HistoryModalDialog.confirm]). */
    fun handle(scope: CoroutineScope, result: Bundle) {
        val kind = result.getString(KEY_KIND)?.let { k -> HistoryEditKind.values().firstOrNull { it.name == k } } ?: return
        val id = result.getString(KEY_ID) ?: return
        if (refusedWhileLocked()) return
        scope.launch {
            // The write and the repository refresh finish even if History closes meanwhile.
            val outcome = runToCompletion(
                op = { runCatchingNotCancelled { perform(kind, id, result) } },
                changed = { it?.status == HistoryEditStatus.DONE },
                refresh = { repo.refreshAfterHistoryEdit() }
            ) ?: return@launch message("Couldn't save the change.")
            afterChange(scope, kind, id, outcome)
        }
    }

    private suspend fun perform(kind: HistoryEditKind, id: String, result: Bundle): HistoryEditResult {
        val engine = repo.localEngine
        return when (kind) {
            HistoryEditKind.EDIT_SET -> engine.editHistorySet(
                id,
                if (result.containsKey(KEY_WEIGHT_LB)) result.getDouble(KEY_WEIGHT_LB) else null,
                if (result.containsKey(KEY_REPS)) result.getInt(KEY_REPS) else null
            )
            HistoryEditKind.DELETE_SET -> engine.deleteHistorySet(id)
            HistoryEditKind.DELETE_WORKOUT -> engine.deleteHistoryWorkout(id)
        }
    }

    private fun afterChange(scope: CoroutineScope, kind: HistoryEditKind, id: String, outcome: HistoryEditResult) {
        val refusal = HistoryEditRules.refusalMessage(outcome.status, undo = false)
        onChanged(if (HistoryEditRules.closesWorkout(kind, outcome.status)) id else null)
        if (refusal != null) {
            message(refusal)
            return
        }
        val undo = outcome.undo ?: return
        undoBar.show(HistoryEditRules.doneMessage(kind)) { undo(scope, undo) }
    }

    private fun undo(scope: CoroutineScope, undo: HistoryUndo) {
        if (refusedWhileLocked()) return
        scope.launch {
            val status = runToCompletion(
                op = { runCatchingNotCancelled { repo.localEngine.undoHistoryEdit(undo) } },
                changed = { it == HistoryEditStatus.DONE },
                refresh = { repo.refreshAfterHistoryEdit() }
            ) ?: return@launch message("Couldn't undo the change.")
            onChanged(null)
            message(HistoryEditRules.refusalMessage(status, undo = true) ?: "Undone")
        }
    }

    private fun refusedWhileLocked(): Boolean {
        if (!repo.uiStateFlow.value.authRequired) return false
        message("Unlock the kiosk to edit history.")
        return true
    }

    private suspend fun <T> runCatchingNotCancelled(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        const val REQUEST_KEY = "history_edit_request"
        const val KEY_KIND = "kind"
        const val KEY_ID = "id"
        const val KEY_WEIGHT_LB = "weight_lb"
        const val KEY_REPS = "reps"
    }
}

/**
 * Runs [op], then [refresh] when [changed] says it changed something, to the end even if the caller
 * is cancelled meanwhile (History closed while the write ran): a committed change always refreshes
 * the repository. A cancelled caller then gets its cancellation, not the result.
 */
internal suspend fun <R> runToCompletion(op: suspend () -> R, changed: (R) -> Boolean, refresh: suspend () -> Unit): R =
    withContext(NonCancellable) {
        val result = op()
        if (changed(result)) {
            try {
                refresh()
            } catch (_: Exception) {
                // The change is saved; the next refresh reads it.
            }
        }
        result
    }.also { currentCoroutineContext().ensureActive() }

/** A bar along the bottom of the History screen: what just changed, and an Undo button for a few seconds. */
internal class HistoryUndoBar(context: Context, palette: SwonalPalette, private val dp: (Int) -> Int) {
    private val label = TextView(context).apply {
        textSize = 16f
        typeface = SwonalFonts.sansBold(context)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    private val undoButton = TextView(context).apply {
        text = "UNDO"
        textSize = 15f
        gravity = Gravity.CENTER
        typeface = SwonalFonts.sansExtraBold(context)
        setPadding(dp(24), 0, dp(24), 0)
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(56))
    }
    private val hideRunnable = Runnable { hide() }

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(dp(24), dp(10), dp(16), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        addView(label)
        addView(undoButton)
    }

    init {
        applyPalette(palette)
    }

    /**
     * Colors the bar with [palette] and sets its typefaces in the font the screens show (again when the
     * theme or its held font changes while History is open).
     */
    fun applyPalette(palette: SwonalPalette) {
        val density = view.resources.displayMetrics.density
        label.typeface = SwonalFonts.sansBold(view.context)
        undoButton.typeface = SwonalFonts.sansExtraBold(view.context)
        label.setTextColor(palette.textPrimary)
        undoButton.setTextColor(palette.accentTextColor)
        undoButton.background = palette.accentPillDrawable(density, 12f)
        view.background = palette.surfaceCardDrawable(density)
    }

    /** Shows [text] with Undo for [HistoryEditRules.UNDO_MS]; a later change replaces it. */
    fun show(text: String, onUndo: () -> Unit) {
        view.removeCallbacks(hideRunnable)
        label.text = text
        undoButton.setOnClickListener {
            hide()
            onUndo()
        }
        view.visibility = View.VISIBLE
        view.postDelayed(hideRunnable, HistoryEditRules.UNDO_MS)
    }

    fun hide() {
        view.removeCallbacks(hideRunnable)
        undoButton.setOnClickListener(null)
        view.visibility = View.GONE
    }
}
