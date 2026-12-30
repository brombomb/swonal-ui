package com.swonal.kiosk.layout

/** A rectangle on the screen, in px. */
data class PanelBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * Where an open panel goes. It never covers anything to keep clear (the weight control, the warnings) or its own
 * button. Each of those blocks the screen's whole width, so a panel is only ever above or below them, never beside.
 */
object PanelPlacement {
    /**
     * A box of [width] x [height] near [button], or null when there is no room. The free space nearest the button that
     * takes the whole height wins; else the largest one, with less height (the panel then scrolls), but not less than
     * [minHeight].
     */
    fun place(
        screenWidth: Int,
        screenHeight: Int,
        button: PanelBox,
        width: Int,
        height: Int,
        keepClear: List<PanelBox>,
        margin: Int,
        gap: Int,
        minHeight: Int
    ): PanelBox? {
        val free = free(keepClear + button, margin, screenHeight - margin, gap)
        val center = (button.top + button.bottom) / 2
        fun topIn(space: IntRange, tall: Int) = (center - tall / 2).coerceIn(space.first, space.last - tall)
        fun size(space: IntRange) = space.last - space.first
        val fits = free.filter { size(it) >= height }.minByOrNull { Math.abs(topIn(it, height) + height / 2 - center) }
        val space = fits ?: free.maxByOrNull(::size)?.takeIf { size(it) >= minOf(height, minHeight) } ?: return null
        val tall = minOf(height, size(space))
        val wide = minOf(width, screenWidth - 2 * margin)
        val left = ((button.left + button.right) / 2 - wide / 2).coerceIn(margin, screenWidth - margin - wide)
        val top = topIn(space, tall)
        return PanelBox(left, top, left + wide, top + tall)
    }

    /** The stretches of [from]..[to] that no [blocked] box comes within [gap] of, top to bottom. */
    private fun free(blocked: List<PanelBox>, from: Int, to: Int, gap: Int): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var start = from
        for (box in blocked.sortedBy { it.top }) {
            val end = minOf(box.top - gap, to)
            if (end > start) out += start..end
            start = maxOf(start, box.bottom + gap)
        }
        if (to > start) out += start..to
        return out
    }
}
