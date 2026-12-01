package com.swonal.kiosk.heartrate

import com.swonal.kiosk.db.SwonalDatabase
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HeartRateTest {
    private val zones = HeartRateZones(listOf(115, 135, 155, 175))

    @Test
    fun restoresExactTotalsWithoutCountingTimeAcrossRestart() {
        var saved = emptyMap<String, HeartRateCheckpoint>()
        val first = HeartRateRecorder(persist = { saved = it })
        first.record("a", "user", zones, 115, 1000)
        first.record("a", "user", zones, 120, 2000)
        val restored = HeartRateRecorder(saved)
        restored.record("a", "other", zones, 200, 2500)
        restored.record("a", "user", zones, 180, 3000)
        assertEquals("user" to HeartRateSummary(138, 180, 3, 1000, listOf(0L, 1000L, 0L, 0L, 0L), zones), restored.snapshot("a"))
    }

    @Test
    fun decodesUnsignedMeasurementsAndRejectsBadContactOrTruncation() {
        assertEquals(181, decodeHeartRateMeasurement(byteArrayOf(0, 181.toByte())))
        assertEquals(155, decodeHeartRateMeasurement(byteArrayOf(0x07, 155.toByte(), 0)))
        assertNull(decodeHeartRateMeasurement(byteArrayOf(0x04, 100)))
        assertNull(decodeHeartRateMeasurement(byteArrayOf(0x01, 100)))
        assertNull(decodeHeartRateMeasurement(byteArrayOf(0x01, 100, 1)))
        assertNull(decodeHeartRateMeasurement(byteArrayOf(0, 0)))
    }

    @Test
    fun zoneBoundariesAreInclusiveAndMustIncrease() {
        assertEquals(listOf(1, 2, 2, 3, 4, 5), listOf(114, 115, 134, 135, 155, 175).map(zones::zone))
        assertThrows(IllegalArgumentException::class.java) { HeartRateZones(listOf(115, 135, 135, 175)) }
    }

    @Test
    fun excludesSignalGapsAndUsesTheZoneAtTheStartOfEachInterval() {
        val recorder = HeartRateRecorder()
        recorder.record("workout", "lifter", zones, 115, 1_000L)
        recorder.record("workout", "lifter", zones, 135, 2_000L)
        recorder.record("workout", "lifter", zones, 155, 13_000L)
        recorder.pause()
        recorder.record("workout", "lifter", zones, 175, 14_000L)
        recorder.record("workout", "lifter", zones, 155, 16_000L)
        assertEquals(
            "lifter" to HeartRateSummary(147, 175, 5, 3_000L, listOf(0L, 1_000L, 0L, 0L, 2_000L), zones),
            recorder.snapshot("workout")
        )
    }

    @Test
    fun persistsTheOwnersSummaryOnCompletionAndPreservesItOnRetry() = runBlocking {
        SwonalDatabase(":memory:").use { db ->
            val lifter = db.createUser("Lifter")
            val other = db.createUser("Other")
            val workout = db.createSession(lifter.id, null)
            val summary = HeartRateSummary(125, 130, 2, 1_000L, listOf(0L, 1_000L, 0L, 0L, 0L), zones)

            assertNull(db.getHeartRateSummary(workout.id, lifter.id))
            db.markSessionCompleted(workout.id, other.id to summary)
            assertNull(db.getHeartRateSummary(workout.id, lifter.id))
            db.markSessionCompleted(workout.id, lifter.id to summary)
            db.markSessionCompleted(workout.id, lifter.id to summary.copy(peakBpm = 180))
            assertEquals(summary, db.getHeartRateSummary(workout.id, lifter.id))
            assertNull(db.getHeartRateSummary(workout.id, other.id))
        }
    }

    @Test
    fun keepsWorkoutsAndProfilesSeparateAndFreezesZonesAtFirstReading() {
        val recorder = HeartRateRecorder()
        recorder.record("first", "lifter", null, 100, 1_000L)
        recorder.record("first", "partner", zones, 180, 2_000L)
        recorder.record("second", "partner", zones, 120, 3_000L)
        recorder.record("first", "lifter", zones, 140, 4_000L)
        assertEquals(
            "lifter" to HeartRateSummary(120, 140, 2, 0, List(5) { 0L }, null),
            recorder.snapshot("first")
        )
        assertEquals("partner", recorder.snapshot("second")?.first)
        assertNull(recorder.snapshot("missing"))
    }
}
