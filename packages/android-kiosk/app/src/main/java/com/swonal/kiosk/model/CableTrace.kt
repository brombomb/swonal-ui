package com.swonal.kiosk.model

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Both cables' positions through a set, kept so its reps can be measured again later. The board reads them about eight
 * times a second; a reading is held only when it moved, and stands until the next one. Fixed size, so a frame never
 * allocates; a set longer than it keeps its start. Not thread-safe.
 */
internal class CableTrace {
    private val at = LongArray(CAP)
    private val left = IntArray(CAP)
    private val right = IntArray(CAP)
    private var size = 0

    fun clear() {
        size = 0
    }

    /** Leaves the reading that stood at [ms] and all after it. */
    fun dropBefore(ms: Long) {
        val from = standingAt(ms)
        if (from == 0) return
        at.copyInto(at, 0, from, size)
        left.copyInto(left, 0, from, size)
        right.copyInto(right, 0, from, size)
        size -= from
    }

    private fun standingAt(ms: Long): Int {
        var i = 0
        while (i + 1 < size && at[i + 1] <= ms) i++
        return i
    }

    fun add(l: Double, r: Double, nowMs: Long) {
        if (size == CAP || l.isNaN() || r.isNaN() || abs(l) > FAR || abs(r) > FAR) return
        val li = (l * 10).roundToInt()
        val ri = (r * 10).roundToInt()
        if (size > 0 && abs(li - left[size - 1]) < MOVED && abs(ri - right[size - 1]) < MOVED) return
        at[size] = nowMs
        left[size] = li
        right[size] = ri
        size++
    }

    /**
     * [VERSION], then for each reading what changed since the one before: time in 10 ms, left and right in tenths of the
     * board's unit (0.1 inch). The first one is what stood at
     * [startMs], the set's start, and its time is from there. The server reads it (`setTrace.ts`).
     */
    fun toJson(startMs: Long): String? {
        val from = standingAt(startMs)
        if (size - from < 2) return null
        val out = StringBuilder(size * 11).append('[').append(VERSION)
        var t = 0L
        var l = 0
        var r = 0
        for (i in from until size) {
            val ti = ((at[i] - startMs).coerceAtLeast(0L) + 5) / 10
            out.append(',').append(ti - t).append(',').append(left[i] - l).append(',').append(right[i] - r)
            t = ti
            l = left[i]
            r = right[i]
        }
        return out.append(']').toString()
    }

    companion object {
        const val VERSION = 1
        /** Five minutes of moving all the time. */
        const val CAP = 2400
        const val MAX_JSON = 40_000
        /** In tenths of a unit: less is the reading's own noise. */
        private const val MOVED = 3
        private const val FAR = 100_000.0
    }
}
