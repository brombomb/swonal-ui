package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SummaryQueueTest {

    @Test
    fun aSummaryRefusedWhileAnotherShowsWaitsAndTheOpenOneIsRestoredFirst() {
        val q = SummaryQueue<String>()
        q.enqueue("A")
        q.opened(q.next()!!)
        // Workout B finishes while A's dialog is still up: B waits, A stays the shown one.
        q.enqueue("B")
        assertEquals("A", q.shown)
        assertEquals(listOf("B"), q.pending)
        // Lock engages with A open: A goes back in front of B.
        q.takeBackForLock(dialogOpen = true)
        assertNull(q.shown)
        assertEquals(listOf("A", "B"), q.pending)
        // After the unlock they show in order.
        q.opened(q.next()!!)
        assertEquals("A", q.shown)
        assertEquals("B", q.next())
    }

    @Test
    fun aClosedSummaryIsNotRestoredByTheLock() {
        val q = SummaryQueue<String>()
        q.enqueue("A")
        q.opened("A")
        q.takeBackForLock(dialogOpen = false)
        assertEquals(emptyList<String>(), q.pending)
        assertNull(q.next())
    }

    @Test
    fun nextStaysQueuedUntilOpened() {
        val q = SummaryQueue(pending = listOf("A", "B"), shown = null)
        assertEquals("A", q.next())
        assertEquals("A", q.next())
        q.opened("A")
        assertEquals(listOf("B"), q.pending)
    }
}
