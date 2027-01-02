package com.swonal.kiosk.model

import java.util.Locale

/**
 * Accessory values the Kiosk knows, matching the daemon's VALID_ACCESSORIES. The accessory is what
 * the lifter selects here; the Tonal does not detect attachments. The daemon only uses it to run
 * the bar-tilt cutout with BAR, and reports it back in telemetry.
 */
object AccessoryCatalog {
    const val ANKLE_STRAPS = "ANKLE_STRAPS"
    const val PILATES_LOOPS = "PILATES_LOOPS"

    /** Every accessory an exercise can have, in the order lists and filters show them. */
    val ALL: List<String> = listOf(
        Accessories.HANDLES,
        Accessories.BAR,
        Accessories.ROPE,
        ANKLE_STRAPS,
        PILATES_LOOPS,
        Accessories.BODYWEIGHT
    )

    /** The attachment row's buttons, left to right. Bodyweight has nothing to attach. */
    val ATTACHMENT_BUTTONS: List<String> = listOf(
        Accessories.HANDLES,
        Accessories.BAR,
        Accessories.ROPE,
        ANKLE_STRAPS,
        PILATES_LOOPS
    )

    /** Upper-cased value with spaces/hyphens as underscores ("ankle straps" -> ANKLE_STRAPS, "loops" -> PILATES_LOOPS); null if unknown. */
    fun normalizeOrNull(raw: String?): String? {
        val v = raw?.trim()?.uppercase(Locale.US)?.replace(' ', '_')?.replace('-', '_') ?: return null
        if (v == "LOOPS") return PILATES_LOOPS
        return v.takeIf { it in ALL }
    }

    /** Display text: "ANKLE STRAPS" / "PILATES LOOPS", or "STRAPS" / "LOOPS" for the narrow attachment buttons ([short]). */
    fun label(accessory: String, short: Boolean = false): String = when {
        short && accessory == ANKLE_STRAPS -> "STRAPS"
        short && accessory == PILATES_LOOPS -> "LOOPS"
        else -> accessory.replace('_', ' ')
    }
}
