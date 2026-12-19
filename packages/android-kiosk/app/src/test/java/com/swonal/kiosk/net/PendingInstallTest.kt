package com.swonal.kiosk.net

import com.swonal.kiosk.util.MaintenanceLockKeeper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PendingInstallTest {

    private class MapStore : PendingInstall.Store {
        var value: String? = null
        override fun read(): String? = value
        override fun write(value: String): Boolean { this.value = value; return true }
        override fun clear(): Boolean { value = null; return true }
    }

    /** What a kiosk process starting after the update's process died does with [store]. */
    private fun startup(store: PendingInstall.Store, bootId: String?, elapsedMs: Long, stampNow: String?): PendingInstall.Startup {
        val record = PendingInstall.decode(store.read())
        val sameBoot = record != null && PendingInstall.sameBoot(record, bootId, elapsedMs)
        return PendingInstall.decideAtStartup(record, sameBoot, record?.let { AppUpdateManager.compareApkStamps(it.stampBefore, stampNow) } ?: InstalledApk.UNKNOWN)
    }

    @Test
    fun `a kiosk that dies before the record is written releases as before`() {
        val store = MapStore()
        // The update's process died before PendingInstall.write: nothing was swapped or installed yet.
        assertEquals(PendingInstall.Startup.NONE, startup(store, "boot-a", 10_000L, "10/1000"))
    }

    @Test
    fun `a kiosk that dies after the record is written never releases the lock on it`() {
        val store = MapStore()
        assertTrue(PendingInstall.write(store, "10/1000", restartDaemon = true, bootId = "boot-a", elapsedMs = 5_000L))

        // Same boot, the old APK still runs: pm install may still be running.
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 9_000L, "10/1000"))
        // Same boot, the APK can't be read.
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 9_000L, null))
        // Same boot, the new APK runs (it replaced the update's process): hand off to the new daemon.
        assertEquals(PendingInstall.Startup.HANDOFF, startup(store, "boot-a", 9_000L, "11/2000"))
        // After a reboot nothing is pending any more.
        assertEquals(PendingInstall.Startup.CLEAR, startup(store, "boot-b", 9_000L, "10/1000"))
        assertEquals(PendingInstall.Startup.CLEAR, startup(store, "boot-b", 9_000L, "11/2000"))
    }

    @Test
    fun `without a boot id the uptime decides, and an unsure or unreadable record stays locked`() {
        val store = MapStore()
        PendingInstall.write(store, "10/1000", restartDaemon = false, bootId = null, elapsedMs = 5_000L)
        assertEquals(PendingInstall.Record("", 5_000L, "10/1000", restartDaemon = false), PendingInstall.decode(store.read()))

        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, null, 6_000L, "10/1000"), "uptime grew: same boot")
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 6_000L, "10/1000"), "one boot id missing: uptime")
        assertEquals(PendingInstall.Startup.CLEAR, startup(store, null, 1_000L, "10/1000"), "uptime went back: rebooted")

        store.value = "garbage"
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 6_000L, "10/1000"))
        assertNull(PendingInstall.decode(null))
    }

    private val lockedPhase = com.swonal.kiosk.util.PendingPowerRecord.Phase.DISPATCH_POSSIBLE

    private class RecordStore(
        var writeSucceeds: Boolean,
        val bootId: String = "boot-a",
        val elapsedMs: Long = 9_000L
    ) : com.swonal.kiosk.util.PendingPowerRecord.Store {
        var stored: com.swonal.kiosk.util.PendingPowerRecord.Stored? = null
        override fun read(): com.swonal.kiosk.util.PendingPowerRecord.Stored? = stored
        override fun write(phase: com.swonal.kiosk.util.PendingPowerRecord.Phase): Boolean {
            if (!writeSucceeds) return false
            stored = com.swonal.kiosk.util.PendingPowerRecord.Stored(bootId, elapsedMs, phase.name)
            return true
        }
        override fun clear(): Boolean {
            stored = null
            return true
        }
    }

    @Test
    fun `the reboot marker reports whether its write reached the disk`() {
        val power = com.swonal.kiosk.util.DevicePower
        val failing = RecordStore(writeSucceeds = false)
        assertFalse(power.recordWrite(failing, lockedPhase))
        assertNull(failing.stored)

        val working = RecordStore(writeSucceeds = true)
        assertTrue(power.recordWrite(working, lockedPhase))
        assertEquals(lockedPhase.name, working.stored?.phase)
    }

    @Test
    fun `a reboot marker whose write failed doesn't count as on disk`() {
        val power = com.swonal.kiosk.util.DevicePower
        val store = RecordStore(writeSucceeds = false)
        assertFalse(power.recordWrite(store, lockedPhase))
        assertNull(store.stored)
        assertFalse(power.markedThisBoot(store, "boot-a", 9_500L))
        // So a committed install that wasn't handed over hands off; it isn't cleared on a failed write.
        val record = PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true)
        assertEquals(
            PendingInstall.Startup.HANDOFF,
            PendingInstall.decideAtStartup(record, sameBoot = true, InstalledApk.NEW, rebootLocked = power.markedThisBoot(store, "boot-a", 9_500L))
        )

        // Once a write reaches the disk, it counts.
        store.writeSucceeds = true
        assertTrue(power.recordWrite(store, lockedPhase))
        assertTrue(power.markedThisBoot(store, "boot-a", 9_700L))
    }

    /** A record store whose reads follow [reads] in turn: a record, null (none), or an I/O error. */
    private class ScriptedReads(vararg reads: Any?) : com.swonal.kiosk.util.PendingPowerRecord.Store {
        private val left = ArrayDeque(reads.toList())
        override fun read(): com.swonal.kiosk.util.PendingPowerRecord.Stored? = when (val next = left.removeFirst()) {
            is Throwable -> throw next
            else -> next as com.swonal.kiosk.util.PendingPowerRecord.Stored?
        }
        override fun write(phase: com.swonal.kiosk.util.PendingPowerRecord.Phase): Boolean = false
        override fun clear(): Boolean = true
    }

    @Test
    fun `a reboot marker whose read throws anything reads as not marked, so a committed install hands off`() {
        val power = com.swonal.kiosk.util.DevicePower
        val record = PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true)
        val failures = listOf(
            java.io.IOException("can't be opened"),
            ClassCastException("a legacy preference of another type"),
            SecurityException("no access"),
            IllegalStateException("anything else")
        )
        for (failure in failures) {
            assertFalse(power.markedThisBoot(ScriptedReads(failure), "boot-a", 9_500L), "$failure")
            assertEquals(
                PendingInstall.Startup.HANDOFF,
                PendingInstall.decideAtStartup(
                    record, sameBoot = true, InstalledApk.NEW, rebootLocked = power.markedThisBoot(ScriptedReads(failure), "boot-a", 9_500L)
                ),
                "$failure"
            )
        }
    }

    @Test
    fun `a committed install's record is cleared only on a reboot marker that was read, handed over or not`() {
        val power = com.swonal.kiosk.util.DevicePower
        val thisBootsLock = com.swonal.kiosk.util.PendingPowerRecord.Stored("boot-a", 9_000L, lockedPhase.name)
        val markers = mapOf(
            "marked" to { ScriptedReads(thisBootsLock) },
            "not marked" to { ScriptedReads(null) },
            "unreadable" to { ScriptedReads(java.io.IOException("can't be opened")) }
        )
        val expected = mapOf(
            // Handed over: the earlier process saw its marker reach the disk.
            (true to "marked") to PendingInstall.Startup.CLEAR,
            (true to "not marked") to PendingInstall.Startup.CLEAR,
            (true to "unreadable") to PendingInstall.Startup.LOCK_UNTIL_REBOOT,
            // Not handed over: a marker this process can't see never clears it.
            (false to "marked") to PendingInstall.Startup.CLEAR,
            (false to "not marked") to PendingInstall.Startup.HANDOFF,
            (false to "unreadable") to PendingInstall.Startup.HANDOFF
        )
        assertEquals(
            com.swonal.kiosk.util.DevicePower.RebootMarker.UNKNOWN,
            power.markerThisBoot(markers.getValue("unreadable")(), "boot-a", 9_500L)
        )
        assertEquals(
            com.swonal.kiosk.util.DevicePower.RebootMarker.NOT_MARKED,
            power.markerThisBoot(markers.getValue("not marked")(), "boot-a", 9_500L)
        )
        assertEquals(
            com.swonal.kiosk.util.DevicePower.RebootMarker.MARKED,
            power.markerThisBoot(markers.getValue("marked")(), "boot-a", 9_500L)
        )
        for ((key, startup) in expected) {
            val (handedOver, markerName) = key
            val record = PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true, handedOver = handedOver)
            val marker = power.markerThisBoot(markers.getValue(markerName)(), "boot-a", 9_500L)
            assertEquals(
                startup,
                PendingInstall.decideAtStartup(
                    record, sameBoot = true, InstalledApk.NEW,
                    rebootLocked = marker == com.swonal.kiosk.util.DevicePower.RebootMarker.MARKED,
                    markerUnknown = marker == com.swonal.kiosk.util.DevicePower.RebootMarker.UNKNOWN
                ),
                "handedOver=$handedOver marker=$markerName"
            )
            // With the old APK, or from an earlier boot, the marker changes nothing.
            assertEquals(
                PendingInstall.Startup.LOCK_UNTIL_REBOOT,
                PendingInstall.decideAtStartup(record, sameBoot = true, InstalledApk.OLD, markerUnknown = marker == com.swonal.kiosk.util.DevicePower.RebootMarker.UNKNOWN)
            )
            assertEquals(
                PendingInstall.Startup.CLEAR,
                PendingInstall.decideAtStartup(record, sameBoot = false, InstalledApk.NEW, markerUnknown = marker == com.swonal.kiosk.util.DevicePower.RebootMarker.UNKNOWN)
            )
        }
        // The startup recovery passes the marker's three states through.
        val manager = File("src/main/java/com/swonal/kiosk/net/AppUpdateManager.kt").readText().replace("\r\n", "\n")
        assertTrue(manager.contains("val marker = com.swonal.kiosk.util.DevicePower.rebootMarker(context)"), "rebootMarker")
        assertTrue(manager.contains("rebootLocked = marker == com.swonal.kiosk.util.DevicePower.RebootMarker.MARKED,"), "MARKED")
        assertTrue(manager.contains("markerUnknown = marker == com.swonal.kiosk.util.DevicePower.RebootMarker.UNKNOWN"), "UNKNOWN")
    }

    @Test
    fun `an unreadable reboot marker never clears a committed install, and a held lock defers its handoff to a later process`() = runVirtual {
        val power = com.swonal.kiosk.util.DevicePower
        val record = PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true)
        val thisBootsLock = com.swonal.kiosk.util.PendingPowerRecord.Stored("boot-a", 9_000L, lockedPhase.name)
        val unreadable = java.io.IOException("can't be opened")
        fun decide(store: com.swonal.kiosk.util.PendingPowerRecord.Store) = PendingInstall.decideAtStartup(
            record, sameBoot = true, InstalledApk.NEW, rebootLocked = power.markedThisBoot(store, "boot-a", 9_500L)
        )

        // (a) The restore holds a lock until reboot (it read this boot's marker, or couldn't read the
        // record), then the recovery's own read fails. The decision is HANDOFF, not CLEAR, but with the
        // lock held no handoff runs: no restart, no "confirmed", no release, and the record is kept.
        for (store in listOf(ScriptedReads(thisBootsLock, unreadable), ScriptedReads(unreadable, unreadable))) {
            val held = com.swonal.kiosk.util.PendingPowerRecord.restore(store, "boot-a", 9_500L)
            assertTrue(held)
            assertEquals(PendingInstall.Startup.HANDOFF, decide(store))
            assertFalse(PendingInstall.runsHandoffAtStartup(lockedUntilReboot = held))
        }

        // (b) A later process of the same boot reads no marker (cleanly absent), so it doesn't hold the
        // lock: it runs the full handoff, which restarts the daemon and is confirmed only once the
        // daemon runs from the new tree and holds the lock. Before that it isn't, so nothing unlocks.
        val absent = ScriptedReads(null, null)
        val held = com.swonal.kiosk.util.PendingPowerRecord.restore(absent, "boot-a", 9_500L)
        assertFalse(held)
        assertEquals(PendingInstall.Startup.HANDOFF, decide(absent))
        assertTrue(PendingInstall.runsHandoffAtStartup(lockedUntilReboot = held))
        var restarts = 0
        val oldDaemonStillRuns = PendingInstall.confirmDaemonHandoff(
            restartDaemon = record.restartDaemon,
            requestRestart = { restarts++ },
            daemonTree = { DaemonTree.OTHER },
            daemonLocked = { true },
            nowMs = { testScheduler.currentTime }
        )
        assertFalse(oldDaemonStillRuns, "not confirmed while the daemon runs from another tree")
        assertEquals(1, restarts, "the full handoff asks for the daemon restart")
        val newDaemonRuns = PendingInstall.confirmDaemonHandoff(
            restartDaemon = record.restartDaemon,
            requestRestart = { },
            daemonTree = { DaemonTree.CURRENT },
            daemonLocked = { true },
            nowMs = { testScheduler.currentTime }
        )
        assertTrue(newDaemonRuns)
    }

    @Test
    fun `a Restart never writes an install's reboot lock down to preparing`() {
        val power = com.swonal.kiosk.util.DevicePower
        val preparing = com.swonal.kiosk.util.PendingPowerRecord.Phase.PREPARING
        val installLock = AtomicBoolean(false)
        try {
            // No install lock: the attempt's own phase.
            val store = RecordStore(writeSucceeds = true)
            assertTrue(power.recordWrite(store, preparing) { installLock.get() })
            assertEquals("PREPARING", store.stored?.phase)

            // An install holds the motor locked until reboot: dispatch-possible, which no later process discards.
            installLock.set(true)
            assertTrue(power.recordWrite(store, preparing) { installLock.get() })
            assertEquals("DISPATCH_POSSIBLE", store.stored?.phase)
        } finally {
            power.recordWrite(RecordStore(writeSucceeds = true), lockedPhase)
        }
    }

    /**
     * A store whose next write or clear (the Restart's) lets an install run on another thread right
     * then: the install sets its flag and writes its record, as the install paths do. With the check
     * and the write under one lock, the install's write waits for the Restart's and lands after it.
     */
    private fun installDuring(store: RecordStore, installLock: AtomicBoolean): Pair<Thread, java.util.concurrent.CountDownLatch> {
        val done = java.util.concurrent.CountDownLatch(1)
        val flagged = java.util.concurrent.CountDownLatch(1)
        val install = Thread {
            installLock.set(true)
            flagged.countDown()
            com.swonal.kiosk.util.DevicePower.recordWrite(store, lockedPhase) { installLock.get() }
            done.countDown()
        }
        install.start()
        assertTrue(flagged.await(5, TimeUnit.SECONDS), "the install set its flag")
        return install to done
    }

    @Test
    fun `an install that locks while a Restart writes its record still ends on disk`() {
        val power = com.swonal.kiosk.util.DevicePower
        val installLock = AtomicBoolean(false)
        var install: Pair<Thread, java.util.concurrent.CountDownLatch>? = null
        val store = object : com.swonal.kiosk.util.PendingPowerRecord.Store {
            val inner = RecordStore(writeSucceeds = true)
            override fun read() = inner.read()
            override fun clear() = inner.clear()
            override fun write(phase: com.swonal.kiosk.util.PendingPowerRecord.Phase): Boolean {
                if (install == null) {
                    install = installDuring(inner, installLock)
                    // The install can't write while the Restart's write holds the lock.
                    assertFalse(install!!.second.await(300, TimeUnit.MILLISECONDS), "the install's write waited")
                }
                return inner.write(phase)
            }
        }
        try {
            assertTrue(power.recordWrite(store, com.swonal.kiosk.util.PendingPowerRecord.Phase.PREPARING) { installLock.get() })
            assertTrue(install!!.second.await(5, TimeUnit.SECONDS))
            install!!.first.join(5_000L)
            assertEquals("DISPATCH_POSSIBLE", store.inner.stored?.phase, "the install's record is the last write")
        } finally {
            power.recordWrite(RecordStore(writeSucceeds = true), lockedPhase)
        }
    }

    @Test
    fun `a Restart's rollback never clears an install's reboot lock`() {
        val power = com.swonal.kiosk.util.DevicePower
        val installLock = AtomicBoolean(false)
        try {
            // No install lock: cleared, and the motor isn't held any more.
            val store = RecordStore(writeSucceeds = true)
            power.lockedUntilReboot.set(true)
            assertTrue(store.write(com.swonal.kiosk.util.PendingPowerRecord.Phase.PREPARING))
            assertTrue(power.clearRecord(store) { installLock.get() })
            assertNull(store.stored)
            assertFalse(power.lockedUntilReboot.get())

            // An install holds it: not cleared, and the attempt keeps holding (false).
            installLock.set(true)
            power.lockedUntilReboot.set(true)
            assertTrue(store.write(lockedPhase))
            assertFalse(power.clearRecord(store) { installLock.get() })
            assertEquals("DISPATCH_POSSIBLE", store.stored?.phase)
            assertTrue(power.lockedUntilReboot.get())

            // The install locks while the clear runs: its write lands after the clear, and the motor stays held.
            installLock.set(false)
            var install: Pair<Thread, java.util.concurrent.CountDownLatch>? = null
            val racing = object : com.swonal.kiosk.util.PendingPowerRecord.Store {
                val inner = RecordStore(writeSucceeds = true).apply { write(com.swonal.kiosk.util.PendingPowerRecord.Phase.PREPARING) }
                override fun read() = inner.read()
                override fun write(phase: com.swonal.kiosk.util.PendingPowerRecord.Phase) = inner.write(phase)
                override fun clear(): Boolean {
                    if (install == null) {
                        install = installDuring(inner, installLock)
                        assertFalse(install!!.second.await(300, TimeUnit.MILLISECONDS), "the install's write waited")
                    }
                    return inner.clear()
                }
            }
            assertFalse(power.clearRecord(racing) { installLock.get() }, "the install locked meanwhile: keep holding")
            assertTrue(power.lockedUntilReboot.get())
            assertTrue(install!!.second.await(5, TimeUnit.SECONDS))
            install!!.first.join(5_000L)
            assertEquals("DISPATCH_POSSIBLE", racing.inner.stored?.phase, "the install's record is back on disk")
        } finally {
            power.lockedUntilReboot.set(false)
            power.recordWrite(RecordStore(writeSucceeds = true), lockedPhase)
        }
    }

    @Test
    fun `the pending record is handed over only once the reboot marker is on disk`() {
        val store = MapStore()
        assertTrue(PendingInstall.write(store, "10/1000", restartDaemon = true, bootId = "boot-a", elapsedMs = 5_000L))
        val recorded = store.value

        // The marker's write failed: the record stays, and the next process still locks the motor.
        val marker = RecordStore(writeSucceeds = false)
        val mark = { com.swonal.kiosk.util.DevicePower.recordWrite(marker, lockedPhase) }
        assertFalse(PendingInstall.handOverToRebootLock(store, mark))
        assertEquals(recorded, store.value)
        assertNull(marker.stored)
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 9_500L, "10/1000"))
        // The same after a handoff that wasn't confirmed: the new APK runs, so the next process hands off again.
        assertEquals(PendingInstall.Startup.HANDOFF, startup(store, "boot-a", 9_500L, "11/2000"))

        // A marker write that throws counts as not on disk.
        assertFalse(PendingInstall.handOverToRebootLock(store) { throw java.io.IOException("disk full") })
        assertEquals(recorded, store.value)

        // Once the marker is on disk, the record is marked handed over and kept: the marker keeps the
        // motor locked from then on, and the record says the install may still commit.
        marker.writeSucceeds = true
        assertTrue(PendingInstall.handOverToRebootLock(store, mark))
        assertEquals(PendingInstall.decode(recorded)!!.copy(handedOver = true), PendingInstall.decode(store.value))
        assertTrue(marker.stored != null)

        // Nothing recorded: only the marker is written.
        assertTrue(PendingInstall.handOverToRebootLock(null) { true })
        assertFalse(PendingInstall.handOverToRebootLock(null) { false })
    }

    @Test
    fun `a kiosk restarted right after the reboot marker is written keeps the relaunch armed`() {
        val store = MapStore()
        assertTrue(PendingInstall.write(store, "10/1000", restartDaemon = true, bootId = "boot-a", elapsedMs = 5_000L))
        // pm install's result was lost: the motor is locked until reboot, and the marker reached the disk.
        val marker = RecordStore(writeSucceeds = true)
        assertTrue(PendingInstall.handOverToRebootLock(store) { com.swonal.kiosk.util.DevicePower.recordWrite(marker, lockedPhase) })

        // The old APK restarts in this boot (its process died): the install may still commit and
        // replace it, so it stays locked and a fresh start doesn't cancel the relaunch alarm.
        val oldApk = startup(store, "boot-a", 9_500L, "10/1000")
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, oldApk)
        assertFalse(PendingInstall.relaunchAlarmMayBeCancelled(oldApk, updateInProgress = false, installMayCommit = false))
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 9_500L, null), "unreadable APK")
        // That process hands over again (its own lock): still there for the next one.
        assertTrue(PendingInstall.handOverToRebootLock(store) { true })
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 9_800L, "10/1000"))

        // The new APK replaced it: the install committed. No handoff (the marker keeps the motor locked
        // until reboot), the record can go, and so can the alarm.
        val newApk = startup(store, "boot-a", 9_900L, "11/2000")
        assertEquals(PendingInstall.Startup.CLEAR, newApk)
        assertTrue(PendingInstall.relaunchAlarmMayBeCancelled(newApk, updateInProgress = false, installMayCommit = false))
        // After a reboot, nothing is pending.
        assertEquals(PendingInstall.Startup.CLEAR, startup(store, "boot-b", 1_000L, "10/1000"))
    }

    @Test
    fun `the relaunch alarm is cancelled only when no install may still replace the process`() {
        for (decision in PendingInstall.Startup.values()) {
            val expected = decision != PendingInstall.Startup.LOCK_UNTIL_REBOOT
            assertEquals(expected, PendingInstall.relaunchAlarmMayBeCancelled(decision, updateInProgress = false, installMayCommit = false), "$decision")
            assertFalse(PendingInstall.relaunchAlarmMayBeCancelled(decision, updateInProgress = true, installMayCommit = false), "$decision, update running")
            assertFalse(PendingInstall.relaunchAlarmMayBeCancelled(decision, updateInProgress = false, installMayCommit = true), "$decision, install unsettled")
        }
    }

    @Test
    fun `a record round-trips, also without a stamp`() {
        val record = PendingInstall.Record("1b6f-9c", 123L, null, restartDaemon = true)
        assertEquals(record, PendingInstall.decode(PendingInstall.encode(record)))
        val withStamp = record.copy(stampBefore = "10/1700000000000", restartDaemon = false)
        assertEquals(withStamp, PendingInstall.decode(PendingInstall.encode(withStamp)))
        val handedOver = withStamp.copy(handedOver = true)
        assertEquals(handedOver, PendingInstall.decode(PendingInstall.encode(handedOver)))
        // A record written before handedOver existed (5 fields) reads as not handed over.
        assertEquals(withStamp, PendingInstall.decode("v1|1b6f-9c|123|0|10/1700000000000"))
    }

    @Test
    fun `the handoff requests the daemon restart and waits until the daemon runs from the new tree and is locked`() = runVirtual {
        val calls = mutableListOf<String>()
        val trees = listOf(DaemonTree.OTHER, DaemonTree.UNKNOWN, DaemonTree.CURRENT, DaemonTree.CURRENT)
        val locks = listOf(false, true)
        var tree = 0
        var lock = 0

        val confirmed = PendingInstall.confirmDaemonHandoff(
            restartDaemon = true,
            requestRestart = { calls += "restart" },
            daemonTree = { calls += "tree?"; trees[tree++] },
            daemonLocked = { calls += "lock"; locks[lock++] },
            nowMs = { testScheduler.currentTime }
        )

        assertTrue(confirmed)
        assertEquals(listOf("restart", "tree?", "tree?", "tree?", "lock", "tree?", "lock"), calls)
        assertEquals(3 * PendingInstall.HANDOFF_POLL_MS, testScheduler.currentTime)
    }

    @Test
    fun `a daemon that never runs from the new tree isn't confirmed, and nothing to hand off is confirmed at once`() = runVirtual {
        var restarts = 0
        val notConfirmed = PendingInstall.confirmDaemonHandoff(
            restartDaemon = true,
            requestRestart = { restarts++; throw IllegalStateException("su died") },
            daemonTree = { DaemonTree.OTHER },
            daemonLocked = { true },
            nowMs = { testScheduler.currentTime }
        )
        assertFalse(notConfirmed)
        assertEquals(1, restarts, "the restart is requested once")
        assertEquals(PendingInstall.HANDOFF_TIMEOUT_MS, testScheduler.currentTime)

        val start = testScheduler.currentTime
        val noDaemonUpdate = PendingInstall.confirmDaemonHandoff(
            restartDaemon = false,
            requestRestart = { restarts++ },
            daemonTree = { DaemonTree.OTHER },
            daemonLocked = { false },
            nowMs = { testScheduler.currentTime }
        )
        assertTrue(noDaemonUpdate)
        assertEquals(1, restarts)
        assertEquals(start, testScheduler.currentTime)
    }

    @Test
    fun `one deadline covers the restart request, the probes and the lock requests`() = runVirtual {
        val budgets = mutableListOf<Pair<String, Long>>()
        // Every root command and lock request hangs until it is cancelled.
        val notConfirmed = PendingInstall.confirmDaemonHandoff(
            restartDaemon = true,
            requestRestart = { budgets += "restart" to it; delay(PendingInstall.RESTART_REQUEST_TIMEOUT_MS) },
            daemonTree = { budgets += "tree?" to it; delay(PendingInstall.RESTART_REQUEST_TIMEOUT_MS); DaemonTree.CURRENT },
            daemonLocked = { budgets += "lock" to it; delay(Long.MAX_VALUE); true },
            nowMs = { testScheduler.currentTime }
        )
        assertFalse(notConfirmed)
        assertEquals(PendingInstall.HANDOFF_TIMEOUT_MS, testScheduler.currentTime, "not a moment past the deadline")
        // Each call got what was left of the one budget.
        assertEquals("restart" to PendingInstall.HANDOFF_TIMEOUT_MS, budgets.first())
        assertEquals("tree?" to PendingInstall.HANDOFF_TIMEOUT_MS - PendingInstall.RESTART_REQUEST_TIMEOUT_MS, budgets[1])
        assertEquals("lock" to PendingInstall.HANDOFF_TIMEOUT_MS - 2 * PendingInstall.RESTART_REQUEST_TIMEOUT_MS, budgets[2])
        assertEquals(3, budgets.size, "the hanging lock request used up the rest")

        // A tree probe that hangs past the deadline is cut off at it.
        val start = testScheduler.currentTime
        val probeHangs = PendingInstall.confirmDaemonHandoff(
            restartDaemon = true,
            requestRestart = { },
            daemonTree = { delay(Long.MAX_VALUE); DaemonTree.CURRENT },
            daemonLocked = { true },
            nowMs = { testScheduler.currentTime }
        )
        assertFalse(probeHangs)
        assertEquals(start + PendingInstall.HANDOFF_TIMEOUT_MS, testScheduler.currentTime)
    }

    @Test
    fun `a handoff leaves the lock to a power action that claimed it first, and unlocks with retries otherwise`() = runVirtual {
        val gate = PendingInstall.ReleaseGate()
        val events = mutableListOf<String>()

        // A Restart claimed the lock before the release: no unlock at all.
        val left = gate.release(
            prepare = { events += "keeper stopped" },
            powerActionOwns = { true },
            unlock = { events += "unlock"; true },
            finished = { events += "finished" }
        ) { events += "settle $it" }
        assertEquals(PendingInstall.Release.LEFT_TO_POWER_ACTION, left)
        assertEquals(listOf("keeper stopped", "settle LEFT_TO_POWER_ACTION", "finished"), events)

        // Two unlocks lost (one throws), the third acknowledged.
        events.clear()
        var tries = 0
        val start = testScheduler.currentTime
        val released = gate.release(
            prepare = { },
            powerActionOwns = { false },
            unlock = { tries++; if (tries == 1) throw java.io.IOException("refused"); tries == 3 },
            finished = { events += "finished" }
        ) { events += "settle $it" }
        assertEquals(PendingInstall.Release.RELEASED, released)
        assertEquals(3, tries)
        assertEquals(start + 2 * PendingInstall.UNLOCK_RETRY_MS, testScheduler.currentTime)
        assertEquals(listOf("settle RELEASED", "finished"), events)

        // Never acknowledged: the caller keeps the motor locked.
        tries = 0
        val notAcked = gate.release(
            prepare = { },
            powerActionOwns = { false },
            unlock = { tries++; false },
            finished = { }
        ) { }
        assertEquals(PendingInstall.Release.NOT_ACKNOWLEDGED, notAcked)
        assertEquals(PendingInstall.UNLOCK_ATTEMPTS, tries)
    }

    @Test
    fun `a power action that claims the lock during the release locks only after it is settled`() = runVirtual {
        val gate = PendingInstall.ReleaseGate()
        val events = mutableListOf<String>()
        var powerActionClaimed = false
        coroutineScope {
            launch {
                gate.release(
                    prepare = { },
                    powerActionOwns = { powerActionClaimed },
                    // The unlock is in flight when the power action claims the lock.
                    unlock = { delay(500); events += "unlock acknowledged"; true },
                    finished = { events += "handoff done" }
                ) { events += "settled" }
            }
            launch {
                delay(100)
                powerActionClaimed = true
                gate.await()
                events += "power action locks"
            }
        }
        assertEquals(listOf("unlock acknowledged", "settled", "handoff done", "power action locks"), events)
        // With no release running, nothing waits.
        val before = testScheduler.currentTime
        gate.await()
        assertEquals(before, testScheduler.currentTime)
    }

    /** A recovery decision under [PendingInstall.RebootLockClaim.decide] whose record [locks] until reboot or not. */
    private suspend fun PendingInstall.RebootLockClaim.recover(busy: () -> Boolean, locks: Boolean = true, read: suspend () -> Unit = {}): Boolean? =
        decide(busy, locksUntilReboot = { decided: Boolean -> decided }) { read(); locks }

    @Test
    fun `a recovery doesn't lock until reboot while an update runs, and that update still unlocks`() = runVirtual {
        val rebootLock = AtomicBoolean(false)
        val claim = PendingInstall.RebootLockClaim(rebootLock)
        val events = mutableListOf<String>()

        // An update already runs: the recovery leaves the record to it, and decides nothing.
        assertNull(claim.recover(busy = { true }))
        assertFalse(rebootLock.get())
        claim.finishUpdate(unlock = { events += "unlock" }, finished = { events += "update done" })
        assertEquals(listOf("unlock", "update done"), events)

        // With nothing running, a record that locks until reboot sets the lock; one that doesn't, doesn't.
        assertEquals(false, PendingInstall.RebootLockClaim(rebootLock).recover(busy = { false }, locks = false))
        assertFalse(rebootLock.get())
        assertEquals(true, claim.recover(busy = { false }))
        assertTrue(rebootLock.get())
    }

    @Test
    fun `an update that ends after a recovery locked the motor until reboot doesn't unlock it`() = runVirtual {
        val rebootLock = AtomicBoolean(false)
        val claim = PendingInstall.RebootLockClaim(rebootLock)
        val events = mutableListOf<String>()

        assertEquals(true, claim.recover(busy = { false }))
        claim.finishUpdate(unlock = { events += "unlock" }, finished = { events += "update done" })
        assertEquals(listOf("update done"), events)
        assertTrue(rebootLock.get())
    }

    @Test
    fun `a recovery decision waits for an update's unlock in flight, then sees the update gone`() = runVirtual {
        val claim = PendingInstall.RebootLockClaim(AtomicBoolean(false))
        val events = mutableListOf<String>()
        var updateRunning = true
        coroutineScope {
            launch {
                claim.finishUpdate(
                    unlock = { delay(500); events += "unlock acknowledged" },
                    finished = { updateRunning = false; events += "update done" }
                )
            }
            launch {
                delay(100)
                val decided = claim.recover(busy = { updateRunning })
                events += "recovery decided=$decided at ${testScheduler.currentTime}"
            }
        }
        // The lock until reboot is asked for after the update's unlock, so it is the newest state.
        assertEquals(listOf("unlock acknowledged", "update done", "recovery decided=true at 500"), events)
    }

    @Test
    fun `an update asking to start while the recovery reads the record waits, and is refused if it locks until reboot`() = runVirtual {
        for (locks in listOf(true, false)) {
            val rebootLock = AtomicBoolean(false)
            val claim = PendingInstall.RebootLockClaim(rebootLock)
            val updateRunning = AtomicBoolean(false)
            val events = mutableListOf<String>()
            val start = testScheduler.currentTime
            coroutineScope {
                launch {
                    // An earlier process's record: the read takes a while (IO, retries).
                    claim.recover(busy = { updateRunning.get() }, locks = locks, read = { delay(500); events += "record read" })
                }
                launch {
                    delay(100)
                    val admission = claim.admitUpdate(recoveryRunning = { false }) { updateRunning.compareAndSet(false, true) }
                    events += "update $admission at ${testScheduler.currentTime - start}"
                }
            }
            val expected = if (locks) PendingInstall.UpdateAdmission.LOCKED_UNTIL_REBOOT else PendingInstall.UpdateAdmission.ADMITTED
            assertEquals(listOf("record read", "update $expected at 500"), events, "locks=$locks")
            assertEquals(locks, rebootLock.get())
        }
    }

    @Test
    fun `no update is admitted while a recovery holds the motor locked until reboot`() = runVirtual {
        val rebootLock = AtomicBoolean(false)
        val claim = PendingInstall.RebootLockClaim(rebootLock)
        val updateRunning = AtomicBoolean(false)
        val admit = { updateRunning.compareAndSet(false, true) }

        val idle = { false }

        assertEquals(PendingInstall.UpdateAdmission.ADMITTED, claim.admitUpdate(idle, admit))
        assertEquals(PendingInstall.UpdateAdmission.ALREADY_RUNNING, claim.admitUpdate(idle, admit))
        claim.finishUpdate(unlock = {}, finished = { updateRunning.set(false) })

        assertEquals(true, claim.recover(busy = { updateRunning.get() }))
        assertEquals(PendingInstall.UpdateAdmission.LOCKED_UNTIL_REBOOT, claim.admitUpdate(idle, admit))
        assertFalse(updateRunning.get(), "a refused update never set its in-progress flag")
    }

    @Test
    fun `admitUpdate refuses an update while a recovery job is active, and admits it once the job has finished`() = runVirtual {
        val claim = PendingInstall.RebootLockClaim(AtomicBoolean(false))
        val updateRunning = AtomicBoolean(false)
        val flight = PendingInstall.SingleFlight()
        val handoffClaimed = AtomicBoolean(false)
        val admit = { updateRunning.compareAndSet(false, true) }
        val recoveryRunning = { flight.current?.isActive == true }
        coroutineScope {
            // A recovery job held part-way, after its gate opened and before it claims anything, so
            // the update's admission meets an active job. (In production nothing suspends between the
            // recovery's decision and its handoff claim; this only shows admitUpdate refuses while the
            // job is active.)
            val gateOpened = kotlinx.coroutines.CompletableDeferred<Unit>()
            val proceed = kotlinx.coroutines.CompletableDeferred<Unit>()
            flight.start {
                launch {
                    claim.recover(busy = { updateRunning.get() }, locks = false, read = { })
                    gateOpened.complete(Unit)
                    proceed.await()
                    handoffClaimed.set(true)
                }
            }
            gateOpened.await()
            assertEquals(PendingInstall.UpdateAdmission.RECOVERY_RUNNING, claim.admitUpdate(recoveryRunning, admit))
            assertFalse(updateRunning.get(), "a refused update never set its in-progress flag")
            assertFalse(handoffClaimed.get())

            proceed.complete(Unit)
            flight.current!!.join()
            assertTrue(handoffClaimed.get())
            assertEquals(PendingInstall.UpdateAdmission.ADMITTED, claim.admitUpdate(recoveryRunning, admit))
        }
    }

    @Test
    fun `the update's admission and end, and the startup decision, go through the gate`() {
        fun source(path: String) = File("src/main/java/com/swonal/kiosk/$path").readText().replace("\r\n", "\n")
        val manager = source("net/AppUpdateManager.kt")

        // The only admission of an update is under the gate.
        assertEquals(1, Regex(Regex.escape("isUpdateInProgress.compareAndSet(false, true)")).findAll(manager).count())
        assertTrue(
            manager.contains(
                "rebootLockClaim.admitUpdate(recoveryRunning = { pendingInstallRecovery.current?.isActive == true }) {\n" +
                    "                admissionRefusal = claimUpdateUnlessSyncing()\n" +
                    "                admissionRefusal == null\n            }"
            )
        )

        // downloadAndInstall's final unlock is sent, and the update marked finished, only from inside finishUpdate.
        val finallyStart = manager.indexOf("            // Settled (failed, refused before pm install, or handed to the reboot lock)")
        assertTrue(finallyStart >= 0, "downloadAndInstall's finally wasn't found")
        val finallyBlock = manager.substring(finallyStart, manager.indexOf("\n    }\n", finallyStart))
        val finishAt = finallyBlock.indexOf("rebootLockClaim.finishUpdate(")
        assertEquals(1, Regex("locked = false").findAll(finallyBlock).count(), finallyBlock)
        assertTrue(finishAt in 0 until finallyBlock.indexOf("locked = false"), finallyBlock)
        assertEquals(1, Regex(Regex.escape("isUpdateInProgress.set(false)")).findAll(finallyBlock).count(), finallyBlock)
        assertTrue(finishAt < finallyBlock.indexOf("isUpdateInProgress.set(false)"), finallyBlock)

        // The fallback installer's end does the same.
        val fallbackEnd = manager.substringAfter("suspend fun finishFallbackInstall(").substringBefore("\n    }\n")
        assertTrue(fallbackEnd.indexOf("rebootLockClaim.finishUpdate(") in 0 until fallbackEnd.indexOf("locked = false"), fallbackEnd)
        val fallback = source("ui/MainActivity.kt").substringAfter("pendingFallbackInstall.compareAndSet(true, false)")
            .substringBefore("scheduleAutoUpdateCheck()")
        assertTrue(fallback.contains("AppUpdateManager.finishFallbackInstall("), fallback)
        assertFalse(fallback.contains("locked = false"), fallback)

        // The startup recovery checks for a running update, reads and decides all under the gate, which
        // sets the lock until reboot; its LOCK_UNTIL_REBOOT branch doesn't set it again on its own.
        val recovery = manager.substringAfter("private suspend fun restorePendingInstall(").substringBefore("\n    }\n")
        assertFalse(recovery.contains("if (isUpdateInProgress.get() || daemonHandoffInProgress.get()) return"), recovery)
        val decideCall = recovery.substringAfter("rebootLockClaim.decide(", "").substringBefore("} } ?: return", "")
        assertTrue(decideCall.isNotEmpty(), "the recovery's decide call wasn't found: $recovery")
        // The record is read once, inside decide (never also before the gate).
        assertEquals(1, Regex(Regex.escape("PendingInstall.readForStartup(")).findAll(recovery).count(), recovery)
        assertTrue(decideCall.contains("PendingInstall.readForStartup(store)"), "the record is read inside decide: $recovery")
        assertTrue(decideCall.contains("busy = { isUpdateInProgress.get() || daemonHandoffInProgress.get() }"), decideCall)
        // The lock until reboot is set exactly for a LOCK_UNTIL_REBOOT decision.
        assertTrue(
            Regex("""locksUntilReboot = \{ decided: [^\n]*->\s*decided\.third == PendingInstall\.Startup\.LOCK_UNTIL_REBOOT\s*\}""")
                .containsMatchIn(decideCall),
            decideCall
        )
        val lockBranch = recovery.substringAfter("PendingInstall.Startup.LOCK_UNTIL_REBOOT -> {")
            .substringBefore("PendingInstall.Startup.HANDOFF ->")
        assertFalse(lockBranch.contains("installRebootLock.set(true)"), lockBranch)
        // A HANDOFF runs only when this process doesn't already hold a lock until reboot; otherwise the
        // branch only logs (it neither clears the record nor releases anything).
        val handoffBranch = recovery.substringAfter("PendingInstall.Startup.HANDOFF ->", "")
        assertTrue(
            handoffBranch.trimStart().startsWith(
                "if (PendingInstall.runsHandoffAtStartup(com.swonal.kiosk.util.DevicePower.lockedUntilReboot.get())) {\n" +
                    "                    startDaemonHandoff("
            ),
            handoffBranch
        )
        val heldBranch = handoffBranch.substringAfter("} else {", "").substringBefore("\n                }", "")
        assertTrue(heldBranch.contains("Log.w("), handoffBranch)
        assertFalse(Regex("clear|unlock|locked = false|startDaemonHandoff").containsMatchIn(heldBranch), heldBranch)
    }

    @Test
    fun `a daemon that connects is locked at once, not at the next recheck`() = runVirtual {
        val connected = MutableStateFlow(true)
        val lockedAt = mutableListOf<Long>()
        coroutineScope {
            val keeper = launch {
                MaintenanceLockKeeper.keep(
                    active = { true },
                    lock = { lockedAt += testScheduler.currentTime; connected.value },
                    daemonConnected = connected
                )
            }
            delay(1_000)
            connected.value = false // the daemon goes away (e.g. restarted from the new tree)
            delay(1_500)
            connected.value = true // and comes back without the lock
            delay(1_000)
            keeper.cancel()
        }
        // 0: acknowledged. 1000: the link dropped (fails), retried at 2000. 2500: reconnected, locked at once.
        assertEquals(listOf(0L, 1_000L, 2_000L, 2_500L), lockedAt)
    }

    @Test
    fun `without connection events the lock is re-taken on the timer, and stops when no longer needed`() = runVirtual {
        val lockedAt = mutableListOf<Long>()
        var active = true
        MaintenanceLockKeeper.keep(
            active = { active },
            lock = { lockedAt += testScheduler.currentTime; if (testScheduler.currentTime >= 10_000L) active = false; true },
            daemonConnected = null
        )
        assertEquals(listOf(0L, MaintenanceLockKeeper.ACKED_RECHECK_MS, 2 * MaintenanceLockKeeper.ACKED_RECHECK_MS), lockedAt)
    }

    @Test
    fun `an unsettled install keeps the relaunch armed a lead ahead for its window`() = runVirtual {
        val armedAt = mutableListOf<Long>()
        AppUpdateManager.keepRelaunchArmed(AppUpdateManager.UNSETTLED_RELAUNCH_WINDOW_MS) {
            assertEquals(AppUpdateManager.RELAUNCH_FALLBACK_LEAD_MS, it)
            armedAt += testScheduler.currentTime
        }
        val rearm = AppUpdateManager.RELAUNCH_FALLBACK_REARM_MS
        val count = (AppUpdateManager.UNSETTLED_RELAUNCH_WINDOW_MS / rearm).toInt()
        assertEquals(List(count) { (it + 1) * rearm }, armedAt)
        assertEquals(AppUpdateManager.UNSETTLED_RELAUNCH_WINDOW_MS, testScheduler.currentTime)
    }

    @Test
    fun `the daemon restart runs once per install, whichever way the kiosk came back`(@TempDir tmpDir: Path) {
        val dir = tmpDir.toFile().absolutePath.replace('\\', '/')
        val once = "$dir/relaunch.once"
        val restarted = File(tmpDir.toFile(), "restarted")
        val stub = "echo x >> '${unix(restarted)}'"
        // The two ways the daemon is restarted after an install, sharing one marker: the root relaunch
        // (which restarts it in the background, then starts the kiosk) and the handoff's request.
        val relaunch = AppUpdateManager.buildRelaunchCommand(restartDaemon = true)
            .replace(AppUpdateManager.RELAUNCH_ONCE_DIR, once)
            .replace(DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET, stub)
        val recovery = PendingInstall.buildDaemonRestartOnceCommand()
            .replace(AppUpdateManager.RELAUNCH_ONCE_DIR, once)
            .replace(DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET, stub)
        assertTrue(relaunch.contains(stub) && recovery.contains(stub), "both commands run the stub restart")
        assertFalse(relaunch.contains(AppUpdateManager.RELAUNCH_ONCE_DIR) || recovery.contains(AppUpdateManager.RELAUNCH_ONCE_DIR))

        /** Restarts so far, once the relaunch's background restart (if any) has had time to run. */
        fun restartsAfterSettling(expected: Int): Int {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < deadline && (if (restarted.isFile) restarted.readLines().size else 0) < expected) Thread.sleep(100)
            Thread.sleep(1_500) // a second restart would show up by now
            return if (restarted.isFile) restarted.readLines().size else 0
        }

        fun runEach(firstCmd: String, secondCmd: String): Int {
            File(once).delete()
            restarted.delete()
            val first = TestShell.run(tmpDir.toFile(), firstCmd, waitSec = 30)
            assertEquals(0, first.first, first.second)
            assertEquals(1, restartsAfterSettling(1), "the first path restarts the daemon")
            val second = TestShell.run(tmpDir.toFile(), secondCmd, waitSec = 30)
            assertEquals(0, second.first, second.second)
            return restartsAfterSettling(1)
        }

        assertEquals(1, runEach(relaunch, recovery), "after the root relaunch, the handoff's request does nothing")
        assertEquals(1, runEach(recovery, relaunch), "after the handoff's request, the root relaunch doesn't restart it again")
    }

    @Test
    fun `the daemon tree check tells a daemon on the current tree from one on another, and from none (needs proc)`(@TempDir tmpDir: Path) {
        val current = File(tmpDir.toFile(), "tonal-daemon").apply { mkdirs() }
        val other = File(tmpDir.toFile(), "tonal-daemon.bak").apply { mkdirs() }
        val started = File(tmpDir.toFile(), "started")
        val readlinkDir = TestShell.run(tmpDir.toFile(), "cd '${unix(current)}' && readlink \"/proc/\$\$/cwd\"", waitSec = 30).second.trim()
        // Only checks that the probe printed something. TestShell merges stderr into the output, so on
        // a host without /proc (macOS) this is readlink's error text: the test then fails later instead
        // of skipping. It is meant for hosts with /proc (Linux CI, Termux, Git Bash on Windows).
        assertTrue(readlinkDir.isNotEmpty(), "the /proc/<pid>/cwd probe printed something")
        val check = PendingInstall.buildDaemonTreeCommand(readlinkDir)
        assertFalse(check.contains("src.main"), "the check's own arguments never match")

        val stopFile = unix(File(tmpDir.toFile(), "stop"))
        // A stand-in daemon: a shell in [dir] whose arguments read like `python3 -m src.main`. It runs
        // until the stop file appears, with its output away from the test shell's output file.
        // Bounds are generous upper limits (all waits poll): a /proc scan took over 2 min on a loaded Windows host.
        fun fakeDaemon(dir: File) =
            "(cd '${unix(dir)}' && exec sh -c 'echo > \"\$1\"; n=0; while [ ! -f \"\$2\" ] && [ \$n -lt 3000 ]; do sleep 0.1; n=\$((n + 1)); done' " +
                "python3 '${unix(started)}' '$stopFile' -m src.main) >/dev/null 2>&1 & " +
                "n=0; while [ ! -f '${unix(started)}' ] && [ \$n -lt 600 ]; do sleep 0.1; n=\$((n + 1)); done; " +
                "rm -f '${unix(started)}'; "
        val stop = "; echo > '$stopFile'; wait; rm -f '$stopFile'"

        try {
            checkDaemonTree(tmpDir, check, current, other, ::fakeDaemon, stop)
        } finally {
            // Teardown: a stand-in still running (the test failed or timed out) sees this and exits.
            File(stopFile).writeText("")
        }
    }

    @Test
    fun `a recreated activity's recovery reuses the running one and never clears a newer install's record`() = runVirtual {
        val store = MapStore()
        val old = PendingInstall.encode(PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true))
        store.value = old
        val flight = PendingInstall.SingleFlight()
        var launches = 0
        coroutineScope {
            // The recovery as the kiosk runs it: it reads the record, decides (on IO), and clears only what it read.
            val recovery = {
                launches++
                launch {
                    val inspected = store.read()
                    delay(1_000)
                    PendingInstall.clearIfUnchanged(store, inspected)
                }
            }
            val first = flight.start(recovery)
            delay(100)
            // The activity is recreated while it runs.
            val second = flight.start(recovery)
            assertSame(first, second)
            assertEquals(1, launches)
            // A newer install writes its record before the recovery clears the old one.
            delay(400)
            assertTrue(PendingInstall.write(store, "11/2000", restartDaemon = true, bootId = "boot-a", elapsedMs = 9_000L))
        }
        assertEquals("11/2000", PendingInstall.decode(store.value)?.stampBefore, "the newer install's record survives")
        // Once it has ended, a new activity starts a new recovery.
        var again = 0
        coroutineScope { flight.start { again++; launch { } }.join() }
        assertEquals(1, again)
        // With nothing newer, the record it read is cleared.
        store.value = old
        assertTrue(PendingInstall.clearIfUnchanged(store, old))
        assertNull(store.value)
    }

    @Test
    fun `a Restart that waited for an unacknowledged release keeps the reboot lock the handoff set`() = runVirtual {
        val installRebootLock = AtomicBoolean(false)
        val gate = PendingInstall.ReleaseGate(installRebootLock)
        var handoffInProgress = true
        var mayClear: Boolean? = null
        var cleanup: PendingInstall.PowerCleanup? = null
        coroutineScope {
            launch {
                gate.release(
                    prepare = { },
                    powerActionOwns = { false },
                    unlock = { false },
                    finished = { handoffInProgress = false }
                ) { }
            }
            launch {
                // Tapped during the unlock retries: nothing is locked until reboot yet.
                delay(100)
                val retryWhileLocked = installRebootLock.get()
                assertFalse(retryWhileLocked)
                gate.await()
                // Its command then fails quickly, and it ends without taking the device down.
                mayClear = PendingInstall.powerActionMayClearRebootLock(retryWhileLocked, installRebootLock.get())
                cleanup = PendingInstall.powerActionCleanup(
                    ownRebootLock = false,
                    installRebootLock = installRebootLock.get(),
                    handoffInProgress = handoffInProgress,
                    leftToPowerAction = gate.leftToPowerAction
                )
            }
        }
        assertTrue(installRebootLock.get(), "the unacknowledged release keeps the motor locked until reboot")
        assertEquals(false, mayClear, "the quick failure doesn't clear the handoff's reboot lock")
        assertEquals(PendingInstall.PowerCleanup.HOLD_UNTIL_REBOOT, cleanup)
        // An unconfirmed handoff sets it too.
        val expired = AtomicBoolean(false)
        PendingInstall.lockUntilRebootAfterHandoff({ }, { true }, { }, { }, installRebootLock = expired)
        assertTrue(expired.get())
        // Without an install's reboot lock, a first attempt's quick failure clears its own, as before; a retry never does.
        assertTrue(PendingInstall.powerActionMayClearRebootLock(retry = false, installRebootLock = false))
        assertFalse(PendingInstall.powerActionMayClearRebootLock(retry = true, installRebootLock = false))
        assertEquals(PendingInstall.PowerCleanup.RELEASE, PendingInstall.powerActionCleanup(false, false, false, false))
        assertEquals(PendingInstall.PowerCleanup.HOLD_UNTIL_REBOOT, PendingInstall.powerActionCleanup(true, false, true, true))
    }

    @Test
    fun `a later handoff in the same process doesn't inherit an earlier one's hand-over`() = runVirtual {
        // The process-wide gate, used by two handoffs in one process.
        val gate = PendingInstall.ReleaseGate(AtomicBoolean(false))
        var handoffInProgress = true
        // The first handoff leaves the lock to a Restart that claimed it first.
        assertEquals(
            PendingInstall.Release.LEFT_TO_POWER_ACTION,
            gate.release(prepare = { }, powerActionOwns = { true }, unlock = { true }, finished = { handoffInProgress = false }) { }
        )
        assertFalse(gate.leftToPowerAction, "the first handoff's delegation ended with it")
        // A second handoff starts (the record survived, and a recreated activity ran recovery again).
        // While it still confirms the new daemon, a Restart that aborts leaves the cleanup to it.
        handoffInProgress = true
        assertEquals(
            PendingInstall.PowerCleanup.LEAVE_TO_HANDOFF,
            PendingInstall.powerActionCleanup(false, false, handoffInProgress, gate.leftToPowerAction)
        )
        // Its own release, which nobody claimed, releases the lock itself; nothing is left delegated.
        var unlocks = 0
        assertEquals(
            PendingInstall.Release.RELEASED,
            gate.release(prepare = { }, powerActionOwns = { false }, unlock = { unlocks++; true }, finished = { handoffInProgress = false }) {
                assertFalse(gate.leftToPowerAction)
            }
        )
        assertEquals(1, unlocks)
        assertFalse(gate.leftToPowerAction)
    }

    @Test
    fun `a record that can't be read keeps the motor locked and the relaunch armed, not released`() = runVirtual {
        val recorded = PendingInstall.encode(PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true))
        var failures = Int.MAX_VALUE
        val store = object : PendingInstall.Store {
            override fun read(): String? = if (failures-- > 0) throw IllegalStateException("prefs unreadable") else recorded
            override fun write(value: String) = true
            override fun clear() = true
        }
        /** The startup decision as recovery makes it from what was read, with the old APK installed. */
        fun decide(raw: String?): PendingInstall.Startup {
            val record = PendingInstall.decode(raw)
            val sameBoot = record != null && PendingInstall.sameBoot(record, "boot-a", 6_000L)
            return PendingInstall.decideAtStartup(record, sameBoot, record?.let { AppUpdateManager.compareApkStamps(it.stampBefore, "10/1000") } ?: InstalledApk.UNKNOWN)
        }

        // Every read fails: not "no record", but an unreadable one, so the motor stays locked until
        // reboot, the relaunch fallback stays armed, and nothing releases the lock.
        val start = testScheduler.currentTime
        val unreadable = PendingInstall.readForStartup(store)
        assertEquals(PendingInstall.UNREADABLE, unreadable)
        assertEquals((PendingInstall.READ_ATTEMPTS - 1) * PendingInstall.READ_RETRY_MS, testScheduler.currentTime - start)
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, decide(unreadable))
        assertFalse(PendingInstall.relaunchAlarmMayBeCancelled(decide(unreadable), updateInProgress = false, installMayCommit = false))

        // A read that fails once and then works finds the record.
        failures = 1
        assertEquals(recorded, PendingInstall.readForStartup(store))

        // A read that works and finds nothing is still "no record", as before.
        val empty = object : PendingInstall.Store {
            override fun read(): String? = null
            override fun write(value: String) = true
            override fun clear() = true
        }
        assertNull(PendingInstall.readForStartup(empty))
        assertEquals(PendingInstall.Startup.NONE, decide(null))
    }

    @Test
    fun `a malformed record locks the boot it is found in, and the next boot clears it`() {
        /** Startup as recovery runs it on [store], with the old APK installed: re-stamp, then decide. */
        fun startupAt(store: PendingInstall.Store, bootId: String?, elapsedMs: Long): PendingInstall.Startup {
            val raw = PendingInstall.restampMalformed(store, store.read(), bootId, elapsedMs)
            val record = PendingInstall.decode(raw)
            val sameBoot = record != null && PendingInstall.sameBoot(record, bootId, elapsedMs)
            return PendingInstall.decideAtStartup(record, sameBoot, record?.let { AppUpdateManager.compareApkStamps(it.stampBefore, "10/1000") } ?: InstalledApk.UNKNOWN)
        }

        // Found in boot A: still locked for this boot (fail-closed), the relaunch kept armed...
        val store = MapStore().apply { value = "garbage|from|an|older|kiosk|with|too|many|fields" }
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startupAt(store, "boot-a", 6_000L))
        assertFalse(PendingInstall.relaunchAlarmMayBeCancelled(PendingInstall.Startup.LOCK_UNTIL_REBOOT, false, false))
        // ...and now a well-formed record of an unknown install in boot A, so a restart in this boot stays locked...
        assertEquals(PendingInstall.Record("boot-a", 6_000L, null, restartDaemon = true), PendingInstall.decode(store.value))
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startupAt(store, "boot-a", 9_000L))
        // ...and the next boot drops it as an earlier boot's, so the lock goes with the reboot.
        assertEquals(PendingInstall.Startup.CLEAR, startupAt(store, "boot-b", 4_000L))
        // Without a boot id, the next boot's lower uptime tells it apart the same way.
        val noBootId = MapStore().apply { value = "v0|unknown" }
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startupAt(noBootId, null, 60_000L))
        assertEquals(PendingInstall.Startup.CLEAR, startupAt(noBootId, null, 5_000L))

        // A re-stamp that can't be written leaves this boot locked, and the next start tries again.
        var writable = false
        val stuck = object : PendingInstall.Store {
            var value: String? = "garbage"
            override fun read(): String? = value
            override fun write(value: String): Boolean { if (writable) this.value = value; return writable }
            override fun clear(): Boolean { value = null; return true }
        }
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startupAt(stuck, "boot-a", 6_000L))
        assertEquals("garbage", stuck.value)
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startupAt(stuck, "boot-b", 4_000L))
        writable = true
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startupAt(stuck, "boot-b", 4_000L))
        assertEquals(PendingInstall.Startup.CLEAR, startupAt(stuck, "boot-c", 3_000L))

        // Nothing else is rewritten: no record, a failed read, or a well-formed record.
        val wellFormed = PendingInstall.encode(PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true))
        val untouched = object : PendingInstall.Store {
            override fun read(): String? = wellFormed
            override fun write(value: String): Boolean = throw AssertionError("rewrote a record that wasn't malformed")
            override fun clear(): Boolean = throw AssertionError("cleared")
        }
        assertNull(PendingInstall.restampMalformed(untouched, null, "boot-a", 6_000L))
        assertEquals(PendingInstall.UNREADABLE, PendingInstall.restampMalformed(untouched, PendingInstall.UNREADABLE, "boot-a", 6_000L))
        assertEquals(wellFormed, PendingInstall.restampMalformed(untouched, wellFormed, "boot-a", 6_000L))
    }

    @Test
    fun `a cancelled update still finishes the reboot-lock hand-over and starts re-arming the relaunch`() = runBlocking {
        val other = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val transferring = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val handedOver = AtomicBoolean(false)
            val armed = AtomicBoolean(false)
            // The caller on one dispatcher; the hand-over on another, cancellable like any work.
            val caller = launch(Dispatchers.Default) {
                PendingInstall.settleUnsettledInstall(
                    handOver = {
                        withContext(other) {
                            transferring.complete(Unit)
                            release.await()
                            handedOver.set(true)
                        }
                    },
                    keepArmed = { armed.set(true) }
                )
            }
            transferring.await()
            caller.cancel() // the update screen cancels during pm install
            release.complete(Unit)
            caller.join()
            assertTrue(handedOver.get(), "the hand-over ran to the end")
            assertTrue(armed.get(), "the relaunch re-arming started")

            // A hand-over that fails still starts the re-arming.
            armed.set(false)
            val failed = runCatching {
                PendingInstall.settleUnsettledInstall(handOver = { throw IllegalStateException("no marker") }, keepArmed = { armed.set(true) })
            }
            assertTrue(failed.exceptionOrNull() is IllegalStateException)
            assertTrue(armed.get())
        } finally {
            other.close()
        }
    }

    @Test
    fun `a malformed record isn't marked handed over, so the next boot still clears it`() {
        val store = MapStore().apply { value = "garbage" }
        // The re-stamp couldn't be saved; later the marker and the record write both work.
        assertTrue(PendingInstall.handOverToRebootLock(store) { true })
        assertEquals("garbage", store.value, "left malformed, for startup to re-stamp")

        // The next boot re-stamps it and decides; the boot after that clears it.
        fun startupAt(bootId: String, elapsedMs: Long): PendingInstall.Startup {
            val raw = PendingInstall.restampMalformed(store, store.read(), bootId, elapsedMs)
            val record = PendingInstall.decode(raw)
            val sameBoot = record != null && PendingInstall.sameBoot(record, bootId, elapsedMs)
            return PendingInstall.decideAtStartup(record, sameBoot, record?.let { AppUpdateManager.compareApkStamps(it.stampBefore, "10/1000") } ?: InstalledApk.UNKNOWN)
        }
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startupAt("boot-b", 4_000L))
        assertEquals(PendingInstall.Startup.CLEAR, startupAt("boot-c", 3_000L))

        // A well-formed record is still marked.
        val wellFormed = MapStore().apply { value = PendingInstall.encode(PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true)) }
        assertTrue(PendingInstall.handOverToRebootLock(wellFormed) { true })
        assertTrue(PendingInstall.decode(wellFormed.value)!!.handedOver)
    }

    @Test
    fun `a stored value that reads like the read-failure sentinel is malformed, not a failed read`() {
        // The same text as PendingInstall.UNREADABLE, read back from the store: a different instance.
        val store = MapStore().apply { value = String("unreadable".toCharArray()) }
        assertTrue(PendingInstall.isMalformed(store.value))
        assertFalse(PendingInstall.isMalformed(PendingInstall.UNREADABLE), "an actual failed read is not rewritten")
        // Not marked handed over (it would become a valid record that locks every boot)...
        assertTrue(PendingInstall.handOverToRebootLock(store) { true })
        assertEquals("unreadable", store.value)
        // ...but re-stamped at startup: locked in this boot, cleared in the next.
        fun startupAt(bootId: String, elapsedMs: Long): PendingInstall.Startup {
            val raw = PendingInstall.restampMalformed(store, store.read(), bootId, elapsedMs)
            val record = PendingInstall.decode(raw)
            val sameBoot = record != null && PendingInstall.sameBoot(record, bootId, elapsedMs)
            return PendingInstall.decideAtStartup(record, sameBoot, record?.let { AppUpdateManager.compareApkStamps(it.stampBefore, "10/1000") } ?: InstalledApk.UNKNOWN)
        }
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startupAt("boot-b", 4_000L))
        assertEquals(PendingInstall.Startup.CLEAR, startupAt("boot-c", 3_000L))
    }

    @Test
    fun `with the motor already locked until reboot, a committed install doesn't restart the daemon`() {
        val record = PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true)
        // The process was replaced after saving the reboot marker but before marking the record handed over.
        assertEquals(PendingInstall.Startup.CLEAR, PendingInstall.decideAtStartup(record, sameBoot = true, InstalledApk.NEW, rebootLocked = true))
        // Without the marker, the new APK hands off to the new daemon as before.
        assertEquals(PendingInstall.Startup.HANDOFF, PendingInstall.decideAtStartup(record, sameBoot = true, InstalledApk.NEW, rebootLocked = false))
        // With the old APK, it stays locked until reboot either way.
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, PendingInstall.decideAtStartup(record, sameBoot = true, InstalledApk.OLD, rebootLocked = true))

        // Decided on the marker as it is on disk. One whose commit failed (the in-memory flag was still
        // set) doesn't count: the record stays, and the handoff runs again rather than being cleared.
        val power = com.swonal.kiosk.util.DevicePower
        fun decide(marker: com.swonal.kiosk.util.PendingPowerRecord.Store, bootId: String?, elapsedMs: Long) =
            PendingInstall.decideAtStartup(record, sameBoot = true, InstalledApk.NEW, rebootLocked = power.markedThisBoot(marker, bootId, elapsedMs))
        val notWritten = RecordStore(writeSucceeds = false)
        assertFalse(power.recordWrite(notWritten, lockedPhase))
        assertEquals(PendingInstall.Startup.HANDOFF, decide(notWritten, "boot-a", 9_500L))
        val written = RecordStore(writeSucceeds = true)
        assertTrue(power.recordWrite(written, lockedPhase))
        assertEquals(PendingInstall.Startup.CLEAR, decide(written, "boot-a", 9_500L))
        // An earlier boot's marker isn't this boot's: by boot id, or without one by the lower uptime.
        assertEquals(PendingInstall.Startup.HANDOFF, decide(written, "boot-b", 9_500L))
        val noBootId = RecordStore(writeSucceeds = true, bootId = "", elapsedMs = 9_000L)
        assertTrue(power.recordWrite(noBootId, lockedPhase))
        assertEquals(PendingInstall.Startup.CLEAR, decide(noBootId, null, 9_500L))
        assertEquals(PendingInstall.Startup.HANDOFF, decide(noBootId, null, 4_000L))
    }

    @Test
    fun `a Restart the handoff left the lock to finishes the cleanup even when it aborts`() = runVirtual {
        val gate = PendingInstall.ReleaseGate(AtomicBoolean(false))
        var handoffInProgress = true
        var cleanup: PendingInstall.PowerCleanup? = null
        coroutineScope {
            launch {
                gate.release(
                    prepare = { },
                    // The Restart claimed the lock first.
                    powerActionOwns = { true },
                    unlock = { error("the lock was left to the Restart") },
                    finished = { handoffInProgress = false }
                ) {
                    // Still clearing the pending-install record.
                    delay(1_000)
                }
            }
            launch {
                // Weight-off isn't confirmed: the Restart aborts while the handoff is still finishing.
                delay(100)
                assertTrue(handoffInProgress)
                cleanup = PendingInstall.powerActionCleanup(
                    ownRebootLock = false,
                    installRebootLock = false,
                    handoffInProgress = handoffInProgress,
                    leftToPowerAction = gate.leftToPowerAction
                )
            }
        }
        assertEquals(PendingInstall.PowerCleanup.RELEASE, cleanup, "the Restart it was left to releases the lock and kiosk engaging")
        // Before the handoff left it the lock, an aborting Restart leaves the cleanup to the handoff,
        // which then finds no power action owning the lock and releases it itself.
        val undecided = PendingInstall.ReleaseGate(AtomicBoolean(false))
        assertFalse(undecided.leftToPowerAction)
        assertEquals(
            PendingInstall.PowerCleanup.LEAVE_TO_HANDOFF,
            PendingInstall.powerActionCleanup(false, false, handoffInProgress = true, leftToPowerAction = undecided.leftToPowerAction)
        )
    }

    private fun checkDaemonTree(tmpDir: Path, check: String, current: File, other: File, fakeDaemon: (File) -> String, stop: String) {
        val none = TestShell.run(tmpDir.toFile(), check, waitSec = 240)
        assertEquals("unknown", none.second.trim(), "no daemon running")

        val onCurrent = TestShell.run(tmpDir.toFile(), fakeDaemon(current) + check + stop, waitSec = 240)
        assertEquals("current", onCurrent.second.trim(), onCurrent.second)

        val onBoth = TestShell.run(tmpDir.toFile(), fakeDaemon(current) + fakeDaemon(other) + check + stop, waitSec = 240)
        assertEquals("other", onBoth.second.trim(), onBoth.second)
        assertEquals(DaemonTree.OTHER, PendingInstall.parseDaemonTree(onBoth.second))
        assertEquals(DaemonTree.CURRENT, PendingInstall.parseDaemonTree("current\n"))
        assertEquals(DaemonTree.UNKNOWN, PendingInstall.parseDaemonTree(null))
    }

    private fun unix(file: File) = file.absolutePath.replace('\\', '/')

    /** What a [runVirtual] body sees: its virtual clock. */
    private class VirtualTime(val testScheduler: TestCoroutineScheduler)

    /** Virtual time without `runTest`'s JVM-wide capture of uncaught exceptions (see AppUpdateManagerTest.runVirtual). */
    private fun runVirtual(block: suspend VirtualTime.() -> Unit) {
        val scheduler = TestCoroutineScheduler()
        runBlocking {
            val body = async(StandardTestDispatcher(scheduler)) { VirtualTime(scheduler).block() }
            scheduler.advanceUntilIdle()
            assertTrue(body.isCompleted, "the test body waits on something outside virtual time")
            body.await()
        }
    }
}
