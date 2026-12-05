package com.swonal.kiosk.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections

class ReleaseSaveQueueTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val saved: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `an enqueued save runs, and waiting for all waits for it`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val q = ReleaseSaveQueue<String>(scope) { gate.await(); saved.add(it) }
        assertTrue(q.enqueue("raw"))
        // Undispatched: the waiter has queued its barrier and suspended before the check below
        val waiter = scope.async(start = CoroutineStart.UNDISPATCHED) { q.awaitAll() }
        assertFalse(waiter.isCompleted)
        gate.complete(Unit)
        withTimeout(5_000) { waiter.await() }
        assertEquals(listOf("raw"), saved)
    }

    @Test
    fun `a Complete Set right after the release saves its reps after the release's own save`() = runBlocking {
        val slowSave = CompletableDeferred<Unit>()
        // The release's save is held up (a busy database); the log's re-save is enqueued after it
        val q = ReleaseSaveQueue<String>(scope) { if (it == "raw reps") slowSave.await(); saved.add(it) }
        q.enqueue("raw reps")
        q.enqueue("logged reps")
        slowSave.complete(Unit)
        withTimeout(5_000) { q.awaitAll() }
        assertEquals(listOf("raw reps", "logged reps"), saved)
    }

    @Test
    fun `saves stay in the order they were enqueued`() = runBlocking {
        val firstGate = CompletableDeferred<Unit>()
        val q = ReleaseSaveQueue<String>(scope) { if (it == "A") firstGate.await(); saved.add(it) }
        q.enqueue("A")
        q.enqueue("B")
        q.enqueue("C")
        firstGate.complete(Unit)
        withTimeout(5_000) { q.awaitAll() }
        assertEquals(listOf("A", "B", "C"), saved)
    }

    @Test
    fun `waiting for all doesn't wait for a save enqueued after it`() = runBlocking {
        val earlierGate = CompletableDeferred<Unit>()
        val laterGate = CompletableDeferred<Unit>()
        val q = ReleaseSaveQueue<String>(scope) {
            when (it) {
                "earlier" -> earlierGate.await()
                "later" -> laterGate.await()
            }
            saved.add(it)
        }
        q.enqueue("earlier")
        // Its barrier goes in now, between the two saves
        val waiter = scope.async(start = CoroutineStart.UNDISPATCHED) { q.awaitAll(); saved.add("waited") }
        q.enqueue("later")
        earlierGate.complete(Unit)
        // Returns while "later" is still held up
        withTimeout(5_000) { waiter.await() }
        assertEquals(listOf("earlier", "waited"), saved.toList())
        laterGate.complete(Unit)
        withTimeout(5_000) { q.awaitAll() }
        assertEquals(listOf("earlier", "waited", "later"), saved)
    }

    @Test
    fun `a failed save doesn't stop the next one`() = runBlocking {
        val q = ReleaseSaveQueue<String>(scope) { if (it == "A") throw IllegalStateException("disk full"); saved.add(it) }
        q.enqueue("A")
        q.enqueue("B")
        withTimeout(5_000) { q.awaitAll() }
        assertEquals(listOf("B"), saved)
    }
}
