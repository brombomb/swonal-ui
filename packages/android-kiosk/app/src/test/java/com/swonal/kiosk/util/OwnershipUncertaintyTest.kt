package com.swonal.kiosk.util

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OwnershipUncertaintyTest {
    private val store = OwnershipUncertainty.InMemoryStore()
    private val uncertainty = OwnershipUncertainty(store).apply { load() }

    /** A new kiosk process in the same boot. */
    private fun afterProcessRestart() = OwnershipUncertainty(store).apply { load() }

    private fun ok(exit: Int = 0) = RootShell.CommandResult(exit, "", "")

    @AfterEach
    fun restoreRootShell() {
        RootShell.startProcess = { Runtime.getRuntime().exec(it) }
    }

    /** An su process that runs until destroyed; [reading] opens once the kiosk is reading its output. */
    private class StuckSu : Process() {
        val reading = CountDownLatch(1)
        val destroyed = CountDownLatch(1)
        private val outWriter = PipedOutputStream()
        private val errWriter = PipedOutputStream()
        private val out = PipedInputStream(outWriter)
        private val err = PipedInputStream(errWriter)

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream {
            reading.countDown()
            return out
        }
        override fun getErrorStream(): InputStream = err
        override fun waitFor(): Int {
            destroyed.await()
            return 143
        }
        override fun exitValue(): Int =
            if (destroyed.count == 0L) 143 else throw IllegalThreadStateException("still running")
        override fun destroy() {
            destroyed.countDown()
            runCatching { outWriter.close() }
            runCatching { errWriter.close() }
        }
    }

    @Test
    fun `every ownership change marks the boot on disk before it runs, whatever its result`() = runTest {
        for (result in listOf(ok(), ok(exit = 1), ok(exit = RootShell.EXEC_FAILED), ok(exit = RootShell.OUTCOME_UNKNOWN), null)) {
            val own = OwnershipUncertainty.InMemoryStore()
            val each = OwnershipUncertainty(own).apply { load() }
            assertFalse(each.isUncertain())
            StockTonalControl.applyDisabled(true, each) {
                // A crash now: the next process in this boot still sees it.
                assertEquals(own.currentBoot, own.recordedBoot, "marked before the command")
                result
            }
            assertTrue(each.isUncertain(), "toggle result $result")
        }
        // A hand-off, sent or not, answered or not.
        for (sent in listOf(true, false)) {
            val each = OwnershipUncertainty(OwnershipUncertainty.InMemoryStore()).apply { load() }
            StockTonalControl.trackOwnershipChange(each) { sent }
            assertTrue(each.isUncertain(), "hand-off returned $sent")
        }
    }

    @Test
    fun `the mark sticks across attempts and kiosk process restarts until the next boot`() = runTest {
        StockTonalControl.applyDisabled(true, uncertainty) { ok() }
        StockTonalControl.applyDisabled(false, uncertainty) { ok() }
        StockTonalControl.trackOwnershipChange(uncertainty) { true }
        assertTrue(uncertainty.isUncertain())
        assertTrue(afterProcessRestart().isUncertain())
        // A new boot: the record is for another boot, so it no longer counts.
        store.currentBoot = "boot-2"
        assertFalse(afterProcessRestart().isUncertain())
    }

    @Test
    fun `a record from another boot is ignored without being deleted, and overwritten by the next mark`() {
        store.recordedBoot = "boot-0"
        val fresh = afterProcessRestart()
        assertFalse(fresh.isUncertain())
        assertEquals("boot-0", store.recordedBoot, "not deleted")
        fresh.mark()
        assertEquals(store.currentBoot, store.recordedBoot)
        assertTrue(fresh.isUncertain())
        assertTrue(afterProcessRestart().isUncertain())
    }

    @Test
    fun `a toggle whose root runner is cancelled keeps ownership uncertain`() = runTest {
        val thrown = runCatching {
            StockTonalControl.applyDisabled(false, uncertainty) { throw CancellationException("Settings closed") }
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertTrue(uncertainty.isUncertain())
    }

    @Test
    fun `a mark that can't be saved stops the change before it runs, and stays uncertain`() = runTest {
        store.failSaves = true
        var reported = 0
        val failing = OwnershipUncertainty(store) { reported++ }.apply { load() }
        var ran = false
        val toggle = runCatching { StockTonalControl.applyDisabled(true, failing) { ran = true; ok() } }.exceptionOrNull()
        assertTrue(toggle is OwnershipUncertainty.MarkerNotSavedException, "got $toggle")
        assertFalse(ran, "the root command didn't run")
        val handOff = runCatching { StockTonalControl.trackOwnershipChange(failing) { ran = true; true } }.exceptionOrNull()
        assertTrue(handOff is OwnershipUncertainty.MarkerNotSavedException, "got $handOff")
        assertFalse(ran, "the hand-off wasn't sent")
        assertEquals(2, reported)
        assertTrue(failing.isUncertain())
        // Once the disk works again, the next change saves the mark before it runs.
        store.failSaves = false
        StockTonalControl.applyDisabled(true, failing) { ran = true; ok() }
        assertTrue(ran)
        assertEquals(store.currentBoot, store.recordedBoot, "saved before it ran")
        assertTrue(failing.isUncertain())
    }

    @Test
    fun `the record is read once by load, uncertain before it, and memory only after it`() {
        val own = OwnershipUncertainty.InMemoryStore().apply { recordedBoot = currentBoot }
        val fresh = OwnershipUncertainty(own)
        assertTrue(fresh.isUncertain(), "before load")
        assertEquals(0, own.loads, "isUncertain doesn't touch the store")
        fresh.load()
        assertEquals(1, own.loads)
        assertTrue(fresh.isUncertain())
        fresh.load()
        repeat(3) { fresh.isUncertain() }
        assertEquals(1, own.loads, "later checks use memory only")

        val clean = OwnershipUncertainty(OwnershipUncertainty.InMemoryStore())
        assertTrue(clean.isUncertain(), "before load")
        clean.load()
        assertFalse(clean.isUncertain())
    }

    @Test
    fun `a kiosk death between the pending record and the boot command dispatch leaves the boot uncertain`() {
        uncertainty.beginBootWork()
        // The process dies before dispatching: the next one finds the record.
        val next = afterProcessRestart()
        assertTrue(next.isUncertain())
        assertEquals(store.currentBoot, store.recordedBoot, "converted into the sticky mark")
        assertTrue(afterProcessRestart().isUncertain())
    }

    @Test
    fun `boot work with a definitive exit removes its record, and one without becomes the sticky mark`() {
        uncertainty.beginBootWork()
        assertTrue(uncertainty.isUncertain(), "while the command runs")
        // This process's own startup load doesn't take its running command for a leftover.
        uncertainty.load()
        uncertainty.finishBootWork(definitive = true)
        assertFalse(uncertainty.isUncertain())
        assertEquals(null, store.pendingBoot)
        assertEquals(null, store.recordedBoot)
        assertFalse(afterProcessRestart().isUncertain())

        uncertainty.beginBootWork()
        uncertainty.finishBootWork(definitive = false)
        assertTrue(uncertainty.isUncertain())
        assertEquals(store.currentBoot, store.recordedBoot)
        assertTrue(afterProcessRestart().isUncertain())
    }

    @Test
    fun `boot work whose sticky mark can't be saved keeps its pending record, so the next process refuses the silence Restart`() {
        uncertainty.beginBootWork()
        store.failStickyMarks = true
        uncertainty.finishBootWork(definitive = false)
        assertTrue(uncertainty.isUncertain())
        assertEquals(store.currentBoot, store.pendingBoot, "the pending record stays")
        assertEquals(null, store.recordedBoot)
        // A new kiosk process in this boot, with the disk still refusing the mark.
        val next = afterProcessRestart()
        assertTrue(next.isUncertain())
        val outcome = runBlocking {
            PowerActionLockPolicy.resolveLock(
                action = DevicePower.Action.RESTART,
                stopKeeper = {},
                requestLock = { PowerActionLockPolicy.LockAnswer.NO_ANSWER },
                swonalOwnsMotor = { true },
                weightReportedOn = { false },
                ownershipUncertain = { next.isUncertain() },
                confirmation = RestartConfirmation { 0L },
                nowMs = { 0L },
                onAskToConfirmRestart = {},
                onRestartConfirmed = {}
            )
        }
        assertEquals(PowerActionLockPolicy.Outcome.REFUSE_OWNERSHIP_UNCERTAIN, outcome)
        // Once the disk works, the next process converts the leftover into the sticky mark.
        store.failStickyMarks = false
        assertTrue(afterProcessRestart().isUncertain())
        assertEquals(store.currentBoot, store.recordedBoot)
    }

    @Test
    fun `a startup load while this process's boot command runs isn't taken for a leftover`() {
        val own = OwnershipUncertainty.InMemoryStore()
        val fresh = OwnershipUncertainty(own)
        fresh.beginBootWork()
        fresh.load()
        fresh.finishBootWork(definitive = true)
        assertFalse(fresh.isUncertain())
        assertEquals(null, own.recordedBoot)
    }

    @Test
    fun `a pending record from another boot is ignored without being deleted`() {
        store.pendingBoot = "boot-0"
        assertFalse(afterProcessRestart().isUncertain())
        assertEquals("boot-0", store.pendingBoot)
    }

    @Test
    fun `a pending record that can't be saved stops the boot command, and a failed removal stays uncertain`() {
        store.failSaves = true
        var reported = 0
        val failing = OwnershipUncertainty(store) { reported++ }.apply { load() }
        assertTrue(runCatching { failing.beginBootWork() }.exceptionOrNull() is OwnershipUncertainty.MarkerNotSavedException)
        assertEquals(1, reported)
        assertFalse(failing.isUncertain(), "nothing was dispatched")
        // Saved, then the removal fails: the record is left for a later process, and this one stays uncertain.
        store.failSaves = false
        failing.beginBootWork()
        store.failSaves = true
        failing.finishBootWork(definitive = true)
        assertTrue(failing.isUncertain())
        store.failSaves = false
        assertTrue(afterProcessRestart().isUncertain())
    }

    /** A store whose read blocks until [release], after opening [reading]. */
    private class SlowLoadStore(val inner: OwnershipUncertainty.InMemoryStore) : OwnershipUncertainty.Store {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun markedThisBoot(): Boolean {
            val marked = inner.markedThisBoot()
            reading.countDown()
            release.await(5, TimeUnit.SECONDS)
            return marked
        }
        override fun markThisBoot(): Boolean = inner.markThisBoot()
        override fun bootWorkPendingThisBoot(): Boolean = inner.bootWorkPendingThisBoot()
        override fun markBootWorkPending(): Boolean = inner.markBootWorkPending()
        override fun clearBootWorkPending(): Boolean = inner.clearBootWorkPending()
    }

    @Test
    fun `a mark made while the startup load is reading isn't lost, and survives a process restart`() {
        // The load reads "not marked", then a change marks before that read returns.
        val slow = SlowLoadStore(store)
        val racing = OwnershipUncertainty(slow)
        val loader = Thread { racing.load() }.apply { start() }
        assertTrue(slow.reading.await(5, TimeUnit.SECONDS))
        val marker = Thread { racing.mark() }.apply { start() }
        // The mark waits for the load to finish with the store.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (marker.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(Thread.State.BLOCKED, marker.state)
        slow.release.countDown()
        loader.join(5_000L)
        marker.join(5_000L)
        assertTrue(racing.isUncertain(), "the load's stale read didn't overwrite the mark")
        assertTrue(afterProcessRestart().isUncertain(), "the mark is on disk")

        // And a load that runs after a mark doesn't undo it either.
        val other = OwnershipUncertainty(OwnershipUncertainty.InMemoryStore())
        other.mark()
        other.load()
        assertTrue(other.isUncertain())
    }

    @Test
    fun `a toggle cancelled after su started, before runWithTimeout returned, keeps ownership uncertain and refuses Restart`() {
        val su = StuckSu()
        RootShell.startProcess = { su }
        try {
            runBlocking {
                // The real runner (RootShell.runWithTimeout), as the Settings toggle uses it.
                val toggle = launch(Dispatchers.Default) { StockTonalControl.applyDisabled(false, uncertainty) }
                // su was created and its output is being read: the command may be running.
                assertTrue(su.reading.await(5, TimeUnit.SECONDS))
                toggle.cancelAndJoin()
            }
            assertTrue(su.destroyed.await(5, TimeUnit.SECONDS), "the su process is destroyed on cancellation")
            assertTrue(uncertainty.isUncertain())
            assertTrue(afterProcessRestart().isUncertain())
            val outcome = runBlocking {
                PowerActionLockPolicy.resolveLock(
                    action = DevicePower.Action.RESTART,
                    stopKeeper = {},
                    requestLock = { PowerActionLockPolicy.LockAnswer.NO_ANSWER },
                    swonalOwnsMotor = { true },
                    weightReportedOn = { false },
                    ownershipUncertain = { uncertainty.isUncertain() },
                    confirmation = RestartConfirmation { 0L },
                    nowMs = { 0L },
                    onAskToConfirmRestart = {},
                    onRestartConfirmed = {}
                )
            }
            assertEquals(PowerActionLockPolicy.Outcome.REFUSE_OWNERSHIP_UNCERTAIN, outcome)
        } finally {
            RootShell.startProcess = { Runtime.getRuntime().exec(it) }
        }
    }

    @Test
    fun `a toggle cancelled while su is being started destroys it, keeps ownership uncertain and refuses Restart`() {
        val su = StuckSu()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Blocks inside the start, after the process exists, until the test has cancelled.
        RootShell.startProcess = {
            inside.countDown()
            release.await(5, TimeUnit.SECONDS)
            su
        }
        try {
            runBlocking {
                val toggle = launch(Dispatchers.Default) { StockTonalControl.applyDisabled(false, uncertainty) }
                assertTrue(inside.await(5, TimeUnit.SECONDS))
                toggle.cancel()
                release.countDown()
                toggle.join()
            }
            assertTrue(su.destroyed.await(5, TimeUnit.SECONDS), "the started su process is destroyed")
            assertTrue(uncertainty.isUncertain())
            val outcome = runBlocking {
                PowerActionLockPolicy.resolveLock(
                    action = DevicePower.Action.RESTART,
                    stopKeeper = {},
                    requestLock = { PowerActionLockPolicy.LockAnswer.NO_ANSWER },
                    swonalOwnsMotor = { true },
                    weightReportedOn = { false },
                    ownershipUncertain = { uncertainty.isUncertain() },
                    confirmation = RestartConfirmation { 0L },
                    nowMs = { 0L },
                    onAskToConfirmRestart = {},
                    onRestartConfirmed = {}
                )
            }
            assertEquals(PowerActionLockPolicy.Outcome.REFUSE_OWNERSHIP_UNCERTAIN, outcome)
        } finally {
            RootShell.startProcess = { Runtime.getRuntime().exec(it) }
        }
    }

    @Test
    fun `a cancellation after su started is rethrown`() {
        val su = StuckSu()
        RootShell.startProcess = { su }
        try {
            var got: Any? = "nothing"
            runBlocking {
                val run = launch(Dispatchers.Default) {
                    got = try {
                        RootShell.runWithTimeout("id", 30_000L)
                    } catch (e: CancellationException) {
                        e
                    }
                }
                assertTrue(su.reading.await(5, TimeUnit.SECONDS))
                run.cancelAndJoin()
            }
            assertTrue(got is CancellationException, "got $got")
            assertTrue(su.destroyed.await(5, TimeUnit.SECONDS))
        } finally {
            RootShell.startProcess = { Runtime.getRuntime().exec(it) }
        }
    }

    @Test
    fun `a cancellation before su starts is rethrown, not reported as su not starting`() {
        var got: Any? = "nothing"
        runBlocking {
            supervisorScope {
                async {
                    coroutineContext.job.cancel()
                    got = try {
                        RootShell.runWithTimeout("id", 1_000L)
                    } catch (e: CancellationException) {
                        e
                    }
                }.join()
            }
        }
        assertTrue(got is CancellationException, "got $got")
    }
}
