package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardEngine
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardInputs
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.AwardWorkout
import com.swonal.kiosk.achievements.EarnedAward
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class AwardsCollectionModelTest {

    private val ny: TimeZone = TimeZone.getTimeZone("America/New_York")

    /** Epoch ms of an ISO time with its offset ("2026-03-03T22:30:00-05:00"). */
    private fun iso(value: String): Long = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(value)!!.time

    private fun ladder(id: AwardId) = AwardCatalog.LADDERS.single { it.id == id }

    /** The engine's award for [tier] of ladder [id], earned in [sessionId] at [startMs]. */
    private fun tier(id: AwardId, number: Int, sessionId: String, startMs: Long): EarnedAward {
        val l = ladder(id)
        return EarnedAward(id, number, l.thresholdOf(number)!!, l.pointsOf(number)!!, sessionId, startMs, weekKey = null)
    }

    /** [ms] as the sections write a date in [tz]. */
    private fun date(ms: Long, tz: TimeZone): String = AwardsCollectionModel.dateFormat(tz).format(Date(ms))

    /** The [instance]-th earning of badge [id]. */
    private fun badge(id: AwardId, instance: Int, sessionId: String, startMs: Long) =
        EarnedAward(id, instance, threshold = null, points = AwardCatalog.badgePoints(id), sessionId = sessionId, sessionStartMs = startMs, weekKey = null)

    /** How [AwardText] labels tier [tier] of ladder [id], earned or not. */
    private fun label(id: AwardId, number: Int, unit: String) = AwardText.tierLabel(tier(id, number, "any", 0L), unit)

    // --- Ladders ---

    @Test
    fun `with nothing earned every ladder lists its tiers, greyed and not tappable`() {
        val rows = AwardsCollectionModel.ladders(emptyList(), "LB", ny)
        assertEquals(AwardCatalog.LADDERS.map { it.id }, rows.map { it.id })
        for (row in rows) {
            val l = ladder(row.id)
            assertEquals(AwardText.name(row.id), row.name)
            assertEquals((1..l.tierCount).map { label(row.id, it, "LB") }, row.pips.map { it.label })
            assertTrue(row.pips.all { it.sessionId == null && it.date == null && it.repeats.isEmpty() })
            assertEquals(
                (1..l.tierCount).map { "${AwardText.name(row.id)}: ${label(row.id, it, "LB")}, not earned yet" },
                row.pips.map { it.description }
            )
        }
    }

    @Test
    fun `an earned tier shows its local date and opens the workout that earned it`() {
        // 22:30 in New York on Mar 3 is already Mar 4 in UTC: the date is the lifter's local one.
        val start = iso("2026-03-03T22:30:00-05:00")
        val earned = listOf(tier(AwardId.WORKOUTS, 1, "s1", iso("2026-01-05T08:00:00Z")), tier(AwardId.WORKOUTS, 2, "s10", start))
        val row = AwardsCollectionModel.ladders(earned, "LB", ny).single { it.id == AwardId.WORKOUTS }
        assertEquals(listOf("s1", "s10", null, null, null, null), row.pips.map { it.sessionId })
        assertEquals(listOf("Jan 5, 2026", "Mar 3, 2026", null, null, null, null), row.pips.map { it.date })
        assertEquals("${AwardText.title(earned[1], "LB")}, earned on Mar 3, 2026", row.pips[1].description)
        assertEquals("Mar 4, 2026", date(start, TimeZone.getTimeZone("UTC")))
    }

    @Test
    fun `endless repeats share one pip with their count, the latest label and the latest workout`() {
        val l = ladder(AwardId.TOTAL_WEIGHT)
        val listed = (1..l.tierCount).map { tier(AwardId.TOTAL_WEIGHT, it, "s$it", iso("2026-01-0${it}T12:00:00Z")) }
        val repeats = (1..3).map { k ->
            tier(AwardId.TOTAL_WEIGHT, l.tierCount + k, "r$k", iso("2026-02-1${k}T12:00:00+01:00"))
        }
        val row = AwardsCollectionModel.ladders(listed + repeats, "LB", ny).single { it.id == AwardId.TOTAL_WEIGHT }
        assertEquals(l.tierCount + 1, row.pips.size)
        val endless = row.pips.last()
        assertEquals("×3", endless.repeats)
        assertEquals(AwardText.tierLabel(repeats.last(), "LB"), endless.label)
        assertEquals("r3", endless.sessionId)
        assertEquals("Feb 13, 2026", endless.date)
        assertEquals(
            "Total weight: top tier repeated 3 times, latest ${AwardText.title(repeats.last(), "LB")} on Feb 13, 2026",
            endless.description
        )
        // Listed tiers keep their own pips.
        assertEquals((1..l.tierCount).map { "s$it" }, row.pips.dropLast(1).map { it.sessionId })
    }

    @Test
    fun `one endless repeat reads in the singular`() {
        val l = ladder(AwardId.WORKOUTS)
        val repeat = tier(AwardId.WORKOUTS, l.tierCount + 1, "r1", iso("2026-04-01T09:00:00-04:00"))
        val endless = AwardsCollectionModel.ladders(listOf(repeat), "LB", ny).single { it.id == AwardId.WORKOUTS }.pips.last()
        assertEquals("×1", endless.repeats)
        assertTrue(endless.description.contains("repeated 1 time,"), endless.description)
    }

    @Test
    fun `ladders without an endless step never get an endless pip`() {
        val l = ladder(AwardId.HEAVY_HITTER)
        val all = (1..l.tierCount).map { tier(AwardId.HEAVY_HITTER, it, "h$it", iso("2026-05-0${it}T10:00:00Z")) }
        val row = AwardsCollectionModel.ladders(all, "LB", ny).single { it.id == AwardId.HEAVY_HITTER }
        assertEquals(l.tierCount, row.pips.size)
        assertTrue(row.pips.all { it.repeats.isEmpty() && it.sessionId != null })
    }

    @Test
    fun `weight tiers are labeled in the lifter's unit`() {
        val earned = listOf(tier(AwardId.HEAVY_HITTER, 1, "h1", iso("2026-05-01T10:00:00Z")))
        val rows = AwardsCollectionModel.ladders(earned, "KG", ny)
        for (id in listOf(AwardId.TOTAL_WEIGHT, AwardId.HEAVY_HITTER)) {
            val pips = rows.single { it.id == id }.pips
            assertEquals((1..ladder(id).tierCount).map { label(id, it, "KG") }, pips.map { it.label })
            assertTrue(pips.all { it.label.endsWith(" kg") }, pips.toString())
        }
    }

    @Test
    fun `the engine's awards land on their pips`() {
        // 12 weekly workouts: Workouts tiers 1 (first) and 2 (10th), Weekly streak tiers 1 (4th week) and 2 (12th).
        val first = iso("2026-01-05T18:00:00-05:00")
        val workouts = (0 until 12).map { i ->
            AwardWorkout(
                sessionId = "w$i", startMs = first + i * WEEK_MS, sets = 2, reps = 20, volumeLb = 800.0, prs = 0,
                heaviestLb = 40.0, exerciseIds = setOf("e1"), catalogGroups = setOf("Back"), modes = emptySet(), partnerJoinMs = null
            )
        }
        val state = AwardEngine.compute(AwardInputs(workouts, Calendar.MONDAY, ny, iso("2026-04-01T12:00:00-04:00")))
        val rows = AwardsCollectionModel.ladders(state.earned, "LB", ny)
        assertEquals(listOf("w0", "w9", null, null, null, null), rows.single { it.id == AwardId.WORKOUTS }.pips.map { it.sessionId })
        assertEquals(listOf("w3", "w11", null, null), rows.single { it.id == AwardId.WEEKLY_STREAK }.pips.map { it.sessionId })
        assertEquals("Jan 5, 2026", rows.single { it.id == AwardId.WORKOUTS }.pips[0].date)
    }

    // --- Badges ---

    @Test
    fun `the grid lists every badge in order, unearned ones with their rule`() {
        val tiles = AwardsCollectionModel.badges(emptyList(), "LB", ny)
        val expected = listOf(
            AwardId.PR_HAUL, AwardId.BIG_DAY, AwardId.WORK_IN, AwardId.FULL_BODY_WEEK,
            AwardId.COMEBACK, AwardId.STRONG_WEEK, AwardId.MODE_EXPLORER
        )
        assertEquals(expected, tiles.map { it.id })
        assertEquals(expected, AwardsCollectionModel.BADGES)
        for (t in tiles) {
            assertEquals(AwardText.name(t.id), t.name)
            assertEquals(AwardText.rule(t.id, "LB"), t.detail)
            assertNull(t.sessionId)
            assertEquals("${t.name}: not earned yet. ${t.detail}", t.description)
        }
    }

    @Test
    fun `an unearned badge's rule is in the lifter's unit`() {
        val bigDay = AwardsCollectionModel.badges(emptyList(), "KG", ny).single { it.id == AwardId.BIG_DAY }
        assertEquals(AwardText.rule(AwardId.BIG_DAY, "KG"), bigDay.detail)
        assertTrue(bigDay.detail.contains(" kg "), bigDay.detail)
    }

    @Test
    fun `a badge earned once shows its date and opens that workout`() {
        val tile = AwardsCollectionModel.badges(listOf(badge(AwardId.COMEBACK, 1, "c1", iso("2026-06-01T07:15:00-04:00"))), "LB", ny)
            .single { it.id == AwardId.COMEBACK }
        assertEquals("Jun 1, 2026", tile.detail)
        assertEquals("c1", tile.sessionId)
        assertEquals("Comeback: earned on Jun 1, 2026", tile.description)
    }

    @Test
    fun `a repeated badge shows its count and latest date and opens the latest workout`() {
        val earned = listOf(
            badge(AwardId.STRONG_WEEK, 1, "a", iso("2026-01-06T10:00:00Z")),
            tier(AwardId.WORKOUTS, 1, "a", iso("2026-01-06T10:00:00Z")),
            badge(AwardId.STRONG_WEEK, 2, "b", iso("2026-01-14T10:00:00Z")),
            badge(AwardId.STRONG_WEEK, 3, "c", iso("2026-01-21T23:30:00-05:00"))
        )
        val tile = AwardsCollectionModel.badges(earned, "LB", ny).single { it.id == AwardId.STRONG_WEEK }
        assertEquals("×3 · Jan 21, 2026", tile.detail)
        assertEquals("c", tile.sessionId)
        assertEquals("Strong week: earned 3 times, latest on Jan 21, 2026", tile.description)
        // Other badges stay unearned.
        assertTrue(AwardsCollectionModel.badges(earned, "LB", ny).filter { it.id != AwardId.STRONG_WEEK }.all { it.sessionId == null })
    }

    @Test
    fun `dates use the given zone and ASCII digits whatever the default locale`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("Dec 31, 2025", date(iso("2026-01-01T03:00:00Z"), ny))
            assertEquals("Jan 1, 2026", date(iso("2026-01-01T03:00:00Z"), TimeZone.getTimeZone("UTC")))
        } finally {
            Locale.setDefault(saved)
        }
    }

    private companion object {
        const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
    }
}
