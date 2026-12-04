package com.swonal.kiosk.db

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * [SwonalDatabase.close] against a query in flight: closing the native connection under a
 * statement being prepared on it is a use-after-free in the bundled SQLite (a SIGSEGV), so a
 * close waits for the running block, and nothing reaches the connection once it is closed.
 */
class SwonalDatabaseCloseTest {

    @TempDir
    lateinit var tempDir: Path

    private fun dbPath() = tempDir.resolve("kiosk.db").toFile().absolutePath

    @Test
    fun `close waits for a running query and the query keeps a live connection`() {
        val db = SwonalDatabase(dbPath())
        runBlocking { db.createUser("Bea") }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val queryResult = AtomicReference<Result<Long>?>(null)

        val query = thread(name = "query") {
            queryResult.set(runCatching {
                runBlocking {
                    db.withDb { c ->
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS)) { "never released" }
                        // Prepares a statement on the connection after close() was called.
                        db.queryLongUnlocked(c, "SELECT COUNT(*) FROM users")
                    }
                }
            })
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the query never started")

        val closer = thread(name = "closer") {
            db.close()
            closed.countDown()
        }
        try {
            assertFalse(
                closed.await(300, TimeUnit.MILLISECONDS),
                "close() returned while a query still held the connection"
            )
        } finally {
            release.countDown()
        }
        assertTrue(closed.await(10, TimeUnit.SECONDS), "close() never returned after the query finished")
        query.join(10_000)
        closer.join(10_000)

        val result = queryResult.get()
        assertEquals(1L, result?.getOrThrow(), "the in-flight query failed: $result")
    }

    @Test
    fun `a query after close is cancelled instead of reaching the connection`() {
        val db = SwonalDatabase(dbPath())
        runBlocking { db.createUser("Bea") }
        db.close()

        runBlocking {
            assertThrows<CancellationException> { db.withDb { c -> db.queryLongUnlocked(c, "SELECT 1") } }
            assertThrows<CancellationException> { db.withTx { c -> db.queryLongUnlocked(c, "SELECT 1") } }

            // A background job that runs after close ends quietly, as a cancelled job.
            val failure = AtomicReference<Throwable?>(null)
            val job = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try {
                    db.listUsers()
                } catch (t: Throwable) {
                    failure.set(t)
                    throw t
                }
            }
            job.join()
            assertTrue(job.isCancelled, "the job wasn't cancelled")
            assertTrue(failure.get() is CancellationException, "the job failed with ${failure.get()}")
        }

        // Closing again is a no-op.
        db.close()
    }
}
