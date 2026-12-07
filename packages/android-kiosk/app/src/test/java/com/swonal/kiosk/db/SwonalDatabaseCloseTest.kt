package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.history.PrLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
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

    /**
     * Waits until [closer] has reached [SwonalDatabase.close]'s wait for the db lock: the hook
     * ran ([reachedLock]) and the thread then parked. Fails if close returned first ([closed]
     * counted down) or the closer never got there.
     */
    private fun awaitCloserWaitingOnLock(
        reachedLock: CountDownLatch,
        closerThread: AtomicReference<Thread?>,
        closed: CountDownLatch,
    ) {
        assertTrue(reachedLock.await(10, TimeUnit.SECONDS), "close() never reached the db lock")
        val t = checkNotNull(closerThread.get())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            assertEquals(1L, closed.count, "close() returned while a query still held the connection")
            val state = t.state
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) break
            assertTrue(System.nanoTime() < deadline, "close() never waited on the db lock (closer is $state)")
            Thread.sleep(5)
        }
        // Parked, and still hasn't returned: it is waiting for the query's lock.
        assertEquals(1L, closed.count, "close() returned while a query still held the connection")
    }

    @Test
    fun `close waits for a running query and the query keeps a live connection`() {
        val db = SwonalDatabase(dbPath())
        runBlocking { db.createUser("Bea") }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reachedLock = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val closerThread = AtomicReference<Thread?>(null)
        val queryResult = AtomicReference<Result<Long>?>(null)
        db.beforeCloseLockForTest = {
            closerThread.set(Thread.currentThread())
            reachedLock.countDown()
        }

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
            awaitCloserWaitingOnLock(reachedLock, closerThread, closed)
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
    fun `close on the thread a running query's caller resumes on doesn't deadlock`() {
        val db = SwonalDatabase(dbPath())
        runBlocking { db.createUser("Bea") }
        // Stands in for the Android main thread: one thread, which the query's caller runs on.
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val callerThread = executor.asCoroutineDispatcher()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reachedLock = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val closerThread = AtomicReference<Thread?>(null)
        val queryResult = AtomicReference<Result<Long>?>(null)
        db.beforeCloseLockForTest = {
            closerThread.set(Thread.currentThread())
            reachedLock.countDown()
        }
        try {
            val scope = CoroutineScope(callerThread)
            scope.launch {
                queryResult.set(runCatching {
                    db.withDb { c ->
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS)) { "never released" }
                        db.queryLongUnlocked(c, "SELECT COUNT(*) FROM users")
                    }
                })
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the query never started")
            // The caller's thread blocks in close() while the query still holds the lock, so a
            // query that must come back to that thread to release the lock never can.
            executor.execute {
                db.close()
                closed.countDown()
            }
            try {
                awaitCloserWaitingOnLock(reachedLock, closerThread, closed)
            } finally {
                release.countDown()
            }
            assertTrue(closed.await(10, TimeUnit.SECONDS), "close() deadlocked against the query it waited for")
            // The query's caller resumes on the executor after close() frees it.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (queryResult.get() == null && System.nanoTime() < deadline) Thread.sleep(5)
            val result = queryResult.get()
            assertEquals(1L, result?.getOrThrow(), "the in-flight query failed: $result")
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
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

    @Test
    fun `an open that fails while it sets up closes its connection`() {
        val path = dbPath()
        SwonalDatabase(path).use { db -> runBlocking { db.createUser("Bea") } }
        // A store from the previous PR log version, whose replay then fails at open.
        BundledSQLiteDriver().open(path).let { c ->
            try {
                c.execSQL("UPDATE app_settings SET value_json = '${PrLog.VERSION - 1}' WHERE key = '${PrLog.VERSION_SETTING_KEY}'")
                c.execSQL(
                    "CREATE TRIGGER fail_pr_upgrade BEFORE UPDATE ON app_settings " +
                        "WHEN NEW.key = '${PrLog.VERSION_SETTING_KEY}' BEGIN SELECT RAISE(ABORT, 'replay failed'); END;"
                )
            } finally {
                c.close()
            }
        }

        val db = SwonalDatabase(path)
        val opened = mutableListOf<SQLiteConnection>()
        db.afterDriverOpenForTest = { opened += it }
        // Each call tries a fresh open, and each failed one is closed rather than left open.
        repeat(2) {
            val err = assertThrows<SQLiteException> { runBlocking { db.withDb { } } }
            // The PR log's upgrade is what failed (the driver's message is empty under unit tests).
            assertTrue(err.stackTrace.any { it.methodName.startsWith("upgradeIfNeededUnlocked") }, err.stackTraceToString())
        }
        assertEquals(2, opened.size)
        opened.forEach { c -> assertThrows<SQLiteException> { c.prepare("SELECT 1").close() } }

        // Once the replay can run, the next call opens and stays open.
        BundledSQLiteDriver().open(path).let { c ->
            try { c.execSQL("DROP TRIGGER fail_pr_upgrade") } finally { c.close() }
        }
        assertEquals(1L, runBlocking { db.withDb { c -> db.queryLongUnlocked(c, "SELECT COUNT(*) FROM users WHERE name = 'Bea'") } })
        assertEquals(3, opened.size)
        db.close()
    }
}
