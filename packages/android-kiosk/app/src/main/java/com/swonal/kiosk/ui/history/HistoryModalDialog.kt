package com.swonal.kiosk.ui.history

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.dialogs.BaseSwonalDialog
import kotlinx.coroutines.launch

/**
 * A dialog opened from the History screen (shown in its child fragment manager).
 *
 * Safety: as soon as either telemetry stream reports weight engaged, it closes itself and the
 * History screen under it, so the WEIGHT OFF dial is exposed. Its confirmed request goes back to
 * the History screen as a fragment result ([HistoryEditor.REQUEST_KEY]); the screen listens for it
 * for as long as it is shown, so a result is never left waiting for a later listener.
 */
abstract class HistoryModalDialog : BaseSwonalDialog() {

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.telemetryFlow.collect { if (it.weightEnabled) closeWithHistory() } }
                launch { repo.localDaemon.localTelemetry.collect { if (it.weightEnabled) closeWithHistory() } }
                if (repo.isWeightCurrentlyEngaged()) closeWithHistory()
            }
        }
    }

    /** Closes this dialog and the History screen, even after state is saved. */
    private fun closeWithHistory() {
        if (!isAdded || isRemoving) return
        val history = parentFragment as? DialogFragment
        dismissAllowingStateLoss()
        if (history != null && history.isAdded && !history.isRemoving) history.dismissAllowingStateLoss()
    }

    /** Sends the confirmed request to the History screen and closes. Not while weight is engaged. */
    protected fun confirm(result: Bundle) {
        if (!isAdded || isRemoving) return
        if (repo.isWeightCurrentlyEngaged()) {
            closeWithHistory()
            return
        }
        if (parentFragment is HistoryScreen) parentFragmentManager.setFragmentResult(HistoryEditor.REQUEST_KEY, result)
        dismissAllowingStateLoss()
    }

    protected fun bodyText(value: String): TextView = TextView(requireContext()).apply {
        text = value
        textSize = 15f
        typeface = SwonalFonts.interSemiBold(requireContext())
        setTextColor(palette.textMuted)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(14) }
    }

    /** Cancel and a confirm button, side by side, 56dp tall. */
    protected fun actionRow(confirmLabel: String, destructive: Boolean, onConfirm: () -> Unit): Pair<LinearLayout, TextView> {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) }
        }
        row.addView(makePillButton("Cancel") { dismiss() }.apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { marginEnd = dp(10) }
        })
        val confirmBtn = if (destructive) {
            makePillButton(confirmLabel) { onConfirm() }.apply {
                typeface = SwonalFonts.interExtraBold(requireContext())
                setTextColor(palette.criticalText)
                background = palette.criticalBannerDrawable(resources.displayMetrics.density, 14f, interactive = true)
            }
        } else {
            makeAccentButton(confirmLabel) { onConfirm() }
        }
        confirmBtn.apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f)
        }
        row.addView(confirmBtn)
        return row to confirmBtn
    }
}
