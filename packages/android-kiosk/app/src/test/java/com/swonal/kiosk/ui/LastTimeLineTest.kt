package com.swonal.kiosk.ui

import com.swonal.kiosk.db.history.LastTime
import com.swonal.kiosk.db.history.LastTimeSet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The "Last time" line follows the lifter whose turn it is, and never shows another lifter's line meanwhile. */
@OptIn(ExperimentalCoroutinesApi::class)
class LastTimeLineTest {

    private fun key(user: String, sets: Long = 0, exercise: String = "bench") =
        LastTimeLine.Key(user, exercise, "s-now", "LB", sets)

    private fun lt(weight: Double) =
        LastTime("s-old", "2026-11-28T15:00:00.000Z", listOf(LastTimeSet(weight, 10)), prWeightLb = null, prReps = null)

    @Test
    fun `a turn change clears the old lifter's line before the new lookup returns`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<LastTimeLine.Key?>(key("alex"))
        val pending = mutableMapOf<String, CompletableDeferred<LastTime?>>()
        val shown = mutableListOf<String?>()
        val job = launch {
            LastTimeLine.keyTexts(keys) { k -> CompletableDeferred<LastTime?>().also { pending[k.userId] = it }.await() }
                .collect { shown += it }
        }
        pending.getValue("alex").complete(lt(60.0))
        assertTrue(shown.last()!!.contains("60×10"), shown.toString())

        // Taylor's turn: Alex's line goes away at once, while Taylor's lookup is still running
        keys.value = key("taylor")
        assertEquals(null, shown.last())
        pending.getValue("taylor").complete(lt(40.0))
        assertTrue(shown.last()!!.contains("40×10"), shown.toString())
        job.cancel()
    }

    @Test
    fun `a turn change clears the line even while a refresh's read can't stop`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<LastTimeLine.Key?>(key("alex"))
        val readRunning = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        val taylors = CompletableDeferred<LastTime?>()
        val shown = mutableListOf<String?>()
        val job = launch {
            LastTimeLine.keyTexts(keys) { k ->
                when {
                    k.userId == "taylor" -> taylors.await()
                    k.setsLogged == 0L -> lt(60.0)
                    // Like a SQLite read in withDb: it blocks an IO thread and ignores cancellation
                    else -> withContext(Dispatchers.IO) { readRunning.countDown(); finishRead.await(); lt(65.0) }
                }
            }.collect { shown += it }
        }
        try {
            assertTrue(shown.last()!!.contains("60×10"), shown.toString())
            keys.value = key("alex", sets = 1)
            assertTrue(readRunning.await(5, TimeUnit.SECONDS), "the refresh's read never started")

            // Taylor's turn while Alex's refresh is mid-read: Alex's line goes at once
            keys.value = key("taylor")
            assertEquals(null, shown.last(), shown.toString())
            taylors.complete(lt(40.0))
            assertTrue(shown.last()!!.contains("40×10"), shown.toString())
        } finally {
            finishRead.countDown()
        }
        job.cancel()
    }

    @Test
    fun `a refresh after a set keeps the line up until the new text arrives`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<LastTimeLine.Key?>(key("alex"))
        var next = CompletableDeferred<LastTime?>()
        val shown = mutableListOf<String?>()
        val job = launch {
            LastTimeLine.keyTexts(keys) { next.await() }.collect { shown += it }
        }
        next.complete(lt(60.0))
        val before = shown.size
        next = CompletableDeferred()
        keys.value = key("alex", sets = 1)
        // No blink while the refresh runs
        assertEquals(before, shown.size)
        next.complete(lt(65.0))
        assertTrue(shown.last()!!.contains("65×10"), shown.toString())
        assertTrue(shown.drop(before).none { it == null }, shown.toString())
        job.cancel()
    }

    @Test
    fun `a superseded lookup never reaches the screen`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<LastTimeLine.Key?>(key("alex"))
        val pending = mutableMapOf<String, CompletableDeferred<LastTime?>>()
        val shown = mutableListOf<String?>()
        val job = launch {
            LastTimeLine.keyTexts(keys) { k -> CompletableDeferred<LastTime?>().also { pending[k.exercise()] = it }.await() }
                .collect { shown += it }
        }
        keys.value = key("alex", exercise = "row")
        pending.getValue("bench").complete(lt(99.0))
        pending.getValue("row").complete(lt(30.0))
        assertTrue(shown.none { it?.contains("99×10") == true }, shown.toString())
        assertTrue(shown.last()!!.contains("30×10"), shown.toString())
        job.cancel()
    }

    private fun LastTimeLine.Key.exercise() = exerciseId
}
