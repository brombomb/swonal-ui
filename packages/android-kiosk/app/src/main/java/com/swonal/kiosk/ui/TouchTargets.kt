package com.swonal.kiosk.ui

/** A touch area in a container's pixel coordinates (left/top inclusive, right/bottom exclusive). */
internal data class HitBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

/**
 * Touch-area math for small controls that must still be easy to hit on the wall screen: plain ints, so
 * JVM tests cover it. The caller turns the result into a `TouchDelegate` rect.
 */
internal object TouchTargets {
    /**
     * Grows the view bounds ([left], [top], [right], [bottom], in the container's coordinates) to at
     * least [minSizePx] wide and tall, evenly on both sides; near a container edge the grown area slides
     * back inside, and it never leaves the container (0..[containerWidth], 0..[containerHeight]). A side
     * already [minSizePx] or larger is kept as is.
     */
    fun expandToMinimum(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        minSizePx: Int,
        containerWidth: Int,
        containerHeight: Int
    ): HitBounds {
        val (l, r) = grow(left, right, minSizePx, containerWidth)
        val (t, b) = grow(top, bottom, minSizePx, containerHeight)
        return HitBounds(l, t, r, b)
    }

    private fun grow(start: Int, end: Int, minSize: Int, limit: Int): Pair<Int, Int> {
        val size = end - start
        var s = start
        var e = end
        val max = limit.coerceAtLeast(0)
        if (size < minSize) {
            val extra = minSize - size
            s -= extra / 2
            e += extra - extra / 2
            // Near an edge, slide the area back inside rather than cutting it short.
            if (s < 0) {
                e -= s
                s = 0
            }
            if (e > max) {
                s -= e - max
                e = max
            }
        }
        return s.coerceIn(0, max) to e.coerceIn(0, max)
    }
}
