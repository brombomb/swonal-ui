package com.swonal.kiosk.util

import com.swonal.kiosk.net.ApiHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

class OwnershipUncertaintyTest {
    private val store = OwnershipUncertainty.InMemoryStore()
    private val uncertainty = OwnershipUncertainty(store)

    /** A new kiosk process in the same boot. */
    private fun afterProcessRestart() = OwnershipUncertainty(store)

    private fun ok(exit: Int = 0) = RootShell.CommandResult(exit, "", "")

    @Test
    fun `set while a change runs, persisted before it, and cleared by a known result`() {
        val change = uncertainty.begin()
        assertTrue(uncertainty.isUncertain())
        // A crash now: the next process in this boot still sees it.
        assertTrue(store.uncertain)
        change.finish(known = true)
        assertFalse(uncertainty.isUncertain())
        assertFalse(store.uncertain)
    }

    @Test
    fun `a toggle that completes, even with a failing exit status, leaves nothing uncertain`() = runTest {
        StockTonalControl.applyDisabled(true, uncertainty) { ok() }
        StockTonalControl.applyDisabled(false, uncertainty) { ok(exit = 1) }
        // su never started: nothing ran.
        StockTonalControl.applyDisabled(false, uncertainty) { ok(exit = RootShell.EXEC_FAILED) }
        assertFalse(uncertainty.isUncertain())
    }

    @Test
    fun `a toggle timeout keeps ownership uncertain until reboot`() = runTest {
        assertEquals(null, StockTonalControl.applyDisabled(false, uncertainty) { null })
        assertTrue(uncertainty.isUncertain())
        // A later change that completes doesn't clear it, nor does a process restart.
        StockTonalControl.applyDisabled(true, uncertainty) { ok() }
        assertTrue(uncertainty.isUncertain())
        assertTrue(afterProcessRestart().isUncertain())
        // A reboot (the store drops a marker from an earlier boot) is the only way out.
        store.uncertain = false
        assertFalse(OwnershipUncertainty(store).isUncertain())
    }

    @Test
    fun `an unreadable toggle outcome keeps ownership uncertain`() = runTest {
        StockTonalControl.applyDisabled(false, uncertainty) { ok(exit = RootShell.OUTCOME_UNKNOWN) }
        assertTrue(uncertainty.isUncertain())
    }

    @Test
    fun `a toggle cancelled after su started keeps ownership uncertain`() = runTest {
        val thrown = runCatching {
            StockTonalControl.applyDisabled(false, uncertainty) { throw CancellationException("Settings closed") }
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertTrue(uncertainty.isUncertain())
    }

    @Test
    fun `a hand-off fallback that timed out after it was sent keeps ownership uncertain`() = runTest {
        suspend fun handOff(e: Exception) = StockTonalControl.trackOwnershipChange(uncertainty) {
            StockTonalControl.Tracked(false, known = StockTonalControl.handOffResultKnown(e))
        }
        handOff(ConnectException("refused"))
        handOff(ApiHttpException(502, "daemon unreachable"))
        assertFalse(uncertainty.isUncertain())
        handOff(SocketTimeoutException("read timed out"))
        assertTrue(uncertainty.isUncertain())
    }

    @Test
    fun `two changes at once clear only when both are known`() {
        val a = uncertainty.begin()
        val b = uncertainty.begin()
        a.finish(known = true)
        assertTrue(uncertainty.isUncertain())
        b.finish(known = true)
        assertFalse(uncertainty.isUncertain())
    }

    @Test
    fun `a cancellation after su started is rethrown, not reported as su not starting`() {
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
