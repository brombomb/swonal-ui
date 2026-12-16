package com.swonal.kiosk.ui

import com.swonal.kiosk.model.ModeCombos
import java.util.Locale

/**
 * What the kiosk's mode panel says about a resistance mode and its modifier %: the modifier row's
 * label and value, and the mode's one-line description. [mode] is lower case, as the panel uses it.
 * Smart Flex's curve is the motor firmware's own and hasn't been measured, so its text says how much
 * it adds (the % the kiosk sends), not where in the rep.
 */
internal object ModeWording {

    /** The one modifier mode that takes load away: its % is how much lighter the lowering phase is. */
    private const val ECCENTRIC_REDUCTION = "eccentric_reduction"

    /**
     * The modifier row's label, e.g. "CHAINS EXTRA LOAD" ("ECCENTRIC REDUCTION LESS LOAD" for the mode that reduces);
     * a combined mode's is its weight mode's.
     */
    fun modifierLabel(mode: String): String {
        val name = loadMode(mode).replace('_', ' ').uppercase(Locale.US)
        return if (mode == ECCENTRIC_REDUCTION) "$name LESS LOAD" else "$name EXTRA LOAD"
    }

    /**
     * The modifier row's value for [effPct] (the % the motor gets) and [amount] (that % of the base
     * weight, already formatted in [unit]): "+25% (+10 lb)", "-25% (-10 lb)" for the mode that
     * reduces, and "0% (0 lb)" with no sign at 0%.
     */
    fun modifierValue(mode: String, effPct: Int, amount: String, unit: String): String {
        val sign = sign(mode, effPct)
        return "$sign$effPct% ($sign$amount $unit)"
    }

    private fun sign(mode: String, effPct: Int): String = when {
        effPct == 0 -> ""
        mode == ECCENTRIC_REDUCTION -> "-"
        else -> "+"
    }

    /**
     * The mode's description under the mode buttons, with the modifier % the motor gets ([effPct]). A
     * combined mode's is its weight mode's, then what its assist does.
     */
    fun description(mode: String, effPct: Int): String = when (mode) {
        "eccentric" -> "Eccentric — Adds +$effPct% extra load during the lowering phase"
        "chains" -> "Chains — Progressively adds up to +$effPct% as you extend the cables"
        "spotter" -> "Spotter — Automatically reduces weight if you slow down or stall mid-rep"
        "burnout" -> "Burnout — Gradually drops weight as you fatigue so you can push further"
        "smart_flex" -> "Smart Flex — Adds up to +$effPct% extra load through the rep"
        "bell_eccentric" -> "Experimental: Bell + Eccentric — Bell curve resistance with +$effPct% eccentric load"
        "reverse_chains_eccentric" -> "Experimental: Rev Chains + Ecc — Heavier at start with +$effPct% eccentric load"
        "chains_eccentric" -> "Experimental: Chains + Ecc — Progressive chains with +$effPct% eccentric load"
        "quadratic_eccentric" -> "Experimental: Quad + Ecc — Quadratic ascending curve with +$effPct% eccentric load"
        "perturbation" -> "Experimental: Perturbation — Oscillating stability load up to +$effPct%"
        "reverse_chains" -> "Experimental: Reverse Chains — Heavier at the bottom (+$effPct%), lighter at full extension"
        ECCENTRIC_REDUCTION -> "Experimental: Eccentric Reduction — Reduces resistance during the lowering phase (${sign(mode, effPct)}$effPct%)"
        // A combined mode: what its weight mode adds (never the Standard text), then its assist.
        else -> if (ModeCombos.isComposite(mode)) {
            description(loadMode(mode), effPct) + assistSentence(ModeCombos.assistPart(mode))
        } else {
            "Standard — Constant resistance through the full range of motion"
        }
    }

    /** What a combined mode's [assist] adds to its weight mode's description. */
    private fun assistSentence(assist: String?): String = when (assist) {
        "spotter" -> " • Spotter: may lighten if you stall"
        "burnout" -> " • Burnout: may lighten as you fatigue"
        else -> ""
    }

    /**
     * Compact single-line badge displayed under the weight dial (fits within 112dp without wrapping
     * or jumping the stepper row), e.g. `"+25% REV CH+"` or `"-25% ECC RED"`.
     */
    fun dialBadge(mode: String, modifierPct: Int): String {
        val base = loadMode(mode.lowercase(Locale.US))
        val shortName = when (base) {
            "eccentric" -> "ECC"
            "chains" -> "CHAINS"
            "smart_flex" -> "FLEX"
            "bell_eccentric" -> "BELL+ECC"
            "reverse_chains_eccentric" -> "REV CH+"
            "chains_eccentric" -> "CH+ECC"
            "quadratic_eccentric" -> "QUAD+ECC"
            "perturbation" -> "PERTURB"
            "reverse_chains" -> "REV CH"
            ECCENTRIC_REDUCTION -> "ECC RED"
            else -> base.replace('_', ' ').uppercase(Locale.US)
        }
        return "${sign(base, modifierPct)}$modifierPct% $shortName"
    }

    /** The mode whose load [mode] has: a combined mode's weight mode, else [mode] itself. */
    private fun loadMode(mode: String): String = if (ModeCombos.isComposite(mode)) ModeCombos.weightPart(mode) else mode
}
