package com.swonal.kiosk.util

/**
 * Decides whether a disengage before Sleep / Restart / Shut Down is confirmed.
 *
 * "Nothing reports engaged" is not enough on its own: the local daemon frame is cached after its
 * socket closes, and the server frame starts as a default (off) frame. Weight only counts as off
 * once telemetry that arrived *after* the disable request was sent says so. The daemon streams
 * telemetry at ~30 Hz, so [MIN_FRESH_FRAMES] new frames take about 100 ms.
 */
object WeightOffConfirmation {

    enum class Result {
        /** Fresh telemetry received after the disable request reports weight off. */
        CONFIRMED_OFF,

        /** Weight is still reported engaged. */
        STILL_ENGAGED,

        /** The disable request couldn't be delivered, or no fresh telemetry arrived. */
        NO_RESPONSE
    }

    const val MIN_FRESH_FRAMES = 3L

    /**
     * @param newLocalFrames local daemon telemetry frames received since just before the request
     * @param newServerFrames server telemetry frames received since just before the request
     * @param engagedNow whether any source currently reports weight engaged
     * @param timedOut whether the wait is over
     * @return the result, or null to keep waiting
     */
    fun evaluate(newLocalFrames: Long, newServerFrames: Long, engagedNow: Boolean, timedOut: Boolean): Result? {
        val fresh = newLocalFrames >= MIN_FRESH_FRAMES || newServerFrames >= MIN_FRESH_FRAMES
        if (fresh && !engagedNow) return Result.CONFIRMED_OFF
        if (!timedOut) return null
        return if (engagedNow) Result.STILL_ENGAGED else Result.NO_RESPONSE
    }
}
