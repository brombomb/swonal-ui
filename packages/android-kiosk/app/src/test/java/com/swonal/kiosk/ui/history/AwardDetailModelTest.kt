package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardEngine
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardInputs
import com.swonal.kiosk.achievements.AwardProgress
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.AwardWorkout
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.ui.history.AwardDetailModel.LineState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class AwardDetailModelTest {

    private val ny: TimeZone = TimeZone.getTimeZone("America/New_York")

    /** Epoch ms of an ISO time with its offset. */
    private fun iso(value: String): Long = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(value)!!.time

    private fun ladder(id: AwardId) = AwardCatalog.LADDERS.single { it.id == id }

    private fun tier(id: AwardId, number: Int, sessionId: String, startMs: Long): EarnedAward {
        val l = ladder(id)
        return EarnedAward(id, number, l.thresholdOf(number)!!, l.pointsOf(number)!!, sessionId, startMs, weekKey = null)
    }

    private fun badge(id: AwardId, instance: Int, sessionId: String, startMs: Long, weekKey: Long? = null) =
        EarnedAward(id, instance, null, AwardCatalog.badgePoints(id), sessionId, startMs, weekKey)

    /** [id]'s panel, built as the tab builds it: through its arguments. */
    private fun panel(id: AwardId, earned: List<EarnedAward>, progress: List<AwardProgress>, unit: String = "LB") =
        checkNotNull(AwardDetailModel.panel(AwardDetailModel.args(id, earned, progress, unit, ny.id)))

    private fun label(id: AwardId, number: Int, unit: String = "LB") = AwardText.tierLabel(tier(id, number, "any", 0L), unit)

    // --- Ladders ---

    @Test
    fun `a ladder lists every tier with its threshold and points, earned with its date and workout, the next, then locked`() {
        val earned = listOf(
            tier(AwardId.WORKOUTS, 1, "s1", iso("2026-01-05T18:00:00-05:00")),
            tier(AwardId.WORKOUTS, 2, "s10", iso("2026-03-03T22:30:00-05:00"))
        )
        val p = panel(AwardId.WORKOUTS, earned, listOf(AwardProgress(AwardId.WORKOUTS, 12.0, 50.0)))
        assertEquals("Workouts", p.title)
        assertEquals("", p.pointsText)
        assertEquals(AwardText.rule(AwardId.WORKOUTS, "LB"), p.rule)
        assertEquals("12 / 50", p.progress!!.text)
        assertEquals(12f / 50f, p.progress!!.fraction, 1e-6f)
        assertNull(p.done)
        assertEquals(AwardDetailModel.TIERS, p.linesTitle)

        val l = ladder(AwardId.WORKOUTS)
        val listed = p.lines.take(l.tierCount)
        assertEquals((1..l.tierCount).map { label(AwardId.WORKOUTS, it) }, listed.map { it.label })
        assertEquals((1..l.tierCount).map { AwardText.pointsText(l.pointsOf(it)!!) }, listed.map { it.pointsText })
        assertEquals(
            listOf(LineState.EARNED, LineState.EARNED, LineState.NEXT, LineState.LOCKED, LineState.LOCKED, LineState.LOCKED),
            listed.map { it.state }
        )
        assertEquals(listOf("Jan 5, 2026", "Mar 3, 2026", "Next", "Locked", "Locked", "Locked"), listed.map { it.status })
        assertEquals(listOf("s1", "s10", null, null, null, null), listed.map { it.sessionId })
        assertEquals("10 workouts done, 25 points, earned on Mar 3, 2026", listed[1].description)
        assertEquals("50 workouts done, 75 points, next tier", listed[2].description)
        assertEquals("100 workouts done, 100 points, locked", listed[3].description)

        // Then the endless line: locked until the listed tiers are done.
        val endless = p.lines.last()
        assertEquals(l.tierCount + 1, p.lines.size)
        assertEquals("Every ${AwardText.tierLabel(EarnedAward(AwardId.WORKOUTS, 7, l.endlessStep, 0, "", 0L, null), "LB")} after", endless.label)
        assertEquals("Every 100 workouts after", endless.label)
        assertEquals(AwardText.pointsText(l.repeatPoints!!), endless.pointsText)
        assertEquals("+100 pts", endless.pointsText)
        assertEquals(LineState.LOCKED, endless.state)
        assertEquals("Every 100 workouts after, 100 points each, locked", endless.description)
        assertEquals("Workouts. ${AwardText.rule(AwardId.WORKOUTS, "LB")}. 12 of 50.", p.summary)
    }

    @Test
    fun `the endless line shows its repeats and latest date and opens the latest repeat's workout`() {
        val l = ladder(AwardId.TOTAL_WEIGHT)
        val listed = (1..l.tierCount).map { tier(AwardId.TOTAL_WEIGHT, it, "s$it", iso("2026-01-0${it}T12:00:00Z")) }
        val repeats = (1..2).map { k -> tier(AwardId.TOTAL_WEIGHT, l.tierCount + k, "r$k", iso("2026-02-1${k}T20:00:00-05:00")) }
        val p = panel(AwardId.TOTAL_WEIGHT, listed + repeats, listOf(AwardProgress(AwardId.TOTAL_WEIGHT, 7_250_000.0, 8_000_000.0)))
        assertTrue(p.lines.take(l.tierCount).all { it.state == LineState.EARNED })
        val endless = p.lines.last()
        assertEquals("Every 1,000,000 lb after", endless.label)
        assertEquals("+100 pts", endless.pointsText)
        assertEquals(LineState.EARNED, endless.state)
        assertEquals("×2 · Feb 12, 2026", endless.status)
        assertEquals("r2", endless.sessionId)
        assertEquals("Every 1,000,000 lb after, 100 points each, earned 2 times, latest on Feb 12, 2026", endless.description)
        assertEquals("7,250,000 / 8,000,000 lb", p.progress!!.text)
    }

    @Test
    fun `the endless line is next once every listed tier is earned`() {
        val l = ladder(AwardId.REPS)
        val listed = (1..l.tierCount).map { tier(AwardId.REPS, it, "s$it", iso("2026-01-0${it}T12:00:00Z")) }
        val p = panel(AwardId.REPS, listed, listOf(AwardProgress(AwardId.REPS, 120_000.0, 150_000.0)))
        val endless = p.lines.last()
        assertEquals(LineState.NEXT, endless.state)
        assertEquals(AwardDetailModel.NEXT, endless.status)
        assertNull(endless.sessionId)
        assertTrue(p.lines.take(l.tierCount).all { it.state == LineState.EARNED })
        assertEquals("Every 50,000 reps after, 250 points each, next tier", endless.description)
    }

    @Test
    fun `PRs set repeats every 150 PRs for 250 points`() {
        val l = ladder(AwardId.PRS_SET)
        val listed = (1..l.tierCount).map { tier(AwardId.PRS_SET, it, "s$it", iso("2026-01-0${it}T12:00:00Z")) }
        val p = panel(AwardId.PRS_SET, listed, listOf(AwardProgress(AwardId.PRS_SET, 380.0, 400.0)))
        val endless = p.lines.last()
        assertEquals("Every 150 PRs after", endless.label)
        assertEquals("+250 pts", endless.pointsText)
        assertEquals(LineState.NEXT, endless.state)
        assertEquals("Every 150 PRs after, 250 points each, next tier", endless.description)
    }

    @Test
    fun `a ladder whose progress can't be drawn shows no progress and isn't complete, and its next tier still shows`() {
        val p = panel(AwardId.REPS, emptyList(), listOf(AwardProgress(AwardId.REPS, Double.NaN, 1_000.0)))
        assertNull(p.progress)
        assertNull(p.done)
        assertEquals(listOf(LineState.NEXT, LineState.LOCKED, LineState.LOCKED, LineState.LOCKED, LineState.LOCKED), p.lines.map { it.state })
        assertEquals("Reps. ${AwardText.rule(AwardId.REPS, "LB")}.", p.summary)
    }

    @Test
    fun `a ladder's arguments keep its listed tiers and only its latest endless repeat`() {
        val l = ladder(AwardId.WORKOUTS)
        val listed = (1..l.tierCount).map { tier(AwardId.WORKOUTS, it, "s$it", iso("2026-01-0${it}T12:00:00Z")) }
        val repeats = (1..4).map { k -> tier(AwardId.WORKOUTS, l.tierCount + k, "r$k", iso("2026-02-1${k}T12:00:00-05:00")) }
        val args = AwardDetailModel.args(AwardId.WORKOUTS, listed + repeats, emptyList(), "LB", ny.id)
        assertEquals((1..l.tierCount).toList() + (l.tierCount + 4), args.tiers)
        assertEquals((1..l.tierCount).map { "s$it" } + "r4", args.sessionIds)
        val endless = checkNotNull(AwardDetailModel.panel(args)).lines.last()
        assertEquals("×4 · Feb 14, 2026", endless.status)
        assertEquals("r4", endless.sessionId)
        // A badge keeps every earning: each is a line.
        val weeks = (1..3).map { badge(AwardId.STRONG_WEEK, it, "w$it", iso("2026-03-0${it + 1}T12:00:00-05:00")) }
        assertEquals(listOf(1, 2, 3), AwardDetailModel.args(AwardId.STRONG_WEEK, weeks, emptyList(), "LB", ny.id).tiers)
    }

    @Test
    fun `a finished ladder is complete, with no progress and no endless line`() {
        val l = ladder(AwardId.HEAVY_HITTER)
        val all = (1..l.tierCount).map { tier(AwardId.HEAVY_HITTER, it, "h$it", iso("2026-05-0${it}T10:00:00-04:00")) }
        val p = panel(AwardId.HEAVY_HITTER, all, emptyList())
        assertNull(p.progress)
        assertEquals(AwardsCollectionModel.COMPLETE, p.done)
        assertEquals(l.tierCount, p.lines.size)
        assertEquals(listOf("h1", "h2", "h3"), p.lines.map { it.sessionId })
        assertEquals("Heavy hitter. ${AwardText.rule(AwardId.HEAVY_HITTER, "LB")}. Complete.", p.summary)
    }

    @Test
    fun `a ladder's labels and progress are in the lifter's unit`() {
        val p = panel(AwardId.HEAVY_HITTER, emptyList(), listOf(AwardProgress(AwardId.HEAVY_HITTER, 80.0, 100.0)), unit = "KG")
        assertEquals((1..3).map { label(AwardId.HEAVY_HITTER, it, "KG") }, p.lines.map { it.label })
        assertTrue(p.lines.all { it.label.endsWith(" kg") })
        assertEquals(AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, 80.0, 100.0), "KG"), p.progress!!.text)
        assertEquals(listOf(LineState.NEXT, LineState.LOCKED, LineState.LOCKED), p.lines.map { it.state })
    }

    @Test
    fun `the engine's ladder reaches the panel`() {
        val first = iso("2026-01-05T18:00:00-05:00")
        val workouts = (0 until 12).map { i ->
            AwardWorkout("w$i", first + i * WEEK_MS, 2, 20, 800.0, 0, 40.0, setOf("e1"), setOf("Back"), emptySet(), null)
        }
        val state = AwardEngine.compute(AwardInputs(workouts, Calendar.MONDAY, ny, iso("2026-04-01T12:00:00-04:00")))
        val p = panel(AwardId.WEEKLY_STREAK, state.earned, state.progress)
        assertEquals(listOf("w3", "w11", null, null), p.lines.take(4).map { it.sessionId })
        assertEquals(listOf(LineState.EARNED, LineState.EARNED, LineState.NEXT, LineState.LOCKED), p.lines.take(4).map { it.state })
        assertEquals("Every 26 weeks after", p.lines.last().label)
    }

    // --- Badges ---

    @Test
    fun `a badge lists its points, rule, this week's status and every earning newest first`() {
        val earned = listOf(
            badge(AwardId.STRONG_WEEK, 1, "a", iso("2026-01-06T10:00:00Z")),
            tier(AwardId.WORKOUTS, 1, "a", iso("2026-01-06T10:00:00Z")),
            badge(AwardId.STRONG_WEEK, 2, "b", iso("2026-01-14T10:00:00Z")),
            badge(AwardId.STRONG_WEEK, 3, "c", iso("2026-01-21T23:30:00-05:00"))
        )
        val p = panel(AwardId.STRONG_WEEK, earned, emptyList())
        assertEquals("Strong week", p.title)
        assertEquals("+10 pts", p.pointsText)
        assertEquals(AwardText.rule(AwardId.STRONG_WEEK, "LB"), p.rule)
        assertNull(p.progress)
        assertEquals(AwardsCollectionModel.DONE_THIS_WEEK, p.done)
        assertEquals(AwardDetailModel.EARNED, p.linesTitle)
        assertEquals(listOf("Jan 21, 2026", "Jan 14, 2026", "Jan 6, 2026"), p.lines.map { it.label })
        assertEquals(listOf("c", "b", "a"), p.lines.map { it.sessionId })
        assertEquals(listOf("×3", "×2", ""), p.lines.map { it.status })
        assertTrue(p.lines.all { it.state == LineState.EARNED && it.pointsText == "+10 pts" })
        // Spoken without the "×" symbol.
        assertEquals("Strong week, earning 3 of 3, on Jan 21, 2026", p.lines[0].description)
        assertEquals("Strong week, earning 1 of 3, on Jan 6, 2026", p.lines[2].description)
        assertEquals("Strong week, 10 points. ${AwardText.rule(AwardId.STRONG_WEEK, "LB")}. Done this week.", p.summary)
    }

    @Test
    fun `a badge not earned yet shows its progress and one line saying so`() {
        val p = panel(AwardId.WORK_IN, emptyList(), listOf(AwardProgress(AwardId.WORK_IN, 3.0, 10.0)))
        assertEquals("+50 pts", p.pointsText)
        assertEquals("3 / 10", p.progress!!.text)
        assertNull(p.done)
        assertEquals(1, p.lines.size)
        assertEquals(AwardDetailModel.NOT_EARNED, p.lines[0].label)
        assertEquals(LineState.LOCKED, p.lines[0].state)
        assertNull(p.lines[0].sessionId)
        assertEquals("Work-in, 50 points. ${AwardText.rule(AwardId.WORK_IN, "LB")}. 3 of 10.", p.summary)
    }

    @Test
    fun `a weekly badge open this week shows this week's bar`() {
        val earned = listOf(badge(AwardId.FULL_BODY_WEEK, 1, "f", iso("2026-02-04T19:00:00-05:00")))
        val groups = AwardCatalog.FULL_BODY_GROUPS.size
        val p = panel(AwardId.FULL_BODY_WEEK, earned, listOf(AwardProgress(AwardId.FULL_BODY_WEEK, 2.0, groups.toDouble())))
        assertEquals("2 / $groups this week", p.progress!!.text)
        assertNull(p.done)
        assertEquals(listOf("f"), p.lines.map { it.sessionId })
    }

    @Test
    fun `a one-workout feat shows its rule and no progress`() {
        val p = panel(AwardId.BIG_DAY, listOf(badge(AwardId.BIG_DAY, 1, "d", iso("2026-03-14T08:00:00-04:00"))), emptyList(), unit = "KG")
        assertEquals(AwardText.rule(AwardId.BIG_DAY, "KG"), p.rule)
        assertNull(p.progress)
        assertNull(p.done)
        assertEquals(listOf("Mar 14, 2026"), p.lines.map { it.label })
    }

    /** [count] Big days, one a day from Jan 1, 2020 (Big day can be earned in every workout). */
    private fun bigDays(count: Int): List<EarnedAward> {
        val start = iso("2020-01-01T12:00:00Z")
        return (1..count).map { badge(AwardId.BIG_DAY, it, "s$it", start + (it - 1) * DAY_MS) }
    }

    @Test
    fun `a badge earned up to the cap lists every earning and no earlier line`() {
        val max = AwardDetailModel.MAX_LISTED_EARNINGS
        assertEquals(100, max)
        for (count in listOf(max - 1, max)) {
            val args = AwardDetailModel.args(AwardId.BIG_DAY, bigDays(count), emptyList(), "LB", ny.id)
            assertEquals(count, args.tiers.size)
            assertEquals(0, args.earlier)
            val p = checkNotNull(AwardDetailModel.panel(args))
            assertEquals(count, p.lines.size)
            assertTrue(p.lines.all { it.state == LineState.EARNED && it.sessionId != null })
            assertEquals("×$count", p.lines.first().status)
            assertEquals("", p.lines.last().status, "the first earning")
        }
    }

    @Test
    fun `a badge earned past the cap lists the newest 100, then one line counting the rest, and its count stays exact`() {
        val p = panel(AwardId.BIG_DAY, bigDays(101), emptyList())
        assertEquals(101, p.lines.size)
        val listed = p.lines.dropLast(1)
        assertEquals((101 downTo 2).map { "s$it" }, listed.map { it.sessionId }, "newest first, the oldest one left out")
        assertEquals("×101", listed.first().status)
        assertEquals("×2", listed.last().status)
        assertTrue(listed.first().description.startsWith("Big day, earning 101 of 101, on "))
        assertTrue(listed.last().description.startsWith("Big day, earning 2 of 101, on "))
        val earlier = p.lines.last()
        assertEquals("and 1 earlier", earlier.label)
        assertEquals(LineState.EARLIER, earlier.state)
        assertNull(earlier.sessionId, "it opens no workout")
        assertEquals("", earlier.pointsText)
        assertEquals("", earlier.status)
        assertEquals("Big day, and 1 earlier earning", earlier.description)
    }

    @Test
    fun `a long history keeps the arguments to the cap and counts the rest exactly`() {
        val earned = bigDays(1_234)
        val args = AwardDetailModel.args(AwardId.BIG_DAY, earned, emptyList(), "LB", ny.id)
        assertEquals(AwardDetailModel.MAX_LISTED_EARNINGS, args.tiers.size)
        assertEquals(AwardDetailModel.MAX_LISTED_EARNINGS, args.sessionIds.size)
        assertEquals(AwardDetailModel.MAX_LISTED_EARNINGS, args.startsMs.size)
        assertEquals(1_134, args.earlier)
        assertEquals((1_135..1_234).toList(), args.tiers, "the newest, oldest first, with their real numbers")
        val p = checkNotNull(AwardDetailModel.panel(args))
        assertEquals("×1234", p.lines.first().status)
        assertTrue(p.lines.first().description.startsWith("Big day, earning 1234 of 1234, on "))
        assertEquals("and 1,134 earlier", p.lines.last().label)
        assertEquals("Big day, and 1,134 earlier earnings", p.lines.last().description)
        // The tab's tile still counts every earning.
        val tile = AwardsCollectionModel.badges(earned, emptyList(), "LB", ny).single { it.id == AwardId.BIG_DAY }
        assertTrue(tile.earned!!.startsWith("×1234 · "), tile.earned)
    }

    @Test
    fun `the earlier count is grouped with ASCII digits whatever the device locale`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("and 12,345 earlier", AwardDetailModel.earlierText(12_345))
        } finally {
            Locale.setDefault(saved)
        }
    }

    // --- Arguments ---

    @Test
    fun `the arguments hold only the award's own earnings and progress, and rebuild its earnings from the catalog`() {
        val earned = listOf(
            tier(AwardId.PRS_SET, 1, "p1", iso("2026-01-10T09:00:00-05:00")),
            badge(AwardId.PR_HAUL, 1, "p1", iso("2026-01-10T09:00:00-05:00")),
            badge(AwardId.STRONG_WEEK, 1, "x", iso("2026-01-12T09:00:00-05:00"), weekKey = 20_465L)
        )
        val progress = listOf(AwardProgress(AwardId.PRS_SET, 14.0, 50.0), AwardProgress(AwardId.WORK_IN, 1.0, 10.0))
        val args = AwardDetailModel.args(AwardId.PRS_SET, earned, progress, "LB", ny.id)
        assertEquals(AwardDetailModel.Args("PRS_SET", "LB", ny.id, listOf(1), listOf("p1"), listOf(iso("2026-01-10T09:00:00-05:00")), 0, 14.0, 50.0), args)
        val badgeArgs = AwardDetailModel.args(AwardId.STRONG_WEEK, earned, progress, "KG", "UTC")
        assertEquals(listOf("x"), badgeArgs.sessionIds)
        assertNull(badgeArgs.progressCurrent)
        assertNull(badgeArgs.progressTarget)
        // Rebuilt from the catalog, the earnings are the engine's own (weekKey isn't shown, so it isn't kept).
        val p = checkNotNull(AwardDetailModel.panel(args))
        assertEquals(listOf("p1", null, null, null), p.lines.take(4).map { it.sessionId })
        assertEquals("Jan 10, 2026", p.lines[0].status)
    }

    @Test
    fun `dates use the arguments' time zone`() {
        val start = iso("2026-03-03T22:30:00-05:00")
        val earned = listOf(badge(AwardId.COMEBACK, 1, "c", start))
        val utc = checkNotNull(AwardDetailModel.panel(AwardDetailModel.args(AwardId.COMEBACK, earned, emptyList(), "LB", "UTC")))
        assertEquals("Mar 4, 2026", utc.lines[0].label)
        assertEquals("Mar 3, 2026", panel(AwardId.COMEBACK, earned, emptyList()).lines[0].label)
    }

    @Test
    fun `arguments that don't describe an award give no panel`() {
        val good = AwardDetailModel.Args("WORKOUTS", "LB", ny.id, listOf(1, 2), listOf("a", "b"), listOf(1L, 2L), 0, 12.0, 50.0)
        assertNotNull(AwardDetailModel.panel(good))
        assertNull(AwardDetailModel.panel(good.copy(id = "NOT_AN_AWARD")))
        assertNull(AwardDetailModel.panel(good.copy(sessionIds = listOf("a"))))
        assertNull(AwardDetailModel.panel(good.copy(startsMs = listOf(1L))))
        assertNull(AwardDetailModel.panel(good.copy(progressTarget = null)))
        assertNull(AwardDetailModel.panel(good.copy(progressCurrent = null)))
        assertNull(AwardDetailModel.panel(good.copy(tiers = listOf(0, 1))))
        // Heavy hitter has 3 tiers and no endless repeats; a badge's instance starts at 1.
        assertNull(AwardDetailModel.panel(good.copy(id = "HEAVY_HITTER", tiers = listOf(1, 4))))
        assertNull(AwardDetailModel.panel(good.copy(id = "PR_HAUL", tiers = listOf(0, 1), progressCurrent = null, progressTarget = null)))
        // An "earlier" count only follows a badge's full list of MAX_LISTED_EARNINGS; a badge never lists more.
        val fullLadder = good.copy(tiers = List(AwardDetailModel.MAX_LISTED_EARNINGS) { 1 },
            sessionIds = List(AwardDetailModel.MAX_LISTED_EARNINGS) { "a" }, startsMs = List(AwardDetailModel.MAX_LISTED_EARNINGS) { 1L })
        assertNotNull(AwardDetailModel.panel(fullLadder))
        assertNull(AwardDetailModel.panel(fullLadder.copy(earlier = 1)), "a ladder has no earlier line, even with the cap's count listed")
        val full = AwardDetailModel.args(AwardId.BIG_DAY, bigDays(AwardDetailModel.MAX_LISTED_EARNINGS + 1), emptyList(), "LB", ny.id)
        assertNotNull(AwardDetailModel.panel(full))
        assertNull(AwardDetailModel.panel(full.copy(earlier = -1)))
        assertNull(AwardDetailModel.panel(full.copy(tiers = full.tiers.drop(1), sessionIds = full.sessionIds.drop(1), startsMs = full.startsMs.drop(1))),
            "fewer than the cap listed, so nothing is earlier")
        assertNull(AwardDetailModel.panel(full.copy(tiers = listOf(1) + full.tiers, sessionIds = listOf("x") + full.sessionIds, startsMs = listOf(0L) + full.startsMs, earlier = 0)),
            "more than the cap listed")
        // No progress at all is a finished ladder, not bad arguments.
        assertEquals(AwardsCollectionModel.COMPLETE, AwardDetailModel.panel(good.copy(progressCurrent = null, progressTarget = null))?.done)
    }

    private companion object {
        const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
