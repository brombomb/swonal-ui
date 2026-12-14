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

    /** A record file in a temp directory that mimics AtomicFile, with faults to inject. */
    private class TempRecordFile(dir: java.io.File) : PendingPowerRecord.RecordFile {
        override val base = java.io.File(dir, "pending_power_record")
        private val backup = java.io.File(base.path + ".bak")
        var deleteDoesNothing = false
        var deleteLeavesBackup = false

        override fun read(): ByteArray? = when {
            backup.exists() -> backup.readBytes() // AtomicFile restores a leftover backup
            base.exists() -> base.readBytes()
            else -> null
        }

        /** finishWrite() "succeeds" but leaves the earlier record's backup behind. */
        var backupSurvivesWrite = false
        /** finishWrite() "succeeds" but the base file doesn't hold what was written. */
        var writeLandsDifferently = false

        override fun write(bytes: ByteArray): Boolean {
            if (backupSurvivesWrite && base.exists()) base.copyTo(backup, overwrite = true)
            base.writeBytes(if (writeLandsDifferently) bytes.copyOf(bytes.size - 1) else bytes)
            return true
        }

        override fun delete() {
            if (deleteDoesNothing) return
            if (deleteLeavesBackup && base.exists()) base.copyTo(backup, overwrite = true)
            base.delete()
            if (!deleteLeavesBackup) backup.delete()
        }
    }

    private fun fileStore(file: PendingPowerRecord.RecordFile, legacy: PendingPowerRecord.Stored? = null) =
        PendingPowerRecord.FileStore(file, bootId = { "boot-1" }, elapsedMs = { 1_000L }, legacyRead = { legacy })

    @Test
    fun `the record file round-trips, and a rollback deletes it from the disk`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val file = TempRecordFile(dir)
        val store = fileStore(file)
        assertTrue(store.write(PendingPowerRecord.Phase.DISPATCH_POSSIBLE))
        assertEquals(PendingPowerRecord.Stored("boot-1", 1_000L, "DISPATCH_POSSIBLE"), store.read())
        assertTrue(PendingPowerRecord.restore(store, "boot-1", 2_000L))
        assertTrue(PendingPowerRecord.discard(store))
        assertFalse(file.base.exists())
        assertFalse(PendingPowerRecord.restore(store, "boot-1", 2_000L))
    }

    @Test
    fun `a delete that leaves the record on disk is a failed rollback, and the record still holds`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val file = TempRecordFile(dir)
        val store = fileStore(file)
        store.write(PendingPowerRecord.Phase.DISPATCH_POSSIBLE)
        file.deleteDoesNothing = true
        assertFalse(PendingPowerRecord.discard(store))
        assertTrue(PendingPowerRecord.restore(fileStore(TempRecordFile(dir)), "boot-1", 2_000L))
    }

    @Test
    fun `a backup file left behind is a failed rollback, and the record still holds`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val file = TempRecordFile(dir)
        val store = fileStore(file)
        store.write(PendingPowerRecord.Phase.DISPATCH_POSSIBLE)
        file.deleteLeavesBackup = true
        assertFalse(PendingPowerRecord.discard(store))
        assertFalse(file.base.exists())
        // A later process reads the backup, as AtomicFile does.
        assertTrue(PendingPowerRecord.restore(fileStore(TempRecordFile(dir)), "boot-1", 2_000L))
    }

    @Test
    fun `a record from an older build, kept in preferences without a phase, still holds the motor`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val legacy = PendingPowerRecord.Stored("boot-1", 1_000L, null)
        assertTrue(PendingPowerRecord.restore(fileStore(TempRecordFile(dir), legacy), "boot-1", 2_000L))
        assertFalse(PendingPowerRecord.restore(fileStore(TempRecordFile(dir), legacy.copy(bootId = "boot-0")), "boot-1", 2_000L))
    }

    @Test
    fun `a write that leaves a backup behind isn't saved, so the restart is refused`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val file = TempRecordFile(dir)
        val store = fileStore(file)
        assertTrue(store.write(Phase.PREPARING))
        file.backupSurvivesWrite = true
        // The DISPATCH_POSSIBLE write "succeeded", but the PREPARING backup survived it.
        assertFalse(store.write(Phase.DISPATCH_POSSIBLE))
        // A later process would read that backup (PREPARING) and discard it: so this must not go ahead.
        assertEquals("PREPARING", store.read()?.phase)
        assertEquals(
            PowerActionLockPolicy.BeforeCommand.REFUSE_RECORD_NOT_SAVED,
            kotlinx.coroutines.runBlocking {
                PowerActionLockPolicy.recordDispatchAndRecheck(
                    listening = true,
                    recordDispatch = { store.write(Phase.DISPATCH_POSSIBLE) },
                    weightReportedOn = { false },
                    ownershipUncertain = { false },
                    requestLock = { PowerActionLockPolicy.LockAnswer.NO_ANSWER },
                    confirmOffAfterLock = { true },
                    endpointChanged = { false }
                )
            }
        )
    }

    @Test
    fun `a write that doesn't read back what was written isn't saved`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val file = TempRecordFile(dir)
        val store = fileStore(file)
        file.writeLandsDifferently = true
        assertFalse(store.write(Phase.DISPATCH_POSSIBLE))
        file.writeLandsDifferently = false
        assertTrue(store.write(Phase.DISPATCH_POSSIBLE))
    }

    @Test
    fun `the record is synced before the write is finished`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val file = SyncedRecordFile(dir) { it.sync() }
        val store = fileStore(file)
        assertTrue(store.write(Phase.DISPATCH_POSSIBLE))
        assertEquals(1, file.syncs)
        assertEquals("DISPATCH_POSSIBLE", store.read()?.phase)
    }

    @Test
    fun `a failed sync isn't saved - the restart is refused, and the previous record is back with nothing left over`(
        @org.junit.jupiter.api.io.TempDir dir: java.io.File
    ) {
        val file = SyncedRecordFile(dir) { it.sync() }
        val store = fileStore(file)
        assertTrue(store.write(Phase.PREPARING))
        file.sync = { throw java.io.SyncFailedException("sync failed") }
        assertFalse(store.write(Phase.DISPATCH_POSSIBLE))
        // failWrite put the previous record back, and no backup is left over.
        assertEquals("PREPARING", store.read()?.phase)
        assertTrue(file.base.exists())
        assertFalse(java.io.File(file.base.path + ".bak").exists())
        assertFalse(java.io.File(file.base.path + ".new").exists())
        // So the command isn't dispatched.
        assertEquals(
            PowerActionLockPolicy.BeforeCommand.REFUSE_RECORD_NOT_SAVED,
            kotlinx.coroutines.runBlocking {
                PowerActionLockPolicy.recordDispatchAndRecheck(
                    listening = true,
                    recordDispatch = { store.write(Phase.DISPATCH_POSSIBLE) },
                    weightReportedOn = { false },
                    ownershipUncertain = { false },
                    requestLock = { PowerActionLockPolicy.LockAnswer.NO_ANSWER },
                    confirmOffAfterLock = { true },
                    endpointChanged = { false }
                )
            }
        )
    }

    @Test
    fun `a record that can't be read holds the motor, says so, and isn't cleared`() {
        var cleared = false
        var told = false
        val unreadable = object : PendingPowerRecord.Store {
            override fun read(): PendingPowerRecord.Stored? = throw java.io.IOException("I/O error")
            override fun write(phase: Phase): Boolean = true
            override fun clear(): Boolean {
                cleared = true
                return true
            }
        }
        val restored = runCatching { PendingPowerRecord.restore(unreadable, "boot-1", 2_000L) { told = true } }
        assertNull(restored.exceptionOrNull(), "a read failure doesn't escape the restore")
        assertTrue(restored.getOrThrow(), "an unreadable record holds the motor (fail closed)")
        assertTrue(told, "the lifter is told")
        assertFalse(cleared, "the next kiosk process reads it again")
    }

    @Test
    fun `an older build's record whose removal fails isn't cleared`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        var legacyGone = false
        val store = PendingPowerRecord.FileStore(
            TempRecordFile(dir),
            bootId = { "boot-1" },
            elapsedMs = { 1_000L },
            legacyRead = { PendingPowerRecord.Stored("boot-1", 1_000L, null) },
            legacyClear = { legacyGone }
        )
        assertFalse(store.clear())
        assertFalse(PendingPowerRecord.discard(store))
        legacyGone = true
        assertTrue(store.clear())
    }

    @Test
    fun `no record file and no backup is no record`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val base = java.io.File(dir, "pending_power_record")
        assertNull(PendingPowerRecord.readOrAbsent(base) { throw java.io.FileNotFoundException(base.path) })
    }

    @Test
    fun `a record file that exists but can't be opened holds the motor`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        // A directory at the record's path: it exists, and opening it throws FileNotFoundException.
        val base = java.io.File(dir, "pending_power_record").apply { mkdirs() }
        val read = runCatching { PendingPowerRecord.readOrAbsent(base) { base.readBytes() } }
        assertTrue(read.exceptionOrNull() is java.io.IOException, "an inaccessible record isn't absent: $read")
        assertHolds(base) { base.readBytes() }
    }

    @Test
    fun `a backup that exists but can't be restored holds the motor`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val base = java.io.File(dir, "pending_power_record")
        java.io.File(base.path + ".bak").writeText("boot-1\n1000\nDISPATCH_POSSIBLE")
        // AtomicFile couldn't move the backup into place, so opening the base file fails.
        val read = runCatching { PendingPowerRecord.readOrAbsent(base) { throw java.io.FileNotFoundException(base.path) } }
        assertTrue(read.exceptionOrNull() is java.io.IOException, "an inaccessible backup isn't absent: $read")
        assertHolds(base) { throw java.io.FileNotFoundException(base.path) }
    }

    /** Restore through the file store, the record read through [read]: it holds, and says so. */
    private fun assertHolds(baseFile: java.io.File, readBytes: () -> ByteArray) {
        val file = object : PendingPowerRecord.RecordFile {
            override val base = baseFile
            override fun read(): ByteArray? = PendingPowerRecord.readOrAbsent(baseFile, readBytes)
            override fun write(bytes: ByteArray): Boolean = true
            override fun delete() {}
        }
        var told = false
        val store = PendingPowerRecord.FileStore(file, bootId = { "boot-1" }, elapsedMs = { 2_000L })
        assertTrue(PendingPowerRecord.restore(store, "boot-1", 2_000L) { told = true }, "held until reboot")
        assertTrue(told)
    }

    @Test
    fun `an empty or truncated record can't tell its boot, so it holds and isn't cleared`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        for (bytes in listOf("", "boot-1", "boot-1\n", "boot-1\nabc")) {
            val file = TempRecordFile(dir)
            file.base.writeText(bytes)
            val store = PendingPowerRecord.FileStore(file, bootId = { "boot-2" }, elapsedMs = { 2_000L })
            var told = false
            assertTrue(PendingPowerRecord.restore(store, "boot-2", 2_000L) { told = true }, "'$bytes' holds")
            assertTrue(told, "'$bytes' is reported unreadable")
            assertTrue(file.base.exists(), "'$bytes' isn't cleared")
        }
    }

    @Test
    fun `a complete record from an older boot is still cleared, with or without a boot ID`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val file = TempRecordFile(dir)
        file.base.writeText("boot-1\n5000\nDISPATCH_POSSIBLE")
        val store = PendingPowerRecord.FileStore(file, bootId = { "boot-2" }, elapsedMs = { 2_000L })
        assertFalse(PendingPowerRecord.restore(store, "boot-2", 2_000L))
        assertFalse(file.base.exists())
        // No boot ID written (it couldn't be read): the uptime decides. 5 s then, 2 s now: a reboot.
        file.base.writeText("\n5000\nDISPATCH_POSSIBLE")
        assertFalse(PendingPowerRecord.restore(store, null, 2_000L))
        // 1 s then, 2 s now: same boot, held.
        file.base.writeText("\n1000\nDISPATCH_POSSIBLE")
        assertTrue(PendingPowerRecord.restore(store, null, 2_000L))
    }
}
