package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.model.Accessories
import kotlinx.coroutines.launch
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.ui.PressFeedback

class ProfileStyleDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 460

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ui = repo.uiStateFlow.value
        val activeUser = ui.activeUser
        val currentHex = (activeUser?.accentColor ?: "#00F0FF").uppercase()
        val d = resources.displayMetrics.density
        val p = palette

        var localUnit = ui.activeUnit
        var localDark = p.isDark
        var localDemoPip = ui.showDemoPip
        val localAccessory = ui.preferredAccessory
        val cardUserId = ui.activeUser?.id
        var localTelemetry = ui.telemetryDisplayMode

        val root = createCardRoot(20)
        root.addView(createDialogHeader("User Prefs"))

        val body = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        body.addView(makeSectionLabel("Active Profile: ${activeUser?.name ?: "Lifter"}"))

        SwonalThemeTokens.ACCENT_SWATCHES.chunked(4).forEach { rowSwatches ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            rowSwatches.forEach { swatch ->
                val colorInt = ColorMath.parseHexColor(swatch.hex)
                val isSelected = currentHex.equals(swatch.hex, ignoreCase = true)
                val item = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        repo.updateUserAccent(swatch.hex)
                        dismiss()
                    }
                    addView(View(requireContext()).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
                        background = p.circleSwatchDrawable(colorInt, d, isSelected)
                    })
                    addView(TextView(requireContext()).apply {
                        text = swatch.name.substringBefore(" ")
                        textSize = 10.5f
                        setTextColor(p.textMuted)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(4) }
                    })
                }
                row.addView(item)
            }
            body.addView(row)
        }

        val hexRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val hexInput = makeInput("#00F0FF", currentHex).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) }
        }
        hexRow.addView(hexInput)
        hexRow.addView(makePillButton("Apply Hex") {
            val raw = hexInput.text.toString().trim()
            val normalized = if (raw.startsWith("#")) raw else "#$raw"
            if (normalized.matches(Regex("^#[0-9A-Fa-f]{6}$"))) {
                repo.updateUserAccent(normalized.uppercase())
                dismiss()
            }
        })
        body.addView(hexRow)

        // Theme toggle directly under Apply Hex
        val (themeRow, themeValueTv) = makeToggleRow(
            "Theme",
            if (localDark) "Dark" else "Light",
            d
        )
        themeRow.setOnClickListener {
            localDark = !localDark
            themeValueTv.text = if (localDark) "Dark" else "Light"
            repo.toggleTheme()
            dismiss()
        }
        body.addView(themeRow)

        // Display & Units Preferences
        body.addView(makeDivider())
        body.addView(makeSectionLabel("Display & Units"))

        if (cardUserId != null) {
            val layoutPrefs = requireContext().getSharedPreferences("workout_layout", android.content.Context.MODE_PRIVATE)
            val key = "studio/$cardUserId"
            val (layoutRow, layoutValue) = makeToggleRow("Workout layout",
                if (layoutPrefs.getBoolean(key, false)) "Studio" else "Classic", d)
            layoutRow.setOnClickListener {
                if (repo.uiStateFlow.value.activeUser?.id != cardUserId) return@setOnClickListener
                val enabled = !layoutPrefs.getBoolean(key, false)
                layoutPrefs.edit().putBoolean(key, enabled).apply()
                layoutValue.text = if (enabled) "Studio" else "Classic"
                (activity as? com.swonal.kiosk.ui.MainActivity)?.refreshWorkoutTheme()
            }
            body.addView(layoutRow)
        }

        val (unitRow, unitValueTv) = makeToggleRow(
            "Units",
            localUnit,
            d
        )
        unitRow.setOnClickListener {
            localUnit = if (localUnit.equals("KG", ignoreCase = true)) "LB" else "KG"
            unitValueTv.text = localUnit
            repo.toggleUnit()
        }
        body.addView(unitRow)

        val (demoRow, demoValueTv) = makeToggleRow(
            "Form Demo Video",
            if (localDemoPip) "Shown" else "Hidden",
            d
        )
        demoRow.setOnClickListener {
            localDemoPip = !localDemoPip
            demoValueTv.text = if (localDemoPip) "Shown" else "Hidden"
            repo.setShowDemoPip(localDemoPip)
        }
        body.addView(demoRow)

        val (accRow, accValueTv) = makeToggleRow(
            "Default Accessory",
            Accessories.defaultLabel(localAccessory),
            d
        )
        accessoryRow = AccessoryRow(cardUserId, accValueTv, localAccessory)
        accRow.setOnClickListener {
            val row = accessoryRow ?: return@setOnClickListener
            row.value = Accessories.cycle(row.value)
            accValueTv.text = Accessories.defaultLabel(row.value)
            // Saved for the profile this card shows (refused if another lifter is active now). Once
            // the latest tap's save is done, show what is actually saved, whatever the order the
            // saves finished in, so the next tap cycles on from the saved value. While a save runs
            // the row keeps its optimistic label; otherwise it follows the saved value (see
            // [syncAccessoryRow]), so a row drawn while an earlier save ran still catches up.
            val request = ++row.latestRequest
            row.saving++
            repo.setPreferredAccessory(cardUserId, row.value) { _ ->
                accValueTv.post {
                    row.saving--
                    if (request == row.latestRequest) {
                        row.value = cardUserId?.let { repo.uiStateFlow.value.preferredAccessories[it] }
                        accValueTv.text = Accessories.defaultLabel(row.value)
                    }
                }
            }
        }
        body.addView(accRow)

        val (vbtRow, vbtValueTv) = makeToggleRow(
            "VBT & Symmetry",
            localTelemetry.label,
            d
        )
        vbtRow.setOnClickListener {
            localTelemetry = localTelemetry.next()
            vbtValueTv.text = localTelemetry.label
            repo.cycleTelemetryDisplayMode()
        }
        body.addView(vbtRow)

        root.addView(ScrollView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(body)
        })
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Keeps the Default Accessory label on the saved value, e.g. when an edit made in the
        // previous opening of this dialog finishes saving after it was reopened.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                repo.uiStateFlow.collect { syncAccessoryRow(it) }
            }
        }
    }

    private fun makeToggleRow(
        label: String,
        initialValue: String,
        d: Float
    ): Pair<LinearLayout, TextView> {
        val p = palette
        val valueTv = TextView(requireContext()).apply {
            text = initialValue
            textSize = 11.5f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.accentInk)
        }
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = p.elevatedPillDrawable(d, 10f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            isClickable = true
            isFocusable = true
            addView(TextView(requireContext()).apply {
                text = label
                textSize = 12f
                typeface = SwonalFonts.interBold(requireContext())
                setTextColor(p.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(valueTv)
        }.also { PressFeedback.attachSingle(it) }
        return row to valueTv
    }

    /** The Default Accessory row on screen: its profile, label, shown value and saves in flight. */
    private class AccessoryRow(val userId: String?, val label: TextView, var value: String?) {
        var latestRequest = 0
        var saving = 0
    }

    private var accessoryRow: AccessoryRow? = null

    /** Shows the saved default for the row's profile, unless the row's own save is still running. */
    private fun syncAccessoryRow(st: com.swonal.kiosk.net.KioskUiState) {
        val row = accessoryRow ?: return
        if (row.saving > 0) return
        val saved = row.userId?.let { st.preferredAccessories[it] }
        if (saved != row.value) {
            row.value = saved
            row.label.text = com.swonal.kiosk.model.Accessories.defaultLabel(saved)
        }
    }
}
