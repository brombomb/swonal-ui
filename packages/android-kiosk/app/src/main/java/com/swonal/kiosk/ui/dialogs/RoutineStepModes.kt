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
internal object RoutineStepModes {
    /** The weight modes ([ModeCombos.WEIGHT_MODES]) in the builder's order, before any experimental ones. */
    private val BUILDER_ORDER: List<String> = listOf("standard", "chains", "eccentric", "smart_flex")

    /** The assist choices in the order a tap cycles them; null is Off. */
    private val ASSIST_CHOICES: List<String?> = listOf(null) + ModeCombos.ASSISTS

    /** The builder's weight modes: the four that take an assist, then the experimental ones when they're on. */
    fun weightModes(experimentalModesEnabled: Boolean): List<String> =
        if (experimentalModesEnabled) BUILDER_ORDER + Units.EXPERIMENTAL_DYNAMIC_MODES else BUILDER_ORDER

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
        val assist = if (takesAssist(next)) ModeCombos.assistPart(mode) else null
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

    /** What a screen reader says for the weight-mode button: "Weight mode: Smart Flex. Tap to change." */
    fun weightDescription(mode: String): String =
        "Weight mode: ${ModeCombos.label(ModeCombos.weightPart(mode))}. Tap to change."

    /** What a screen reader says for the assist button; it says it can't be changed when [takesAssist] is false. */
    fun assistDescription(mode: String): String {
        if (!takesAssist(mode)) return "Assistive mode: not available in this weight mode."
        val assist = ModeCombos.assistPart(mode)?.let { ModeCombos.label(it) } ?: "Off"
        return "Assistive mode: $assist. Tap to change."
    }
}
