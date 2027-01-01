package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.RepAdjustPolicy
import com.swonal.kiosk.model.SetRepsPolicy
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.launch

/**
 * Compact tap-to-adjust rep dialog opened from COMPLETED REPS while weight is off.
 *
 * Hardware safety invariant: [dismissOnWeightEngaged] is true, so [BaseSwonalDialog] immediately
 * dismisses this dialog if weight engages on either [com.swonal.kiosk.net.SwonalRepository.telemetryFlow]
 * or [com.swonal.kiosk.net.LocalDaemonFailSafeClient.localTelemetry], keeping WEIGHT OFF unobstructed.
 */
class RepAdjustDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 340
    override val dismissOnWeightEngaged: Boolean = true

    private lateinit var countText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var minusButton: TextView
    private lateinit var plusButton: TextView
    private val presetButtons = ArrayList<Pair<Int, TextView>>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        val d = resources.displayMetrics.density
        val root = createCardRoot(20)
        root.addView(createDialogHeader("Adjust Reps"))

        subtitleText = TextView(requireContext()).apply {
            textSize = 12f
            typeface = SwonalFonts.sansBold(requireContext())
            setTextColor(p.textMuted)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        root.addView(subtitleText)

        // Primary stepper row: −1 | Count | +1
        val stepperRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        minusButton = makePillButton("−1", mono = true) {
            if (!repo.isWeightCurrentlyEngaged()) repo.adjustSetReps(-1)
        }.apply {
            textSize = 22f
            contentDescription = "Remove a rep from this set"
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(56))
        }
        stepperRow.addView(minusButton)

        countText = TextView(requireContext()).apply {
            textSize = 44f
            typeface = SwonalFonts.monoExtraBold(requireContext())
            fontFeatureSettings = "tnum"
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        stepperRow.addView(countText)

        plusButton = makePillButton("+1", mono = true) {
            if (!repo.isWeightCurrentlyEngaged()) repo.adjustSetReps(+1)
        }.apply {
            textSize = 22f
            contentDescription = "Add a rep to this set"
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(56))
        }
        stepperRow.addView(plusButton)
        root.addView(stepperRow)

        // Quick direct-tap presets row
        val targetReps = repo.uiStateFlow.value.currentStep?.targetReps
        val presets = quickPresets(targetReps)
        presetButtons.clear()
        val presetRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        presets.forEachIndexed { idx, value ->
            val btn = makePillButton(value.toString(), mono = true) {
                if (repo.isWeightCurrentlyEngaged()) return@makePillButton
                val delta = value - repo.setRepCountFlow.value
                if (delta != 0) repo.adjustSetReps(delta)
            }.apply {
                textSize = 15f
                contentDescription = "Set completed reps to $value"
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    if (idx < presets.lastIndex) marginEnd = dp(6)
                }
            }
            presetButtons.add(value to btn)
            presetRow.addView(btn)
        }
        root.addView(presetRow)

        root.addView(makeAccentButton("Done") { dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        })

        renderState()
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.setRepCountFlow.collect { renderState() } }
                launch { repo.setRepAdjustmentFlow.collect { renderState() } }
                launch { repo.setRepReleaseLogPendingFlow.collect { renderState() } }
                launch { repo.uiStateFlow.collect { renderState() } }
            }
        }
    }

    private fun renderState() {
        if (!isAdded || !::countText.isInitialized) return
        val ui = repo.uiStateFlow.value
        val reps = repo.setRepCountFlow.value
        val adjustment = repo.setRepAdjustmentFlow.value
        val releasePending = repo.setRepReleaseLogPendingFlow.value
        val canEdit = RepAdjustPolicy.canOpenDialog(
            locked = ui.authRequired || ui.authChecking,
            weightOn = repo.isWeightCurrentlyEngaged(),
            releaseLogPending = releasePending
        )
        val target = ui.currentStep?.targetReps
        countText.text = if (target != null && ui.currentStep?.targetSeconds == null) {
            "$reps / $target"
        } else {
            reps.toString()
        }
        subtitleText.text = RepAdjustPolicy.label(adjustment)

        val p = palette
        val d = resources.displayMetrics.density
        val minusEnabled = canEdit && reps > 0
        val plusEnabled = canEdit && reps < SetRepsPolicy.MAX_REPS
        minusButton.isEnabled = minusEnabled
        minusButton.setTextColor(if (minusEnabled) p.textPrimary else ColorMath.withAlpha(p.textMuted, 0.45f))
        plusButton.isEnabled = plusEnabled
        plusButton.setTextColor(if (plusEnabled) p.textPrimary else ColorMath.withAlpha(p.textMuted, 0.45f))

        for ((value, btn) in presetButtons) {
            val selected = reps == value
            btn.isEnabled = canEdit
            btn.background = if (selected) {
                p.accentPillDrawable(d, 10f)
            } else {
                p.elevatedPillDrawable(d, 10f)
            }
            btn.setTextColor(
                when {
                    !canEdit -> ColorMath.withAlpha(p.textMuted, 0.45f)
                    selected -> p.accentTextColor
                    else -> p.textPrimary
                }
            )
        }
    }

    companion object {
        const val TAG = "rep_adjust"

        fun newInstance(): RepAdjustDialog = RepAdjustDialog()

        /** Direct-tap preset rep counts; includes [targetReps] when set and within 1..MAX_REPS. */
        fun quickPresets(targetReps: Int?): List<Int> {
            val base = ArrayList<Int>(6)
            base.add(5)
            base.add(8)
            base.add(10)
            base.add(12)
            base.add(15)
            if (targetReps != null && targetReps in 1..SetRepsPolicy.MAX_REPS && targetReps !in base) {
                // Replace the closest default preset so the row stays compact (5 items).
                var closestIdx = 0
                var bestDist = Int.MAX_VALUE
                for (i in base.indices) {
                    val dist = kotlin.math.abs(base[i] - targetReps)
                    if (dist < bestDist) {
                        bestDist = dist
                        closestIdx = i
                    }
                }
                base[closestIdx] = targetReps
                base.sort()
            }
            return base
        }
    }
}
