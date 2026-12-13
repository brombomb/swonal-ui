package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.Units
import java.util.Locale

/**
 * Rules for the routine builder's two mode buttons ([RoutineBuilderDialog]): one steps a step's
 * weight mode, the other its assist (Off, Spotter, Burnout). A step keeps one mode string; both
 * buttons read its parts and write it back with [ModeCombos.compose] ("chains+burnout"). A legacy
 * "spotter" or "burnout" step reads as Standard with that assist.
 */
object RoutineStepModes {
    /** The weight modes the builder cycles, in its order, before any experimental modes. */
    private val WEIGHT_MODES: List<String> = listOf(ModeCombos.STANDARD, "chains", "eccentric", "smart_flex")

    /** The assist choices in the order a tap cycles them; null is Off. */
    private val ASSIST_CHOICES: List<String?> = listOf<String?>(null) + ModeCombos.ASSISTS

    /** The weight modes the builder offers: the four standard ones, then the experimental ones when they're on. */
    fun weightModes(experimentalModesEnabled: Boolean): List<String> =
        if (experimentalModesEnabled) WEIGHT_MODES + Units.EXPERIMENTAL_DYNAMIC_MODES else WEIGHT_MODES

    /**
     * True when [mode]'s weight part can take an assist (Standard, Chains, Eccentric or Smart Flex).
     * False for an experimental mode and for a mode the builder doesn't know.
     */
    fun takesAssist(mode: String): Boolean = ModeCombos.weightPart(mode) in ModeCombos.WEIGHT_MODES

    /**
     * The step's mode after one tap on the weight-mode button: the next weight mode after [mode]'s
     * weight part (the first, Standard, from a mode not offered), with [mode]'s assist kept. An
     * experimental mode takes no assist, so stepping to one turns the assist off.
     */
    fun nextWeightMode(mode: String, experimentalModesEnabled: Boolean): String {
        val modes = weightModes(experimentalModesEnabled)
        val next = modes[(modes.indexOf(ModeCombos.weightPart(mode)) + 1) % modes.size]
        val assist = if (next in ModeCombos.WEIGHT_MODES) ModeCombos.assistPart(mode) else null
        return ModeCombos.compose(next, assist)
    }

    /**
     * The step's mode after one tap on the assist button: Off, then Spotter, then Burnout, then Off
     * again, with [mode]'s weight part kept. [mode] itself when it can't take an assist ([takesAssist]).
     */
    fun nextAssistMode(mode: String): String {
        if (!takesAssist(mode)) return mode
        val next = ASSIST_CHOICES[(ASSIST_CHOICES.indexOf(ModeCombos.assistPart(mode)) + 1) % ASSIST_CHOICES.size]
        return ModeCombos.compose(ModeCombos.weightPart(mode), next)
    }

    /** The weight-mode button's text: [mode]'s weight part in capitals ("SMART FLEX"). */
    fun weightLabel(mode: String): String = ModeCombos.weightPart(mode).replace('_', ' ').uppercase(Locale.US)

    /** The assist button's text: "SPOTTER" or "BURNOUT", else "ASSIST OFF". */
    fun assistLabel(mode: String): String = ModeCombos.assistPart(mode)?.uppercase(Locale.US) ?: "ASSIST OFF"
}
