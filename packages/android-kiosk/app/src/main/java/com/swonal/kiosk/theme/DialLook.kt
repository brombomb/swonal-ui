package com.swonal.kiosk.theme

import com.swonal.kiosk.model.ColorMath

/**
 * The load dial's colors and alphas, defined once: `LoadDialView` draws with these, and the theme pack
 * contrast check ([ThemePackValidator]) measures them, so the two can't drift apart.
 */
object DialLook {
    /** The unit label under the weight number: textPrimary at this alpha. */
    const val UNIT_LABEL_ALPHA = 0.80f

    /** The idle tick ring's major ticks: textMuted at this alpha. Minor ticks, idle or engaged: [MINOR_TICK_ALPHA]. */
    const val IDLE_MAJOR_TICK_ALPHA = 0.34f
    const val MINOR_TICK_ALPHA = 0.17f

    /** The WEIGHT ON pill pulses its fill alpha between [PILL_PULSE_MIN_ALPHA] and 1. */
    const val PILL_PULSE_CENTER = 0.82f
    const val PILL_PULSE_AMPLITUDE = 0.18f
    const val PILL_PULSE_MIN_ALPHA = PILL_PULSE_CENTER - PILL_PULSE_AMPLITUDE

    /** The idle disk's radial gradient, center to edge. */
    fun idleDiskColors(p: SwonalPalette): IntArray = intArrayOf(p.dialIdleCenter, p.dialIdleMid, p.dialIdleEdge)

    /** The engaged disk's radial gradient, center to edge. */
    fun engagedDiskColors(p: SwonalPalette): IntArray = intArrayOf(p.accentMuted, p.bgSurfaceSolid)

    /** The status pill's fill: the pulsing accent while [engaged], amber when the status is unknown, else the WEIGHT OFF fill. */
    fun pillFill(p: SwonalPalette, engaged: Boolean, statusUnknown: Boolean, pulseAlpha: Float): Int = when {
        engaged -> ColorMath.withAlpha(p.accentPrimary, pulseAlpha)
        statusUnknown -> p.warningBg
        else -> p.dialPillIdleBg
    }

    fun pillBorder(p: SwonalPalette, engaged: Boolean, statusUnknown: Boolean): Int = when {
        engaged -> p.accentPrimary
        statusUnknown -> p.warningBorder
        else -> p.dialPillIdleBorder
    }

    fun pillText(p: SwonalPalette, engaged: Boolean, statusUnknown: Boolean): Int = when {
        engaged -> p.accentTextColor
        statusUnknown -> p.warningText
        else -> p.dialPillIdleText
    }
}
