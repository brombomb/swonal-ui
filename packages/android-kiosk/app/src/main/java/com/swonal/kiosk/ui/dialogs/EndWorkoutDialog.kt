package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.model.HeldWorkout
import com.swonal.kiosk.net.KioskUiState
import kotlinx.coroutines.launch

/**
 * How to end the workout shown, or a paused one: pause it to go on later, save it, or keep nothing of it. Keeping
 * nothing is asked once more, as the sets can't be brought back. Closes by itself when that workout is gone, and like
 * every dialog when the weight comes on.
 */
class EndWorkoutDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 380

    private val sessionId: String? get() = arguments?.getString(ARG_SESSION)
    private val heldId: String? get() = arguments?.getString(ARG_HELD)
    private lateinit var root: LinearLayout
    private var confirming = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        root = createCardRoot(20)
        confirming = savedInstanceState?.getBoolean(STATE_CONFIRMING) ?: false
        render()
        return root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CONFIRMING, confirming)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.uiStateFlow.collect { if (isGone(it)) dismissAllowingStateLoss() } }
                launch { repo.heldWorkouts.collect { if (isGone(repo.uiStateFlow.value)) dismissAllowingStateLoss() } }
            }
        }
    }

    private fun held(): HeldWorkout? = repo.heldWorkouts.value.firstOrNull { it.sessionId == heldId }

    private fun isGone(ui: KioskUiState): Boolean =
        ui.authRequired || if (heldId != null) held() == null else ui.sessionState.activeSessionId != sessionId

    private fun render() {
        root.removeAllViews()
        val ui = repo.uiStateFlow.value
        when {
            confirming -> {
                root.addView(createDialogHeader("End without saving?"))
                val whose = if (heldId == null && ui.sessionState.partnerModeEnabled) "Everyone's sets in this workout are" else "Every set in this workout is"
                note("$whose removed. You can't get them back.")
                choice("Go back", accent = true) { confirming = false; render() }
                choice("Don't save it") { drop() }
            }
            heldId != null -> {
                root.addView(createDialogHeader("End ${held()?.name ?: "workout"}?"))
                choice("Keep it paused", accent = true) { dismiss() }
                choice("End and save") { held()?.let { repo.endHeldWorkout(it, save = true) }; dismiss() }
                choice("End without saving") { confirming = true; render() }
            }
            else -> {
                root.addView(createDialogHeader("End this workout?"))
                if (ui.routineSteps.isNotEmpty()) note("You're on set ${ui.currentStepIdx + 1} of ${ui.routineSteps.size}.")
                choice("Keep lifting", accent = true) { dismiss() }
                if (repo.canHoldWorkout(ui)) choice("Pause, finish later") { repo.holdWorkout(sessionId); dismiss() }
                choice("End and save") { repo.finishWorkout(sessionId); dismiss() }
                choice("End without saving") { confirming = true; render() }
            }
        }
    }

    private fun drop() {
        if (heldId != null) held()?.let { repo.endHeldWorkout(it, save = false) } else repo.discardWorkout(sessionId)
        dismiss()
    }

    private fun note(words: String) = root.addView(TextView(requireContext()).apply {
        text = words
        textSize = 14f
        setTextColor(palette.textMuted)
        layoutParams = row(bottom = 12)
    })

    private fun choice(label: String, accent: Boolean = false, onClick: () -> Unit) {
        val button = if (accent) makeAccentButton(label, onClick) else makePillButton(label, onClick = onClick)
        root.addView(button, row(bottom = 8, height = dp(52)))
    }

    private fun row(bottom: Int, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height).apply { bottomMargin = dp(bottom) }

    companion object {
        private const val ARG_SESSION = "session"
        private const val ARG_HELD = "held"
        private const val STATE_CONFIRMING = "confirming"

        fun forShown(ui: KioskUiState) = EndWorkoutDialog().apply {
            arguments = Bundle().apply { putString(ARG_SESSION, ui.sessionState.activeSessionId) }
        }

        fun forHeld(held: HeldWorkout) = EndWorkoutDialog().apply {
            arguments = Bundle().apply { putString(ARG_HELD, held.sessionId) }
        }
    }
}
