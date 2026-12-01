package com.swonal.kiosk.ui.dialogs

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.RadioGroup
import com.swonal.kiosk.ui.MainActivity

class AppearanceDialog : BaseSwonalDialog() {
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val root = createCardRoot(20)
        root.addView(createDialogHeader("Appearance"))
        val profile = repo.uiStateFlow.value.activeUser
        if (profile == null) {
            root.addView(makeSectionLabel("Select a profile to choose a theme"))
            return root
        }

        root.addView(makeSectionLabel("Theme"))
        val context = requireContext()
        val prefs = context.getSharedPreferences("workout_layout", Context.MODE_PRIVATE)
        // Keep the original key so existing Studio selections carry over to Minimalist.
        val key = "studio/${profile.id}"
        val themes = RadioGroup(context)
        fun option(name: String): RadioButton = RadioButton(context).apply {
            id = View.generateViewId()
            text = name
            setTextColor(palette.textPrimary)
            minHeight = dp(48)
            themes.addView(this)
        }
        val classic = option("Classic")
        val minimalist = option("Minimalist")
        themes.check(if (prefs.getBoolean(key, false)) minimalist.id else classic.id)
        themes.setOnCheckedChangeListener { _, id ->
            if (repo.uiStateFlow.value.activeUser?.id != profile.id) {
                dismiss()
                return@setOnCheckedChangeListener
            }
            prefs.edit().putBoolean(key, id == minimalist.id).apply()
            (activity as? MainActivity)?.refreshWorkoutTheme()
        }
        root.addView(themes)
        return root
    }
}
