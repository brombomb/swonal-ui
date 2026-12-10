package com.swonal.kiosk.model

/**
 * A lifter's rest-timer preferences (per profile, stored on this kiosk).
 *
 * [enabled] Off: no rest countdown starts after a logged set, in Free Lift or a routine.
 * [defaultSec]: the rest after a Free Lift set, and the rest a new routine-builder block starts
 * with. A routine block's own `restSeconds` still wins while the timer is On.
 *
 * The timer only drives the on-screen countdown, its beeps and keeping the screen awake; it
 * never touches the motor.
 */
data class RestTimerPrefs(
    val enabled: Boolean = true,
    val defaultSec: Int = RestTimerSettings.DEFAULT_SECONDS
)

object RestTimerSettings {
    /** Today's Free Lift rest, and the builder's default for a new block. */
    const val DEFAULT_SECONDS: Int = 60

    /**
     * Longest rest the Settings and routine-builder keypads save: the server's cap on a routine
     * block's `restSeconds`.
     */
    const val MAX_SECONDS: Int = 600

    /** Quick choices in the Settings picker and the routine builder's rest keypad (0 = Off). */
    val QUICK_CHOICES_SECONDS: List<Int> = listOf(0, 30, 45, 60, 75, 90, 120, 180)

    /** Range line on the rest keypads. They show no range error, so it says what a longer value saves. */
    const val RANGE_HINT: String = "0 – $MAX_SECONDS seconds  •  0 = no rest  •  more is saved as $MAX_SECONDS"

    /** Unknown or out-of-range values: negative is 0 (no rest), longer than [MAX_SECONDS] is clamped. */
    fun normalizeSeconds(seconds: Int): Int = seconds.coerceIn(0, MAX_SECONDS)

    /**
     * The rest to start after a logged set: none while the lifter's timer is Off; otherwise the
     * routine step's own rest ([routineRestSec]), or the lifter's default when there is none
     * (Free Lift, or a remote client that sent no rest). 0 = no timer.
     */
    fun restAfterSet(prefs: RestTimerPrefs, routineRestSec: Int?): Int = when {
        !prefs.enabled -> 0
        routineRestSec != null -> routineRestSec.coerceAtLeast(0)
        else -> normalizeSeconds(prefs.defaultSec)
    }

    /** The Default Rest row: "None" for 0 (the timer's own On/Off is a separate row), otherwise "N sec". */
    fun label(seconds: Int): String {
        val s = normalizeSeconds(seconds)
        return if (s == 0) "None" else "$s sec"
    }

    /** The routine builder's Rest button text. */
    fun builderLabel(seconds: Int): String =
        if (seconds <= 0) "Rest Off" else "Rest ${seconds}s"

    fun enabledLabel(enabled: Boolean): String = if (enabled) "On" else "Off"

    /** Stored form of [RestTimerPrefs.enabled]: anything but "0"/"false" (including missing) is On. */
    fun parseEnabled(raw: String?): Boolean {
        val v = raw?.trim()?.lowercase() ?: return true
        return v != "0" && v != "false" && v != "off"
    }

    /** Stored form of [RestTimerPrefs.defaultSec]: missing or unreadable is [DEFAULT_SECONDS]. */
    fun parseDefaultSec(raw: String?): Int =
        raw?.trim()?.toIntOrNull()?.let(::normalizeSeconds) ?: DEFAULT_SECONDS
}
