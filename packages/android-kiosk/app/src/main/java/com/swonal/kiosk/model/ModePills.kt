package com.swonal.kiosk.model

import java.util.Locale

/**
 * What a tap on one of the kiosk's mode pills asks for, worked out from the mode shown. A weight
 * pill (Standard, Eccentric, Chains, Smart Flex) replaces the weight part and keeps the assist; an
 * assist pill (Spotter, Burnout) turns that assist on, replacing the other, or off when it is the
 * one on; any other mode (an experimental one) is picked on its own, which drops the assist. The
 * mode strings are [ModeCombos]'.
 */
internal object ModePills {

    /**
     * The mode a tap on [tapped] leads to from the [shown] mode, lowercase; null when [tapped] is an
     * assist and [shown] is an experimental mode, which never takes one. [toggle] false (VBT "Enable
     * Spotter") never turns the assist off: [shown] (lowercased) comes back when it is on already.
     */
    fun next(shown: String, tapped: String, toggle: Boolean = true): String? {
        val pill = tapped.lowercase(Locale.US)
        val weight = ModeCombos.weightPart(shown)
        val assist = ModeCombos.assistPart(shown)
        return when {
            pill in ModeCombos.WEIGHT_MODES -> ModeCombos.compose(pill, assist)
            pill !in ModeCombos.ASSISTS -> pill
            Units.isExperimentalMode(weight) -> null
            // A mode the kiosk doesn't know: the assist alone, as before combined modes.
            weight !in ModeCombos.WEIGHT_MODES -> pill
            pill == assist -> if (toggle) weight else shown.lowercase(Locale.US)
            else -> ModeCombos.compose(weight, pill)
        }
    }

    /**
     * The modifier % to send with [next], tapped on [tapped], from [shown] at [shownPct]. A new
     * weight part takes [next]'s default. An assist tap (on, swapped or off) keeps [shownPct]
     * exactly (within [next]'s cap), 0 included, never raised. The lit weight pill again keeps
     * [shownPct] (clamped for [next]) when it is above 0, else the default, as main's mode buttons do.
     */
    fun modifierPct(shown: String, shownPct: Int, next: String, tapped: String): Int = when {
        ModeCombos.weightPart(shown) != ModeCombos.weightPart(next) -> Units.dynamicModeDefaultPct(next)
        tapped.lowercase(Locale.US) in ModeCombos.ASSISTS -> Units.effectiveModifierPct(next, shownPct)
        shownPct > 0 -> Units.clampModifierPctForMode(next, shownPct)
        else -> Units.dynamicModeDefaultPct(next)
    }

    /**
     * The modifier % for [mode] picked alone, as before combined modes: [shownPct] (clamped) only
     * when it is above 0 and [mode] is [shown] again, else [mode]'s default.
     */
    fun alonePct(shown: String, shownPct: Int, mode: String): Int =
        if (shownPct > 0 && shown.equals(mode, ignoreCase = true)) Units.clampModifierPctForMode(mode, shownPct)
        else Units.dynamicModeDefaultPct(mode)
}
