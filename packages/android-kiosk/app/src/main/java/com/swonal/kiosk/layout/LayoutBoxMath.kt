package com.swonal.kiosk.layout

/** The decisions a built screen's boxes make, apart from the views so that they can be tested. */
object LayoutBoxMath {
    /** The gap before each child: [gap] before every showing child but the first that shows. */
    fun gapsBefore(shows: List<Boolean>, gap: Int): List<Int> {
        var any = false
        return shows.map { show -> (if (show && any) gap else 0).also { any = any || show } }
    }

    /** How a row [total] wide is split by [shares] between the columns that show, with [gap] between those. */
    fun columnWidths(total: Int, shares: List<Float>, shows: List<Boolean>, gap: Int): List<Float> {
        val room = total - gapsBefore(shows, gap).sum()
        val sum = shares.indices.filter { shows[it] }.map { shares[it] }.sum()
        return shares.mapIndexed { i, share -> if (shows[i]) room * share / sum else 0f }
    }

    /**
     * Which rows to fold, out of [order] (first to fold first). It starts from [keep] (empty while the weight is
     * off, so rows come back; the last answer while it may be on, so nothing comes back) and folds more only while
     * [fits] says the dial hasn't its room. A row that gives the dial nothing, going by [dialHeight] after [fits],
     * stays: it would be gone for no gain. [fits] is asked about every set before [takesRoom] is asked about it, and
     * last about the answer.
     */
    fun <R> fold(order: List<R>, keep: Set<R>, fits: (Set<R>) -> Boolean, takesRoom: (R) -> Boolean, dialHeight: () -> Int): Set<R> {
        var folded = keep.filter { it in order }.toSet()
        var done = fits(folded)
        var height = dialHeight()
        var asked = folded
        for (row in order) {
            if (done) break
            if (row in folded || !takesRoom(row)) continue
            asked = folded + row
            val fitsNow = fits(asked)
            if (dialHeight() <= height) continue
            folded = asked
            done = fitsNow
            height = dialHeight()
        }
        if (asked != folded) fits(folded)
        return folded
    }

    /** A folded row's height: nothing, but the rest timer's spot stays, so the timer can come and go in it. */
    fun foldedRowHeight(holdsTimer: Boolean, gap: Int, timer: Int): Int = if (holdsTimer) gap + timer else 0
}
