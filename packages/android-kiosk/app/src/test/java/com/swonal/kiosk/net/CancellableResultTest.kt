package com.swonal.kiosk.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CancellableResultTest {

    @Test
    fun `a value is a success`() {
        assertEquals(Result.success(42), runCatchingCancellable { 42 })
    }

    @Test
    fun `an ordinary failure is a failure (the missing-setting fallback still applies)`() {
        val r = runCatchingCancellable<Int> { throw IllegalStateException("db busy") }
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `cancellation is rethrown, never turned into a failure`() {
        assertThrows<CancellationException> { runCatchingCancellable<Int> { throw CancellationException("stop") } }
    }

    @Test
    fun `a cancelled lookup stops the caller instead of carrying on with fallback settings`() = runBlocking {
        var carriedOn = false
        val started = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable {
                started.complete(Unit)
                awaitCancellation()
            }
            carriedOn = true
        }
        started.await()
        job.cancel()
        job.join()
        assertFalse(carriedOn)
    }
}
