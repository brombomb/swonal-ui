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
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.launch

/**
 * First-launch Safety & Liability Acknowledgment dialog (also viewable read-only from Settings).
 *
 * Hardware safety invariant: if weight is engaged or becomes engaged while this dialog is visible
 * (on either UI telemetry or direct local daemon telemetry, e.g. via a physical Smart Handle or
 * Smart Bar button), the dialog dismisses itself immediately without recording acceptance so the
 * on-screen WEIGHT OFF dial is never obstructed.
 */
class SafetyDisclaimerDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 580
    override val dismissOnWeightEngaged: Boolean = false

    private val requireAcceptance: Boolean
        get() = arguments?.getBoolean(ARG_REQUIRE_ACCEPTANCE, true) ?: true

    override val cancelableOnOutside: Boolean
        get() = !requireAcceptance

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        val d = resources.displayMetrics.density
        val root = createCardRoot(22)
        root.addView(
            createDialogHeader(
                titleText = "Safety & Liability Notice",
                showClose = !requireAcceptance
            )
        )

        root.addView(TextView(requireContext()).apply {
            text = "Please read before using Swonal on motorized resistance hardware."
            textSize = 13.5f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        val contentBox = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            background = p.elevatedPillDrawable(d, 14f, interactive = false)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        SECTIONS.forEachIndexed { idx, (heading, body) ->
            contentBox.addView(TextView(requireContext()).apply {
                text = heading
                textSize = 14f
                typeface = SwonalFonts.sansExtraBold(requireContext())
                setTextColor(if (idx == 1) p.criticalText else p.textPrimary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = dp(12)
                    bottomMargin = dp(4)
                }
            })
            contentBox.addView(TextView(requireContext()).apply {
                text = body
                textSize = 13f
                setTextColor(p.textPrimary)
                setLineSpacing(dpf(2.5f), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            })
        }

        root.addView(wrapScrollable(contentBox, 360).apply {
            (layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = dp(16)
        })

        val btnRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Always-reachable emergency WEIGHT OFF control: works even when motor telemetry is
        // stale, disconnected, or unknown, and never records disclaimer acceptance.
        val weightOffBtn = makePillButton("WEIGHT OFF") {
            repo.disableWeight(reportIfUnanswered = true)
            dismissForSafety()
        }.apply {
            textSize = 14f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(p.criticalText)
            background = p.criticalBannerDrawable(d, 12f, interactive = true)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(10)
            }
        }
        btnRow.addView(weightOffBtn)

        val actionBtn = if (requireAcceptance) {
            makeAccentButton("I Understand & Accept") {
                app.prefs.safetyDisclaimerAcceptedVersion =
                    SwonalPreferences.CURRENT_SAFETY_DISCLAIMER_VERSION
                parentFragmentManager.setFragmentResult(RESULT_KEY_ACCEPTED, Bundle.EMPTY)
                dismiss()
            }
        } else {
            makePillButton("Close") { dismiss() }
        }.apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1.6f)
        }
        btnRow.addView(actionBtn)
        root.addView(btnRow)

        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (dismissIfWeightEngaged()) return

        // Hardware safety invariant: observe both UI telemetry and direct local daemon telemetry
        // so emergency WEIGHT OFF is never obstructed even if server telemetry lags behind local.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repo.telemetryFlow.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissIfWeightEngaged(force = true)
                        }
                    }
                }
                launch {
                    repo.localDaemon.localTelemetry.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissIfWeightEngaged(force = true)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        dismissIfWeightEngaged()
    }

    private fun dismissIfWeightEngaged(force: Boolean = false): Boolean {
        if (!force && !repo.isWeightCurrentlyEngaged()) return false
        dismissForSafety()
        return true
    }

    private fun dismissForSafety() {
        if (isAdded) {
            val hasSettingsParent = parentFragmentManager.fragments.any { it is AppSettingsDialog && it.isAdded }
            if (hasSettingsParent) {
                parentFragmentManager.setFragmentResult(RESULT_KEY_SAFETY_DISMISSED, Bundle.EMPTY)
            }
            dismissAllowingStateLoss()
        }
    }

    companion object {
        private const val ARG_REQUIRE_ACCEPTANCE = "require_acceptance"
        const val RESULT_KEY_ACCEPTED = "safety_disclaimer_accepted"
        const val RESULT_KEY_SAFETY_DISMISSED = "safety_disclaimer_safety_dismissed"

        private val SECTIONS: List<Pair<String, String>> = listOf(
            "Provided \"AS IS\" — Use at Your Own Risk" to
                "Swonal is free, open-source community software provided \"AS IS\" under the MIT " +
                "License, without warranty of any kind. The authors and contributors are not " +
                "liable for any personal injury, property damage, data loss, or hardware failure " +
                "arising from its use.",
            "Personal Safety & Motorized Resistance (Up to 200 lb)" to
                "Swonal directly controls motorized digital weight hardware. Always inspect arms, " +
                "cables, and accessories before lifting, test with light weight (5–10 lb) after " +
                "any update or configuration change, and know how to disengage immediately via " +
                "the on-screen WEIGHT OFF dial, Smart Handle/Bar button, or rear power switch.",
            "Device Modification & Bricking Risk" to
                "Rooting and running unofficial software modifies your device, may void " +
                "manufacturer warranties, and carries an inherent risk of bricking or damaging " +
                "hardware. You assume full responsibility for your device.",
            "No Affiliation" to
                "Swonal is an independent community project and is not affiliated with, endorsed " +
                "by, sponsored by, or supported by Tonal Systems, Inc."
        )

        fun newInstance(requireAcceptance: Boolean = true): SafetyDisclaimerDialog {
            return SafetyDisclaimerDialog().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_REQUIRE_ACCEPTANCE, requireAcceptance)
                }
            }
        }
    }
}
