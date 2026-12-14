package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardEngine
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardInputs
import com.swonal.kiosk.achievements.AwardProgress
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.AwardWorkout
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.ui.history.AwardsCollectionModel.BadgeStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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

    /** A plain workout of the lifter (one exercise, Back, no PRs, no partner). */
    private fun workout(sessionId: String, startMs: Long, volumeLb: Double = 800.0, groups: Set<String> = setOf("Back")) = AwardWorkout(
        sessionId = sessionId, startMs = startMs, sets = 2, reps = 20, volumeLb = volumeLb, prs = 0, heaviestLb = 40.0,
        exerciseIds = setOf("e1"), catalogGroups = groups, modes = emptySet(), partnerJoinMs = null
    )

    /** The engine's state for [workouts] at [nowMs] (Monday weeks, New York). */
    private fun state(workouts: List<AwardWorkout>, nowMs: Long): AwardState =
        AwardEngine.compute(AwardInputs(workouts, Calendar.MONDAY, ny, nowMs))

    private fun ladders(state: AwardState, unit: String = "LB") = AwardsCollectionModel.ladders(state.earned, state.progress, unit, ny)

    private fun badges(state: AwardState, unit: String = "LB") = AwardsCollectionModel.badges(state.earned, state.progress, unit, ny)

    // --- Ladders ---

    @Test
    fun `with nothing earned every ladder lists its tiers greyed, with a bar toward its first tier and its points`() {
        val rows = ladders(state(emptyList(), iso("2026-04-01T12:00:00-04:00")))
        assertEquals(AwardCatalog.LADDERS.map { it.id }, rows.map { it.id })
        for (row in rows) {
            val l = ladder(row.id)
            assertEquals(AwardText.name(row.id), row.name)
            assertEquals((1..l.tierCount).map { label(row.id, it, "LB") }, row.pips.map { it.label })
            assertTrue(row.pips.none { it.earned || it.date != null || it.repeats.isNotEmpty() })
            assertFalse(row.complete)
            assertEquals("next ${AwardText.pointsText(l.pointsOf(1)!!)}", row.nextPointsText)
            assertEquals(0f, row.bar!!.fraction)
        }
        val weight = rows.single { it.id == AwardId.TOTAL_WEIGHT }
        assertEquals("0 / 10,000 lb", weight.bar!!.text)
        assertEquals("next +10 pts", weight.nextPointsText)
        assertEquals("Total weight, 0 of 6 tiers earned. 0 of 10,000 lb, next tier 10 points.", weight.description)
    }

    @Test
    fun `an earned tier shows its local date`() {
        // 22:30 in New York on Mar 3 is already Mar 4 in UTC: the date is the lifter's local one.
        val start = iso("2026-03-03T22:30:00-05:00")
        val earned = listOf(tier(AwardId.WORKOUTS, 1, "s1", iso("2026-01-05T08:00:00Z")), tier(AwardId.WORKOUTS, 2, "s10", start))
        val row = AwardsCollectionModel.ladders(earned, emptyList(), "LB", ny).single { it.id == AwardId.WORKOUTS }
        assertEquals(listOf(true, true, false, false, false, false), row.pips.map { it.earned })
        assertEquals(listOf("Jan 5, 2026", "Mar 3, 2026", null, null, null, null), row.pips.map { it.date })
        assertEquals("Mar 4, 2026", date(start, TimeZone.getTimeZone("UTC")))
    }

    @Test
    fun `an open ladder shows current over target as Next up does, its fill and the next tier's points`() {
        // 45,000.7 lb in total: tier 1 (10,000) earned, tier 2 (100,000) next.
        val progress = listOf(AwardProgress(AwardId.TOTAL_WEIGHT, 45_000.7, 100_000.0))
        val earned = listOf(tier(AwardId.TOTAL_WEIGHT, 1, "w1", iso("2026-02-02T09:00:00-05:00")))
        val row = AwardsCollectionModel.ladders(earned, progress, "LB", ny).single { it.id == AwardId.TOTAL_WEIGHT }
        assertEquals("45,000 / 100,000 lb", row.bar!!.text)
        assertEquals(AwardsTabModel.progressText(progress[0], "LB"), row.bar!!.text)
        assertEquals(0.450007f, row.bar!!.fraction, 1e-6f)
        assertEquals("45,000 of 100,000 lb", row.bar!!.spoken)
        assertEquals("next +25 pts", row.nextPointsText)
        assertFalse(row.complete)
        assertEquals("Total weight, 1 of 6 tiers earned. 45,000 of 100,000 lb, next tier 25 points.", row.description)
    }

    @Test
    fun `an open ladder's numbers are in the lifter's unit`() {
        val progress = listOf(AwardProgress(AwardId.TOTAL_WEIGHT, 45_000.0, 100_000.0))
        val row = AwardsCollectionModel.ladders(emptyList(), progress, "KG", ny).single { it.id == AwardId.TOTAL_WEIGHT }
        assertEquals(AwardsTabModel.progressText(progress[0], "KG"), row.bar!!.text)
        assertTrue(row.bar!!.text.endsWith(" kg"), row.bar!!.text)
    }

    @Test
    fun `a ladder past its listed tiers aims at the next repeat, worth the ladder's repeat points`() {
        val l = ladder(AwardId.WORKOUTS)
        val listed = (1..l.tierCount).map { tier(AwardId.WORKOUTS, it, "s$it", iso("2026-01-0${it}T12:00:00Z")) }
        val progress = listOf(AwardProgress(AwardId.WORKOUTS, 512.0, 600.0))
        val row = AwardsCollectionModel.ladders(listed, progress, "LB", ny).single { it.id == AwardId.WORKOUTS }
        assertEquals("512 / 600", row.bar!!.text)
        assertEquals("next ${AwardText.pointsText(l.repeatPoints!!)}", row.nextPointsText)
        assertEquals("next +100 pts", row.nextPointsText)
        assertEquals("Workouts, 6 of 6 tiers earned. 512 of 600, next tier 100 points.", row.description)
    }

    @Test
    fun `endless repeats share one pip with their count, the latest label and date, and are counted in the description`() {
        val l = ladder(AwardId.TOTAL_WEIGHT)
        val listed = (1..l.tierCount).map { tier(AwardId.TOTAL_WEIGHT, it, "s$it", iso("2026-01-0${it}T12:00:00Z")) }
        val repeats = (1..3).map { k ->
            tier(AwardId.TOTAL_WEIGHT, l.tierCount + k, "r$k", iso("2026-02-1${k}T12:00:00+01:00"))
        }
        val progress = listOf(AwardProgress(AwardId.TOTAL_WEIGHT, 8_500_000.0, 9_000_000.0))
        val row = AwardsCollectionModel.ladders(listed + repeats, progress, "LB", ny).single { it.id == AwardId.TOTAL_WEIGHT }
        assertEquals(l.tierCount + 1, row.pips.size)
        val endless = row.pips.last()
        assertEquals("×3", endless.repeats)
        assertEquals(AwardText.tierLabel(repeats.last(), "LB"), endless.label)
        assertEquals("Feb 13, 2026", endless.date)
        assertTrue(row.pips.all { it.earned })
        assertEquals(
            "Total weight, 6 of 6 tiers earned, top tier repeated 3 times. 8,500,000 of 9,000,000 lb, next tier 100 points.",
            row.description
        )
    }

    @Test
    fun `one endless repeat reads in the singular`() {
        val l = ladder(AwardId.WORKOUTS)
        val repeat = tier(AwardId.WORKOUTS, l.tierCount + 1, "r1", iso("2026-04-01T09:00:00-04:00"))
        val row = AwardsCollectionModel.ladders(listOf(repeat), emptyList(), "LB", ny).single { it.id == AwardId.WORKOUTS }
        assertEquals("×1", row.pips.last().repeats)
        assertTrue(row.description.contains("top tier repeated 1 time."), row.description)
    }

    @Test
    fun `a finished ladder is complete, with no bar, no next points and no endless pip`() {
        val l = ladder(AwardId.HEAVY_HITTER)
        val all = (1..l.tierCount).map { tier(AwardId.HEAVY_HITTER, it, "h$it", iso("2026-05-0${it}T10:00:00Z")) }
        // The engine leaves a finished ladder out of progress; other ladders' entries don't count.
        val progress = listOf(AwardProgress(AwardId.WORKOUTS, 3.0, 10.0))
        val row = AwardsCollectionModel.ladders(all, progress, "LB", ny).single { it.id == AwardId.HEAVY_HITTER }
        assertTrue(row.complete)
        assertNull(row.bar)
        assertEquals("", row.nextPointsText)
        assertEquals(l.tierCount, row.pips.size)
        assertTrue(row.pips.all { it.repeats.isEmpty() && it.earned })
        assertEquals("Heavy hitter, 3 of 3 tiers earned. Complete.", row.description)
        assertEquals("Complete ✓", AwardsCollectionModel.COMPLETE)
    }

    @Test
    fun `progress that can't be drawn shows no bar but keeps the points and isn't complete`() {
        for (bad in listOf(
            AwardProgress(AwardId.REPS, Double.NaN, 1_000.0),
            AwardProgress(AwardId.REPS, 10.0, 0.0),
            AwardProgress(AwardId.REPS, 10.0, Double.POSITIVE_INFINITY)
        )) {
            val row = AwardsCollectionModel.ladders(emptyList(), listOf(bad), "LB", ny).single { it.id == AwardId.REPS }
            assertNull(row.bar, bad.toString())
            assertFalse(row.complete)
        }
        val row = AwardsCollectionModel.ladders(emptyList(), listOf(AwardProgress(AwardId.REPS, Double.NaN, 1_000.0)), "LB", ny)
            .single { it.id == AwardId.REPS }
        assertEquals("next +25 pts", row.nextPointsText)
        assertEquals("Reps, 0 of 4 tiers earned. Next tier 25 points.", row.description)
    }

    @Test
    fun `weight tiers are labeled in the lifter's unit`() {
        val earned = listOf(tier(AwardId.HEAVY_HITTER, 1, "h1", iso("2026-05-01T10:00:00Z")))
        val rows = AwardsCollectionModel.ladders(earned, emptyList(), "KG", ny)
        for (id in listOf(AwardId.TOTAL_WEIGHT, AwardId.HEAVY_HITTER)) {
            val pips = rows.single { it.id == id }.pips
            assertEquals((1..ladder(id).tierCount).map { label(id, it, "KG") }, pips.map { it.label })
            assertTrue(pips.all { it.label.endsWith(" kg") }, pips.toString())
        }
    }

    @Test
    fun `the engine's awards and progress land on their rows`() {
        // 12 weekly workouts: Workouts tiers 1 (first) and 2 (10th), Weekly streak tiers 1 (4th week) and 2 (12th).
        val first = iso("2026-01-05T18:00:00-05:00")
        val workouts = (0 until 12).map { i -> workout("w$i", first + i * WEEK_MS) }
        val rows = ladders(state(workouts, iso("2026-04-01T12:00:00-04:00")))
        val done = rows.single { it.id == AwardId.WORKOUTS }
        assertEquals(listOf(true, true, false, false, false, false), done.pips.map { it.earned })
        assertEquals("Jan 5, 2026", done.pips[0].date)
        assertEquals("12 / 50", done.bar!!.text)
        assertEquals("next +75 pts", done.nextPointsText)
        assertEquals(listOf(true, true, false, false), rows.single { it.id == AwardId.WEEKLY_STREAK }.pips.map { it.earned })
    }

    // --- Badges ---

    @Test
    fun `the grid lists every badge in order with its points, and with nothing earned its bar or rule`() {
        val tiles = badges(state(emptyList(), iso("2026-04-01T12:00:00-04:00")))
        val expected = listOf(
            AwardId.PR_HAUL, AwardId.BIG_DAY, AwardId.WORK_IN, AwardId.FULL_BODY_WEEK,
            AwardId.COMEBACK, AwardId.STRONG_WEEK, AwardId.MODE_EXPLORER, AwardId.NEW_HIGH, AwardId.LEVEL_UP,
            AwardId.ANNIVERSARY
        )
        assertEquals(expected, tiles.map { it.id })
        assertEquals(expected, AwardsCollectionModel.BADGES)
        for (t in tiles) {
            assertEquals(AwardText.name(t.id), t.name)
            assertEquals(AwardText.pointsText(AwardCatalog.badgePoints(t.id)), t.pointsText)
            assertNull(t.earned)
        }
        fun status(id: AwardId) = tiles.single { it.id == id }.status
        for (id in listOf(AwardId.PR_HAUL, AwardId.BIG_DAY, AwardId.COMEBACK, AwardId.NEW_HIGH, AwardId.LEVEL_UP, AwardId.ANNIVERSARY)) {
            assertEquals(BadgeStatus.Rule(AwardText.rule(id, "LB")), status(id))
        }
        assertEquals("0 / 10", (status(AwardId.WORK_IN) as BadgeStatus.Progress).bar.text)
        assertEquals("0 / 5", (status(AwardId.MODE_EXPLORER) as BadgeStatus.Progress).bar.text)
        assertEquals("0 / 2 this week", (status(AwardId.STRONG_WEEK) as BadgeStatus.Progress).bar.text)
        assertEquals("0 / ${AwardCatalog.FULL_BODY_GROUPS.size} this week", (status(AwardId.FULL_BODY_WEEK) as BadgeStatus.Progress).bar.text)
        assertEquals("+15 pts", tiles.single { it.id == AwardId.PR_HAUL }.pointsText)
        assertEquals(
            "PR haul, 15 points. Not earned yet. ${AwardText.rule(AwardId.PR_HAUL, "LB")}.",
            tiles.single { it.id == AwardId.PR_HAUL }.description
        )
        assertEquals("Work-in, 50 points. Not earned yet. 0 of 10.", tiles.single { it.id == AwardId.WORK_IN }.description)
        assertEquals("Strong week, 10 points. Not earned yet. 0 of 2 this week.", tiles.single { it.id == AwardId.STRONG_WEEK }.description)
    }

    @Test
    fun `a badge's rule is in the lifter's unit`() {
        val bigDay = AwardsCollectionModel.badges(emptyList(), emptyList(), "KG", ny).single { it.id == AwardId.BIG_DAY }
        val rule = (bigDay.status as BadgeStatus.Rule).text
        assertEquals(AwardText.rule(AwardId.BIG_DAY, "KG"), rule)
        assertTrue(rule.contains(" kg "), rule)
    }

    @Test
    fun `a one-workout feat earned once shows its date and keeps its rule`() {
        val tile = AwardsCollectionModel.badges(listOf(badge(AwardId.COMEBACK, 1, "c1", iso("2026-06-01T07:15:00-04:00"))), emptyList(), "LB", ny)
            .single { it.id == AwardId.COMEBACK }
        assertEquals("Jun 1, 2026", tile.earned)
        assertEquals(BadgeStatus.Rule(AwardText.rule(AwardId.COMEBACK, "LB")), tile.status)
        assertEquals("+25 pts", tile.pointsText)
        assertEquals("Comeback, 25 points. Earned on Jun 1, 2026. ${AwardText.rule(AwardId.COMEBACK, "LB")}.", tile.description)
    }

    @Test
    fun `a weekly badge done this week shows its count, latest date and done this week`() {
        val earned = listOf(
            badge(AwardId.STRONG_WEEK, 1, "a", iso("2026-01-06T10:00:00Z")),
            tier(AwardId.WORKOUTS, 1, "a", iso("2026-01-06T10:00:00Z")),
            badge(AwardId.STRONG_WEEK, 2, "b", iso("2026-01-14T10:00:00Z")),
            badge(AwardId.STRONG_WEEK, 3, "c", iso("2026-01-21T23:30:00-05:00"))
        )
        // No Strong week entry: it is done this week. Another badge's entry doesn't count.
        val progress = listOf(AwardProgress(AwardId.FULL_BODY_WEEK, 2.0, AwardCatalog.FULL_BODY_GROUPS.size.toDouble()))
        val tiles = AwardsCollectionModel.badges(earned, progress, "LB", ny)
        val tile = tiles.single { it.id == AwardId.STRONG_WEEK }
        assertEquals("×3 · Jan 21, 2026", tile.earned)
        assertEquals(BadgeStatus.DoneThisWeek, tile.status)
        assertEquals("Strong week, 10 points. Earned 3 times, latest on Jan 21, 2026. Done this week.", tile.description)
        assertEquals("Done this week ✓", AwardsCollectionModel.DONE_THIS_WEEK)
        // Other badges stay unearned.
        assertTrue(tiles.filter { it.id != AwardId.STRONG_WEEK }.all { it.earned == null })
    }

    @Test
    fun `a weekly badge earned before but open this week shows this week's bar`() {
        val earned = listOf(badge(AwardId.FULL_BODY_WEEK, 1, "a", iso("2026-01-06T10:00:00Z")))
        val groups = AwardCatalog.FULL_BODY_GROUPS.size
        val progress = listOf(AwardProgress(AwardId.FULL_BODY_WEEK, 3.0, groups.toDouble()))
        val tile = AwardsCollectionModel.badges(earned, progress, "LB", ny).single { it.id == AwardId.FULL_BODY_WEEK }
        assertEquals("Jan 6, 2026", tile.earned)
        val bar = (tile.status as BadgeStatus.Progress).bar
        assertEquals("3 / $groups this week", bar.text)
        assertEquals("3 of $groups this week", bar.spoken)
        assertEquals(3f / groups, bar.fraction, 1e-6f)
        assertEquals("Full-body week, 15 points. Earned on Jan 6, 2026. 3 of $groups this week.", tile.description)
    }

    @Test
    fun `the engine's weekly progress reaches the tile`() {
        // One workout this week (Monday weeks): Strong week 1 / 2.
        val now = iso("2026-04-02T12:00:00-04:00")
        val tiles = badges(state(listOf(workout("w1", iso("2026-03-31T18:00:00-04:00"))), now))
        assertEquals("1 / 2 this week", (tiles.single { it.id == AwardId.STRONG_WEEK }.status as BadgeStatus.Progress).bar.text)
    }

    @Test
    fun `an open one-time badge shows its bar, and once earned only its date`() {
        val open = AwardsCollectionModel.badges(emptyList(), listOf(AwardProgress(AwardId.WORK_IN, 7.0, 10.0)), "LB", ny)
            .single { it.id == AwardId.WORK_IN }
        val bar = (open.status as BadgeStatus.Progress).bar
        assertEquals("7 / 10", bar.text)
        assertEquals(0.7f, bar.fraction, 1e-6f)
        val earned = AwardsCollectionModel.badges(listOf(badge(AwardId.MODE_EXPLORER, 1, "m", iso("2026-03-09T19:00:00-04:00"))), emptyList(), "LB", ny)
            .single { it.id == AwardId.MODE_EXPLORER }
        assertEquals("Mar 9, 2026", earned.earned)
        assertEquals(BadgeStatus.None, earned.status)
        assertEquals("Mode explorer, 50 points. Earned on Mar 9, 2026.", earned.description)
    }

    @Test
    fun `a badge whose progress can't be drawn, or a one-time badge with neither progress nor an earning, shows its rule`() {
        val rule = BadgeStatus.Rule(AwardText.rule(AwardId.WORK_IN, "LB"))
        assertEquals(rule, AwardsCollectionModel.badgeStatus(AwardId.WORK_IN, null, earned = false, unit = "LB"))
        assertEquals(rule, AwardsCollectionModel.badgeStatus(AwardId.WORK_IN, AwardProgress(AwardId.WORK_IN, Double.NaN, 10.0), earned = false, unit = "LB"))
        assertEquals(
            BadgeStatus.Rule(AwardText.rule(AwardId.STRONG_WEEK, "LB")),
            AwardsCollectionModel.badgeStatus(AwardId.STRONG_WEEK, AwardProgress(AwardId.STRONG_WEEK, 1.0, 0.0), earned = true, unit = "LB")
        )
    }

    @Test
    fun `a ladder has no badge status`() {
        assertThrows(IllegalArgumentException::class.java) { AwardsCollectionModel.badgeStatus(AwardId.REPS, null, earned = false, unit = "LB") }
    }

    @Test
    fun `points read as words, grouped and singular for one`() {
        assertEquals("1 point", AwardsCollectionModel.pointsSpoken(1))
        assertEquals("250 points", AwardsCollectionModel.pointsSpoken(250))
        assertEquals("1,250 points", AwardsCollectionModel.pointsSpoken(1_250))
        assertEquals("1 time", AwardsCollectionModel.timesSpoken(1))
        assertEquals("1,000 times", AwardsCollectionModel.timesSpoken(1_000))
        assertEquals("Complete", AwardsCollectionModel.spokenDone(AwardsCollectionModel.COMPLETE))
        assertEquals("Done this week", AwardsCollectionModel.spokenDone(AwardsCollectionModel.DONE_THIS_WEEK))
    }

    @Test
    fun `dates and numbers use the given zone and ASCII digits whatever the default locale`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("Dec 31, 2025", date(iso("2026-01-01T03:00:00Z"), ny))
            assertEquals("Jan 1, 2026", date(iso("2026-01-01T03:00:00Z"), TimeZone.getTimeZone("UTC")))
            assertEquals("1,250 points", AwardsCollectionModel.pointsSpoken(1_250))
        } finally {
            Locale.setDefault(saved)
        }
    }

    private companion object {
        const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
    }
}
