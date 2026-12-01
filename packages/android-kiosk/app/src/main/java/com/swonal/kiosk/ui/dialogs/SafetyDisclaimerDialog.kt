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
 * Hardware safety invariant: if weight becomes engaged while this dialog is visible (for example,
 * via a physical Smart Handle or Smart Bar button), the dialog dismisses itself immediately so
 * the on-screen WEIGHT OFF dial is never obstructed.
 */
class SafetyDisclaimerDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 580

    private var requireAcceptance: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requireAcceptance = arguments?.getBoolean(ARG_REQUIRE_ACCEPTANCE, true) ?: true
        isCancelable = !requireAcceptance
    }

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
                typeface = SwonalFonts.interExtraBold(requireContext())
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

        val actionBtn = if (requireAcceptance) {
            makeAccentButton("I Understand & Accept") {
                app.prefs.safetyDisclaimerAcceptedVersion =
                    SwonalPreferences.CURRENT_SAFETY_DISCLAIMER_VERSION
                dismiss()
            }
        } else {
            makePillButton("Close") { dismiss() }
        }.apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }
        root.addView(actionBtn)

        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Hardware safety invariant: never obstruct emergency WEIGHT OFF if weight engages.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                repo.telemetryFlow.collect { frame ->
                    if (frame.weightEnabled && isAdded) {
                        dismissAllowingStateLoss()
                    }
                }
            }
        }
    }

    companion object {
        private const val ARG_REQUIRE_ACCEPTANCE = "require_acceptance"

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
