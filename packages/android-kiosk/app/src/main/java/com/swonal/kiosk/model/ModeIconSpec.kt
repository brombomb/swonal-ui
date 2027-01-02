package com.swonal.kiosk.model

import androidx.annotation.DrawableRes
import com.swonal.kiosk.R
import java.util.Locale

/**
 * Monotone vector icon identifiers for Tonal V1 lift modes and assists.
 *
 * Every icon maps to a white-path vector drawable (`ic_mode_*`) tinted via `SwonalPalette` so it
 * renders consistently across dark and light themes without colorful emojis.
 */
enum class ModeIconKey(val modeId: String, @DrawableRes val drawableRes: Int) {
    STANDARD("standard", R.drawable.ic_mode_standard),
    ECCENTRIC("eccentric", R.drawable.ic_mode_eccentric),
    CHAINS("chains", R.drawable.ic_mode_chains),
    SMART_FLEX("smart_flex", R.drawable.ic_mode_smart_flex),
    SPOTTER("spotter", R.drawable.ic_mode_spotter),
    BURNOUT("burnout", R.drawable.ic_mode_burnout),
    EXPERIMENTAL("experimental", R.drawable.ic_mode_experimental);

    companion object {
        fun forPart(part: String): ModeIconKey = when (part.lowercase(Locale.US)) {
            "standard" -> STANDARD
            "eccentric" -> ECCENTRIC
            "chains" -> CHAINS
            "smart_flex" -> SMART_FLEX
            "spotter" -> SPOTTER
            "burnout" -> BURNOUT
            else -> EXPERIMENTAL
        }
    }
}

/**
 * What the collapsed monotone icon pill shows for the current live mode.
 *
 * - Single weight mode (`standard`, `eccentric`, `chains`, `smart_flex`): `[weightIcon]`
 * - Standard + assist (`spotter`, `burnout`): `[assistIcon]`
 * - Combined weight + assist (`chains+burnout`, `eccentric+spotter`, etc.): `[weightIcon, assistIcon]`
 * - Experimental or unknown mode: `[EXPERIMENTAL]`
 */
data class CollapsedModePresentation(
    val icons: List<ModeIconKey>,
    val modifierBadge: String?,
    val label: String,
    val contentDescription: String
)

enum class ModeFanoutEvent {
    TOGGLE,
    SELECT_MODE,
    OUTSIDE_TAP,
    WEIGHT_ENGAGED,
    DISMISS
}

object ModeIconSpec {

    /**
     * Resolves the collapsed monotone icon pill presentation for [activeMode] and [modifierPct].
     */
    fun resolveCollapsed(activeMode: String, modifierPct: Int): CollapsedModePresentation {
        val norm = activeMode.trim().lowercase(Locale.US).ifEmpty { ModeCombos.STANDARD }
        val weight = ModeCombos.weightPart(norm)
        val assist = ModeCombos.assistPart(norm)

        val icons = when {
            assist != null && weight == ModeCombos.STANDARD -> listOf(ModeIconKey.forPart(assist))
            assist != null -> listOf(ModeIconKey.forPart(weight), ModeIconKey.forPart(assist))
            else -> listOf(ModeIconKey.forPart(weight))
        }

        val effPct = Units.effectiveModifierPct(norm, modifierPct)
        val modifierBadge = if (Units.modeSupportsModifier(norm) && effPct > 0) {
            val sign = if (norm == "eccentric_reduction") "-" else "+"
            "$sign$effPct%"
        } else {
            null
        }

        val label = ModeCombos.label(norm)
        val badgePart = if (modifierBadge != null) " ($modifierBadge)" else ""
        val description = "Lift mode: $label$badgePart. Tap to change"

        return CollapsedModePresentation(
            icons = icons,
            modifierBadge = modifierBadge,
            label = label,
            contentDescription = description
        )
    }

    /**
     * Hardware-safe collapsed/expanded transition rule for the lift mode fan-out.
     *
     * Whenever [weightEngaged] is true, the fan-out MUST remain collapsed (returns `false`) so
     * `WEIGHT OFF` is never obstructed.
     */
    fun nextExpanded(
        currentlyExpanded: Boolean,
        event: ModeFanoutEvent,
        weightEngaged: Boolean
    ): Boolean {
        if (weightEngaged) return false
        return when (event) {
            ModeFanoutEvent.TOGGLE -> !currentlyExpanded
            ModeFanoutEvent.SELECT_MODE,
            ModeFanoutEvent.OUTSIDE_TAP,
            ModeFanoutEvent.WEIGHT_ENGAGED,
            ModeFanoutEvent.DISMISS -> false
        }
    }
}
