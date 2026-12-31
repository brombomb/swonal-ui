package com.swonal.kiosk.layout

import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.ModeCombos

/**
 * What a panel's button says: the panel's name, and when it opens the modes or the attachment (not both), what is
 * picked now.
 */
object PanelText {
    /** The experimental modes as their own buttons name them; [ModeCombos.label] would spell out the id. */
    private val SHORT_MODES = mapOf(
        "bell_eccentric" to "Bell + Ecc",
        "reverse_chains_eccentric" to "Rev Chains + Ecc",
        "chains_eccentric" to "Chains + Ecc",
        "quadratic_eccentric" to "Quad + Ecc",
        "reverse_chains" to "Rev Chains",
        "eccentric_reduction" to "Ecc Reduction"
    )

    /** "Standard + Spotter" for `spotter`: both lit buttons, so the weight mode is always named. */
    fun mode(mode: String): String {
        SHORT_MODES[mode.lowercase()]?.let { return it }
        val assist = ModeCombos.assistPart(mode)
        val weight = ModeCombos.label(ModeCombos.weightPart(mode))
        return if (assist == null) weight else "$weight + ${ModeCombos.label(assist)}"
    }

    /** "Handles", "Straps": the words of the attachment row's buttons. */
    fun attachment(accessory: String): String =
        ModeCombos.label(AccessoryCatalog.label(accessory.uppercase(), short = true))

    /** [mode] and [accessory] are null or blank while nothing is known; the button then shows the name alone. */
    fun button(panel: LayoutItem.Panel, mode: String?, accessory: String?): String {
        val widgets = panel.opens.map { it.widget }
        val modes = LayoutWidget.MODES in widgets
        val choice = when {
            modes == (LayoutWidget.ATTACHMENT in widgets) -> null
            modes -> mode?.takeIf { it.isNotBlank() }?.let(::mode)
            else -> accessory?.takeIf { it.isNotBlank() }?.let(::attachment)
        }
        return if (choice == null) panel.label else "${panel.label}: $choice"
    }
}
