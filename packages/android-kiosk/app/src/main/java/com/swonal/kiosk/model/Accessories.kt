package com.swonal.kiosk.model

import java.util.Locale

/**
 * Tonal attachments a routine item or a lifter can pick, and the rule for which one an exercise
 * actually uses. BODYWEIGHT is a property of the exercise, never a pick. Ankle straps
 * ([AccessoryCatalog.ANKLE_STRAPS]) and Pilates loops ([AccessoryCatalog.PILATES_LOOPS]) belong
 * to the movement too: a lifter's handles/bar/rope
 * default doesn't replace them. Names are read the way [AccessoryCatalog.normalizeOrNull] reads
 * them (the names the daemon accepts), so a pick, a default and an exercise's own accessory
 * compare and reach the motor as the same values.
 */
object Accessories {
    const val HANDLES = "HANDLES"
    const val BAR = "BAR"
    const val ROPE = "ROPE"
    const val BODYWEIGHT = "BODYWEIGHT"

    /** Attachments a lifter can choose, in the order the pickers cycle through them. */
    val SELECTABLE: List<String> = listOf(HANDLES, BAR, ROPE)

    /** [raw] as the catalog names it when that is a selectable attachment; null when unset or unknown. */
    fun normalize(raw: String?): String? =
        AccessoryCatalog.normalizeOrNull(raw)?.takeIf { it in SELECTABLE }

    /**
     * The attachment an exercise uses, most specific first: the routine item's own pick, then the
     * lifter's default, then the exercise's catalog accessory. Bodyweight, ankle-strap and
     * pilates-loop movements keep their own accessory unless the routine item itself picks an attachment.
     */
    fun resolve(exerciseAccessory: String?, itemAccessory: String? = null, userDefault: String? = null): String {
        normalize(itemAccessory)?.let { return it }
        // A known name as the catalog (and the daemon) spells it, e.g. "ankle straps" is ANKLE_STRAPS;
        // anything else upper-cased, as stored.
        val catalog = AccessoryCatalog.normalizeOrNull(exerciseAccessory)
            ?: exerciseAccessory?.trim()?.uppercase(Locale.US)?.ifEmpty { null } ?: HANDLES
        if (catalog == BODYWEIGHT || catalog == AccessoryCatalog.ANKLE_STRAPS || catalog == AccessoryCatalog.PILATES_LOOPS) {
            return catalog
        }
        return normalize(userDefault) ?: catalog
    }

    /** Settings label for a lifter's default: the attachment, or "Per exercise" when unset. */
    fun defaultLabel(userDefault: String?): String = normalize(userDefault) ?: PER_EXERCISE_LABEL

    const val PER_EXERCISE_LABEL = "Per exercise"

    /** Next value for a picker tap: null (use default) -> HANDLES -> BAR -> ROPE -> null. */
    fun cycle(current: String?): String? {
        val idx = SELECTABLE.indexOf(normalize(current))
        return if (idx == SELECTABLE.lastIndex) null else SELECTABLE[idx + 1]
    }
}
