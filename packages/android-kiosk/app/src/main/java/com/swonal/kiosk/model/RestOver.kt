package com.swonal.kiosk.model

/** The rest clock past zero: how long over the planned rest it is, until the next lift. A rest skipped early has no "over". */
class RestOver {
    private var sinceMs: Long? = null

    /** The rest ran out by itself, [agoMs] before [nowMs]. */
    fun ranOut(agoMs: Long, nowMs: Long) {
        sinceMs = nowMs - agoMs.coerceAtLeast(0L)
    }

    /** The next lift, the next rest, "Done" or the workout's end. */
    fun end() {
        sinceMs = null
    }

    /** Seconds over, or null with no rest that ran out. */
    fun seconds(nowMs: Long): Int? = sinceMs?.let { ((nowMs - it) / 1000L).toInt() }
}
