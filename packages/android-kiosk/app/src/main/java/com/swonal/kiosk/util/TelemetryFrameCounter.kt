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

    fun snapshot(): Snapshot = synchronized(lock) { Snapshot(frames, offRun) }
}
