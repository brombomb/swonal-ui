package com.swonal.kiosk.util

/**
 * Counts telemetry frames and the current run of frames reporting weight off. Both are updated
 * and read together under one lock, so a reader never sees one updated without the other (a frame
 * is either wholly before a [snapshot] or wholly after it).
 */
class TelemetryFrameCounter {

    data class Snapshot(val frames: Long, val offRun: Long)

    private val lock = Any()
    private var frames = 0L
    private var offRun = 0L

    fun record(weightEnabled: Boolean) {
        synchronized(lock) {
            offRun = if (weightEnabled) 0L else offRun + 1
            frames++
        }
    }

    /** The source of the readings is gone: the "off" ones so far don't count toward a run after it is back. */
    fun endOffRun() {
        synchronized(lock) { offRun = 0L }
    }

    fun snapshot(): Snapshot = synchronized(lock) { Snapshot(frames, offRun) }

    companion object {
        /**
         * Whether any frame recorded between [since] and [now] read the weight on, however briefly:
         * every frame counts, so an on-then-off pulse between two readings isn't missed. (If they
         * all read off, the off run covers at least those frames.)
         */
        fun weightOnBetween(since: Snapshot, now: Snapshot): Boolean = now.offRun < now.frames - since.frames
    }
}
