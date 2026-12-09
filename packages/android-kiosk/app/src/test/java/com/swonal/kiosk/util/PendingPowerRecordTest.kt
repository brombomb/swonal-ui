package com.swonal.kiosk.util

import com.swonal.kiosk.util.PendingPowerRecord.Phase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PendingPowerRecordTest {
    private val store = PendingPowerRecord.InMemoryStore()

    /** The next kiosk process in the same boot, at a later uptime. */
    private fun restoreAfterProcessDeath() = PendingPowerRecord.restore(store, store.bootId, store.elapsedMs + 5_000L)

    @Test
    fun `a kiosk death while preparing leaves nothing locked, and the record is discarded`() {
        // Written before the wait for a late reply or a veto; the command was never dispatched.
        assertTrue(store.write(Phase.PREPARING))
        assertFalse(restoreAfterProcessDeath())
        assertNull(store.stored)
        assertFalse(restoreAfterProcessDeath())
    }

    @Test
    fun `a kiosk death once the command may have been dispatched keeps the motor locked`() {
        store.write(Phase.PREPARING)
        // Upgraded immediately before the root command.
        assertTrue(store.write(Phase.DISPATCH_POSSIBLE))
        assertTrue(restoreAfterProcessDeath())
        assertEquals(Phase.DISPATCH_POSSIBLE.name, store.stored?.phase)
        // Still kept by every later process in this boot.
        assertTrue(restoreAfterProcessDeath())
    }

    @Test
    fun `a record without a readable phase keeps the motor locked`() {
        // Written before phases existed, or a phase this version doesn't know.
        for (phase in listOf(null, "SOMETHING_ELSE")) {
            store.stored = PendingPowerRecord.Stored(store.bootId, store.elapsedMs, phase)
            assertTrue(restoreAfterProcessDeath(), "phase $phase")
        }
    }

    @Test
    fun `a record from another boot is discarded in either phase`() {
        for (phase in Phase.values()) {
            store.write(phase)
            assertFalse(PendingPowerRecord.restore(store, "boot-2", store.elapsedMs + 5_000L), "phase $phase")
            assertNull(store.stored)
        }
        // Without boot IDs: a smaller uptime means a reboot; unsure means the same boot.
        store.bootId = ""
        store.write(Phase.DISPATCH_POSSIBLE)
        assertFalse(PendingPowerRecord.restore(store, null, store.elapsedMs - 1L))
        store.write(Phase.DISPATCH_POSSIBLE)
        assertTrue(PendingPowerRecord.restore(store, null, store.elapsedMs))
    }

    @Test
    fun `no record restores nothing`() {
        assertFalse(restoreAfterProcessDeath())
    }

    @Test
    fun `a rollback clears the record, retrying a failed clear`() {
        val store = PendingPowerRecord.InMemoryStore()
        store.write(PendingPowerRecord.Phase.DISPATCH_POSSIBLE)
        store.failClears = 2
        assertTrue(PendingPowerRecord.discard(store))
        assertNull(store.stored)
        // So a later kiosk process in this boot doesn't keep the motor locked.
        assertFalse(PendingPowerRecord.restore(store, "boot-1", 2_000L))
    }

    @Test
    fun `a rollback whose clear keeps failing reports it, and the record still holds the motor`() {
        val store = PendingPowerRecord.InMemoryStore()
        store.write(PendingPowerRecord.Phase.DISPATCH_POSSIBLE)
        store.failClears = 3
        assertFalse(PendingPowerRecord.discard(store))
        // The caller keeps holding; a later process in this boot would too.
        assertTrue(PendingPowerRecord.restore(store, "boot-1", 2_000L))
    }
}
