package com.swonal.kiosk.model

import com.swonal.kiosk.layout.LayoutParseResult
import com.swonal.kiosk.layout.ScreenLayoutCodec

/**
 * A workout screen layout the app ships: its id, which the setting stores, and its file in the assets. Kept
 * per kiosk, not per lifter: changing it rebuilds the screen, which a Work-In rotation must not do between
 * sets.
 */
data class WorkoutScreenStyle(val id: String, val asset: String) {

    /** The name the file gives the layout, or the id when the file can't be read. */
    fun name(readAsset: (String) -> String): String {
        val parsed = try {
            ScreenLayoutCodec.parse(readAsset(asset))
        } catch (e: java.io.IOException) {
            null
        }
        return (parsed as? LayoutParseResult.Ok)?.layout?.name ?: id
    }

    companion object {
        val STANDARD = WorkoutScreenStyle("standard", "layouts/standard.json")

        /** In the order the setting goes through them; the first is the default. */
        val ALL = listOf(STANDARD, WorkoutScreenStyle("flow", "layouts/flow.json"))

        /** An unset or unknown id is the standard screen. */
        fun of(id: String?): WorkoutScreenStyle = ALL.firstOrNull { it.id == id } ?: STANDARD

        fun after(id: String?): WorkoutScreenStyle = ALL[(ALL.indexOf(of(id)) + 1) % ALL.size]
    }
}

/**
 * What the kiosk is doing while a newly picked [WorkoutScreenStyle] is waiting. The screen is rebuilt only
 * when [allowsRebuild]; otherwise the change waits (the next app start shows it in any case).
 */
data class RebuildConditions(
    /** Live telemetry confirms the weight is off, as for the Workout Screen cards. */
    val weightConfirmedOff: Boolean,
    /** A set has reps counted or held, is being timed, or is still being logged. */
    val setOpen: Boolean,
    /** The Auto-Complete Set countdown is running. */
    val autoCompleteRunning: Boolean,
    /**
     * Something is over the workout screen: a dialog or popup (Settings included), a full-screen video, an
     * award pop-up, or the sleeping screen and its warning, which a rebuild would wake.
     */
    val screenCovered: Boolean,
    /** An update, install, power action or stock Tonal handoff is still running. */
    val motorWorkRunning: Boolean,
    /** Voice control is listening; a rebuild would switch it off. */
    val voiceListening: Boolean
) {
    val allowsRebuild: Boolean
        get() = weightConfirmedOff && !setOpen && !autoCompleteRunning && !screenCovered &&
            !motorWorkRunning && !voiceListening
}

/**
 * Lets a rebuild go ahead only after [RebuildConditions.allowsRebuild] has held for [QUIET_MS] without a touch.
 * While the screen is rebuilt its WEIGHT OFF doesn't respond, so it mustn't happen just as a lifter reaches for
 * the next set, and an award for a set just logged is still being looked up for a moment after the log.
 */
class RebuildQuietTime {
    private var quietSinceMs: Long? = null

    /** Called on each poll. [touching]: a finger is on the screen; [lastTouchMs]: the last touch event. */
    fun isOver(allowed: Boolean, touching: Boolean, lastTouchMs: Long, nowMs: Long): Boolean {
        if (!allowed || touching) {
            quietSinceMs = null
            return false
        }
        val since = maxOf(quietSinceMs ?: nowMs, lastTouchMs)
        quietSinceMs = since
        return nowMs - since >= QUIET_MS
    }

    fun reset() {
        quietSinceMs = null
    }

    companion object {
        const val QUIET_MS = 3_000L
    }
}
