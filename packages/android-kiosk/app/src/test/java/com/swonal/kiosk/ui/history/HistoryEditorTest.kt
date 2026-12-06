package com.swonal.kiosk.ui.history

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HistoryEditorTest {

    @Test
    fun `a change that commits after History closed still refreshes the repository`() = runBlocking {
        val writing = CompletableDeferred<Unit>()
        val commit = CompletableDeferred<Unit>()
        var committed = false
        var refreshed = false
        var resultSeen = false
        val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            runToCompletion(
                op = { writing.complete(Unit); commit.await(); committed = true; true },
                changed = { it },
                refresh = { refreshed = true }
            )
            resultSeen = true
        }
        writing.await()
        job.cancel() // History closes while the write runs
        commit.complete(Unit)
        job.join()

        assertTrue(committed)
        assertTrue(refreshed)
        assertFalse(resultSeen, "a cancelled caller doesn't act on the result")
    }

    @Test
    fun `no refresh when nothing changed, and a failed refresh keeps the result`() = runBlocking {
        var refreshes = 0
        assertEquals(false, runToCompletion(op = { false }, changed = { it }, refresh = { refreshes++ }))
        assertEquals(0, refreshes)
        assertEquals(true, runToCompletion(op = { true }, changed = { it }, refresh = { error("db busy") }))
    }

    @Test
    fun `the edit gate follows the lock and the active workout`() {
        assertTrue(HistoryEditGate(authRequired = false, activeSessionId = "w2").canEdit("w1"))
        assertFalse(HistoryEditGate(authRequired = false, activeSessionId = "w1").canEdit("w1"))
        assertFalse(HistoryEditGate(authRequired = true, activeSessionId = null).canEdit("w1"))
        assertTrue(HistoryEditGate(false, "w1") != HistoryEditGate(false, null))
    }
}
