package com.swonal.kiosk.ui.history

/**
 * The post-workout summaries waiting for the screen (PR 13): one shows at a time, the rest wait in
 * arrival order. A summary counts as shown only once its dialog actually opened ([opened]), so a
 * summary refused while another one is up is never lost or mistaken for the open one. Pure logic, no
 * Android types; MainActivity owns the dialog and the saved state.
 */
class SummaryQueue<T>(pending: List<T> = emptyList(), shown: T? = null) {

    private val waiting = ArrayList<T>(pending)

    /** The summary whose dialog last opened (null once the lock took it back). */
    var shown: T? = shown
        private set

    /** Waiting summaries, oldest first (saved across recreation). */
    val pending: List<T> get() = waiting.toList()

    fun enqueue(item: T) {
        waiting.add(item)
    }

    /** The next summary to open, if any; it stays queued until [opened]. */
    fun next(): T? = waiting.firstOrNull()

    /** [item]'s dialog opened: it leaves the queue and becomes the one on screen. */
    fun opened(item: T) {
        val i = waiting.indexOf(item)
        if (i >= 0) waiting.removeAt(i)
        shown = item
    }

    /**
     * The lock engaged. If [dialogOpen], the shown summary goes back to the front of the queue, ahead
     * of anything that arrived while it was up, so it is the first to show again after the unlock.
     */
    fun takeBackForLock(dialogOpen: Boolean) {
        val current = shown
        if (dialogOpen && current != null) waiting.add(0, current)
        shown = null
    }
}
