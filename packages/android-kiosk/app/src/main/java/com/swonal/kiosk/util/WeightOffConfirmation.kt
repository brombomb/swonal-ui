package com.swonal.kiosk.util

/**
 * Decides whether a disengage before Sleep / Restart / Shut Down is confirmed.
 *
 * "Nothing reports engaged" is not enough on its own: the local daemon frame is cached after its
 * socket closes, and the server frame starts as a default (off) frame. Weight only counts as off
 * once telemetry from this Tonal's own (loopback) daemon that arrived *after* the disable request
 * was sent says so. Server-relayed frames never count: the server may be talking to a different
 * (e.g. mock) daemon. The daemon streams telemetry at ~30 Hz, so [MIN_FRESH_FRAMES] new frames
 * take about 100 ms.
 */
object WeightOffConfirmation {

    enum class Result {
        /** Fresh local daemon telemetry received after the disable request reports weight off. */
        CONFIRMED_OFF,

        /** Weight is still reported engaged. */
        STILL_ENGAGED,

        /** The local daemon didn't take the disable request, or sent no fresh telemetry. */
        NO_RESPONSE
    }

    const val MIN_FRESH_FRAMES = 3L

    /**
     * Confirmed only when the last [MIN_FRESH_FRAMES] local frames all report off *and* all
     * arrived after the request: e.g. engaged, engaged, off is not enough.
     *
     * @param newLocalFrames local daemon telemetry frames received since just before the request
     * @param consecutiveLocalOffFrames length of the current run of local frames reporting off,
     *   from the same snapshot as [newLocalFrames]
     * @param engagedNow whether any source (local or server) currently reports weight engaged
     * @param timedOut whether the wait is over
     * @return the result, or null to keep waiting
     */
    fun evaluate(newLocalFrames: Long, consecutiveLocalOffFrames: Long, engagedNow: Boolean, timedOut: Boolean): Result? {
        val freshOffFrames = minOf(newLocalFrames, consecutiveLocalOffFrames)
        if (freshOffFrames >= MIN_FRESH_FRAMES && !engagedNow) return Result.CONFIRMED_OFF
        if (!timedOut) return null
        return if (engagedNow) Result.STILL_ENGAGED else Result.NO_RESPONSE
    }
}
