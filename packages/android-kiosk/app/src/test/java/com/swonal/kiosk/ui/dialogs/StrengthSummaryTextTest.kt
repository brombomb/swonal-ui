package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.strength.StrengthGroup
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthRegion
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.strength.StrengthScore
import com.swonal.kiosk.ui.dialogs.summary.STRENGTH_TREND_POINTS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.Locale

/**
 * The summary's Strength Score tile: its text ([strengthSummaryText]) and its time-limited load
 * ([loadStrengthSummary]).
 */
class StrengthSummaryTextTest {

    private fun point(sessionId: String, startedMs: Long, overall: Int) =
        StrengthPoint(
            sessionId, startedMs, StrengthScore(overall, mapOf(StrengthRegion.UPPER to overall), mapOf(StrengthGroup.CHEST to overall)),
            setOf(StrengthGroup.CHEST)
        )

    private val history = listOf(
        point("s-1", 1_000L, 500),
        point("s-2", 2_000L, 508),
        point("s-3", 3_000L, 505),
        point("s-4", 4_000L, 505)
    )

    private fun report(points: List<StrengthPoint>) = StrengthReport(points.lastOrNull()?.score, points, emptyList())

    @Test
    fun `a higher score than the workout before shows an up arrow and the change, in the success colors`() {
        assertEquals(
            StrengthSummaryText("508", "▲ 8", up = true, "Strength Score 508, up 8", listOf(500, 508)),
            strengthSummaryText(history, "s-2")
        )
    }

    @Test
    fun `a lower score shows a down arrow and the drop, not in the success colors`() {
        assertEquals(
            StrengthSummaryText("505", "▼ 3", up = false, "Strength Score 505, down 3", listOf(500, 508, 505)),
            strengthSummaryText(history, "s-3")
        )
    }

    @Test
    fun `the same shown score is no change`() {
        assertEquals(
            StrengthSummaryText("505", "No change", up = false, "Strength Score 505, no change", listOf(500, 508, 505, 505)),
            strengthSummaryText(history, "s-4")
        )
    }

    @Test
    fun `the lifter's first scored workout says first, with a one-point trend`() {
        assertEquals(
            StrengthSummaryText("500", "First score", up = false, "First Strength Score: 500", listOf(500)),
            strengthSummaryText(history, "s-1")
        )
        assertEquals("640", strengthSummaryText(listOf(point("only", 1L, 640)), "only")?.score)
    }

    @Test
    fun `the trend ends at this workout and keeps at most the last seven points`() {
        val long = (1..10).map { point("w-$it", it * 1_000L, 500 + it) }
        assertEquals(listOf(504, 505, 506, 507, 508, 509, 510), strengthSummaryText(long, "w-10")?.trend)
        // An older workout's trend leaves out the workouts after it.
        assertEquals(listOf(501, 502, 503), strengthSummaryText(long, "w-3")?.trend)
        assertEquals(STRENGTH_TREND_POINTS, strengthSummaryText(long, "w-8")?.trend?.size)
    }

    @Test
    fun `a workout without a point, or no history at all, gives no line`() {
        assertNull(strengthSummaryText(history, "s-unscored"))
        assertNull(strengthSummaryText(emptyList(), "s-1"))
    }

    @Test
    fun `the change is against the point just before this workout, not the latest score`() {
        // A summary shown again for an older workout still compares with the workout before it.
        assertEquals("▲ 8", strengthSummaryText(history, "s-2")?.change)
        val later = history + point("s-5", 5_000L, 900)
        assertEquals("▼ 3", strengthSummaryText(later, "s-3")?.change)
    }

    @Test
    fun `numbers use ASCII digits whatever the device locale`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            val tile = strengthSummaryText(listOf(point("a", 1L, 1_012), point("b", 2L, 1_024)), "b")
            assertEquals("1024", tile?.score)
            assertEquals("▲ 12", tile?.change)
            assertEquals("Strength Score 1024, up 12", tile?.spoken)
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun `the load returns the tile for the workout within the limit`() = runTest {
        val got = loadStrengthSummary(StrengthSummaryLine.LOAD_TIMEOUT_MS, "s-2", stillWanted = { true }) {
            delay(StrengthSummaryLine.LOAD_TIMEOUT_MS - 1)
            report(history)
        }
        assertEquals("Strength Score 508, up 8", got?.spoken)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a read past the limit gives nothing, at the limit`() = runTest {
        val got = loadStrengthSummary(StrengthSummaryLine.LOAD_TIMEOUT_MS, "s-2", stillWanted = { true }) { awaitCancellation() }
        assertNull(got)
        assertEquals(StrengthSummaryLine.LOAD_TIMEOUT_MS, currentTime)
    }

    @Test
    fun `a failed read, or no report, gives nothing`() = runTest {
        assertNull(loadStrengthSummary(StrengthSummaryLine.LOAD_TIMEOUT_MS, "s-2", stillWanted = { true }) { throw IllegalStateException("db closed") })
        assertNull(loadStrengthSummary(StrengthSummaryLine.LOAD_TIMEOUT_MS, "s-2", stillWanted = { true }) { null })
    }

    @Test
    fun `a report without this workout gives nothing`() = runTest {
        assertNull(loadStrengthSummary(StrengthSummaryLine.LOAD_TIMEOUT_MS, "s-other", stillWanted = { true }) { report(history) })
    }

    @Test
    fun `the view gone during the load shows nothing`() = runTest {
        var wanted = true
        val got = loadStrengthSummary(StrengthSummaryLine.LOAD_TIMEOUT_MS, "s-2", read = { wanted = false; report(history) },
            stillWanted = { wanted })
        assertNull(got)
    }

    @Test
    fun `the tile waits as long as the awards card`() {
        assertEquals(AwardsSummaryCard.LOAD_TIMEOUT_MS, StrengthSummaryLine.LOAD_TIMEOUT_MS)
    }

    @Test
    fun `cancellation is not swallowed`() = runTest {
        val thrown = try {
            loadStrengthSummary(StrengthSummaryLine.LOAD_TIMEOUT_MS, "s-2", stillWanted = { true }) { throw CancellationException("view destroyed") }
            null
        } catch (e: CancellationException) {
            e
        }
        assertEquals("view destroyed", thrown?.message)
    }
}
