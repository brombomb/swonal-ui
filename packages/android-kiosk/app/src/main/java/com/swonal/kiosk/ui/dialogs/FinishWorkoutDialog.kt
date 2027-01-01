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
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback
import kotlinx.coroutines.launch

/**
 * Interstitial dialog opened when tapping Finish during an active workout:
 * - Save Workout (finish and save to history)
 * - Resume Later (pause progress and return to idle with Resume Workout banner)
 * - Discard Workout (soft-delete session without saving to history/streaks)
 * - Keep Lifting (dismiss and stay in the workout)
 *
 * Inherits [BaseSwonalDialog.dismissOnWeightEngaged] = true so it checks
 * [com.swonal.kiosk.net.SwonalRepository.isWeightCurrentlyEngaged] and observes both
 * telemetryFlow and localDaemon.localTelemetry, auto-dismissing immediately if weight engages.
 */
class FinishWorkoutDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 460
    override val dismissOnWeightEngaged: Boolean = true

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val args = requireArguments()
        val workoutName = args.getString(ARG_WORKOUT_NAME).orEmpty().ifBlank { "Free Lift" }
        val progressText = args.getString(ARG_PROGRESS_TEXT).orEmpty()
        val p = palette
        val d = resources.displayMetrics.density

        val root = createCardRoot(24)
        root.addView(createDialogHeader("Finish Workout?"))

        val subtitle = if (progressText.isNotBlank()) "$workoutName • $progressText" else workoutName
        root.addView(TextView(requireContext()).apply {
            text = subtitle
            textSize = 14f
            typeface = SwonalFonts.sansBold(requireContext())
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        })

        // 1. Save Workout (primary accent)
        root.addView(
            makeOptionButton(
                title = "Save Workout",
                description = "Finish and save this session to your workout history",
                titleColor = p.accentTextColor,
                descColor = p.accentTextColor,
                descAlpha = 0.82f,
                bg = p.accentPillDrawable(d, 16f)
            ) {
                if (repo.isWeightCurrentlyEngaged()) {
                    dismissAllowingStateLoss()
                    return@makeOptionButton
                }
                repo.finishWorkout()
                dismissAllowingStateLoss()
            }
        )

        // 2. Resume Later (elevated secondary)
        root.addView(
            makeOptionButton(
                title = "Resume Later",
                description = "Pause progress and pick up at this exact set later",
                titleColor = p.textPrimary,
                descColor = p.textMuted,
                descAlpha = 1f,
                bg = p.elevatedPillDrawable(d, 16f)
            ) {
                if (repo.isWeightCurrentlyEngaged()) {
                    dismissAllowingStateLoss()
                    return@makeOptionButton
                }
                repo.pauseWorkout()
                dismissAllowingStateLoss()
            }
        )

        // 3. Discard Workout (destructive)
        root.addView(
            makeOptionButton(
                title = "Discard Workout",
                description = "Drop this session without saving to history or streaks",
                titleColor = p.criticalText,
                descColor = p.criticalText,
                descAlpha = 0.85f,
                bg = p.criticalBannerDrawable(d, 16f, interactive = true)
            ) {
                if (repo.isWeightCurrentlyEngaged()) {
                    dismissAllowingStateLoss()
                    return@makeOptionButton
                }
                repo.discardWorkout()
                dismissAllowingStateLoss()
            }
        )

        // Cancel / Keep Lifting
        val keepLiftingBtn = TextView(requireContext()).apply {
            text = "Keep Lifting"
            textSize = 15f
            typeface = SwonalFonts.sansBold(requireContext())
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            background = p.elevatedPillDrawable(d, 14f)
            isClickable = true
            isFocusable = true
            setOnClickListener { dismiss() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(52)
            ).apply { topMargin = dp(6) }
        }.also { PressFeedback.attachSingle(it) }
        root.addView(keepLiftingBtn)

        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val expectedSessionId = arguments?.getString(ARG_SESSION_ID) ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                repo.uiStateFlow.collect { ui ->
                    if (ui.sessionState.activeSessionId != expectedSessionId && isAdded && !isRemoving) {
                        dismissAllowingStateLoss()
                    }
                }
            }
        }
    }

    private fun makeOptionButton(
        title: String,
        description: String,
        titleColor: Int,
        descColor: Int,
        descAlpha: Float,
        bg: android.graphics.drawable.Drawable,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(18), dp(14), dp(18), dp(14))
            minimumHeight = dp(64)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }

            addView(TextView(requireContext()).apply {
                text = title
                textSize = 16f
                typeface = SwonalFonts.sansBlack(requireContext())
                setTextColor(titleColor)
            })
            addView(TextView(requireContext()).apply {
                text = description
                textSize = 12f
                typeface = SwonalFonts.sansRegular(requireContext())
                setTextColor(descColor)
                alpha = descAlpha
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            })
        }.also { PressFeedback.attachSingle(it) }
    }

    companion object {
        const val TAG = "finish_workout_interstitial"
        private const val ARG_SESSION_ID = "session_id"
        private const val ARG_WORKOUT_NAME = "workout_name"
        private const val ARG_PROGRESS_TEXT = "progress_text"

        fun newInstance(
            sessionId: String,
            workoutName: String,
            progressText: String
        ): FinishWorkoutDialog = FinishWorkoutDialog().apply {
            arguments = Bundle().apply {
                putString(ARG_SESSION_ID, sessionId)
                putString(ARG_WORKOUT_NAME, workoutName)
                putString(ARG_PROGRESS_TEXT, progressText)
            }
        }
    }
}
