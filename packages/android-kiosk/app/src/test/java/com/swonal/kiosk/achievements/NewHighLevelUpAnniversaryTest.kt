package com.swonal.kiosk.achievements

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** The New high, Level up and Anniversary badges ([AwardEngine]) and the top sets Level up reads ([awardWorkoutOf]). */
class NewHighLevelUpAnniversaryTest {

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private val ny: TimeZone = TimeZone.getTimeZone("America/New_York")
    private val sun = Calendar.SUNDAY

    private fun ms(y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0, tz: TimeZone = utc): Long =
        Calendar.getInstance(tz, Locale.US).apply {
            clear()
            set(y, m - 1, d, h, min)
        }.timeInMillis

    private val farFuture = ms(2035, 1, 1)
    private val dayMs = 24L * 60 * 60 * 1000

    /** Noon UTC [n] days after Sunday 2026-01-04. */
    private fun day(n: Int): Long = ms(2026, 1, 4) + n * dayMs

    private fun wo(
        id: String,
        start: Long,
        volume: Double = 100.0,
        tops: Map<String, AwardTopSet> = emptyMap(),
        prs: Int = 0
    ) = AwardWorkout(id, start, 1, 10, volume, prs, null, tops.keys.ifEmpty { setOf("bench") }, setOf("Chest"), emptySet(), null, tops)

    private fun lifted(weightLb: Double, reps: Int) = AwardTopSet(weightLb, reps, bodyweight = false)

    private fun bodyweight(reps: Int) = AwardTopSet(null, reps, bodyweight = true)

    /** The same top set on exercises a, b and c. */
    private fun abc(top: AwardTopSet) = mapOf("a" to top, "b" to top, "c" to top)

    private fun compute(ws: List<AwardWorkout>, tz: TimeZone = utc, now: Long = farFuture) =
        AwardEngine.compute(AwardInputs(ws, sun, tz, now))

    private fun AwardState.of(id: AwardId): List<EarnedAward> = earned.filter { it.id == id }

    /** The workouts that earned [id], in order. */
    private fun AwardState.sessionsOf(id: AwardId): List<String> = of(id).map { it.sessionId }

    private val newIds = setOf(AwardId.NEW_HIGH, AwardId.LEVEL_UP, AwardId.ANNIVERSARY)

    private fun row(
        id: String,
        exercise: String,
        weight: Double,
        reps: Int,
        bodyweight: Boolean = false,
        mode: String? = "standard"
    ) = AwardSetRow(id, exercise, weight, reps, if (weight.isFinite()) weight * reps else 0.0, mode, "Chest", bodyweight, isPr = false)

    /** Awards earned by the set at [index] of workout [sessionId] (the fold with it minus the fold without it). */
    private fun earnedBySet(
        prior: List<AwardWorkout>,
        sessionId: String,
        start: Long,
        rows: List<AwardSetRow>,
        index: Int,
        tz: TimeZone = utc,
        now: Long = farFuture
    ): List<AwardId> {
        val before = compute(prior + listOfNotNull(awardWorkoutOf(sessionId, start, rows.subList(0, index), null)), tz, now)
        val after = compute(prior + listOfNotNull(awardWorkoutOf(sessionId, start, rows.subList(0, index + 1), null)), tz, now)
        val known = before.earned.map(AwardEngine::key).toSet()
        return after.earned.filter { it.sessionId == sessionId && AwardEngine.key(it) !in known }.map { it.id }
    }

    // ---- Catalog ------------------------------------------------------------------------------

    @Test
    fun `catalog holds the agreed numbers for the three badges`() {
        assertEquals(15, AwardCatalog.badgePoints(AwardId.NEW_HIGH))
        assertEquals(10, AwardCatalog.badgePoints(AwardId.LEVEL_UP))
        assertEquals(100, AwardCatalog.badgePoints(AwardId.ANNIVERSARY))
        assertEquals(5, AwardCatalog.NEW_HIGH_MIN_PRIOR)
        assertEquals(3, AwardCatalog.LEVEL_UP_EXERCISES)
        assertEquals(listOf(AwardId.MODE_EXPLORER, AwardId.NEW_HIGH, AwardId.LEVEL_UP, AwardId.ANNIVERSARY), AwardId.entries.takeLast(4))
    }

    // ---- New high -----------------------------------------------------------------------------

    @Test
    fun `new high counts only from the 6th workout`() {
        // Every workout is a record, but the first five set the bar.
        val ws = (1..7).map { wo("w$it", day(it), volume = 100.0 * it) }
        val s = compute(ws)
        assertEquals(listOf("w6", "w7"), s.sessionsOf(AwardId.NEW_HIGH))
        assertEquals(listOf(1, 2), s.of(AwardId.NEW_HIGH).map { it.tier })
        assertEquals(listOf(15, 15), s.of(AwardId.NEW_HIGH).map { it.points })
        // A 6th workout below the best of the first five earns nothing.
        assertEquals(emptyList<String>(), compute((1..5).map { wo("w$it", day(it), volume = 100.0 * it) } + wo("w6", day(6), 499.0)).sessionsOf(AwardId.NEW_HIGH))
    }

    @Test
    fun `a tie or a beat within float noise is not a new high`() {
        val five = (1..5).map { wo("w$it", day(it), volume = 1_000.0) }
        val ws = five + listOf(
            wo("tie", day(6), 1_000.0),
            wo("noise", day(7), 1_000.0 + 1e-7),
            wo("beat", day(8), 1_000.5),
            wo("tieNew", day(9), 1_000.5),
            wo("lower", day(10), 900.0),
            wo("again", day(11), 1_001.0)
        )
        assertEquals(listOf("beat", "again"), compute(ws).sessionsOf(AwardId.NEW_HIGH))
    }

    @Test
    fun `a non-finite volume counts as an empty workout`() {
        // Four real workouts and a corrupt one make five earlier workouts; the bar stays at 100.
        val five = (1..4).map { wo("w$it", day(it), volume = 100.0) } + wo("nan", day(5), Double.NaN)
        assertEquals(listOf("w6"), compute(five + wo("w6", day(6), 150.0)).sessionsOf(AwardId.NEW_HIGH))
        // An infinite volume is no new high, and doesn't raise the bar.
        val inf = (1..5).map { wo("w$it", day(it), volume = 100.0) } + wo("inf", day(6), Double.POSITIVE_INFINITY) + wo("w7", day(7), 150.0)
        assertEquals(listOf("w7"), compute(inf).sessionsOf(AwardId.NEW_HIGH))
    }

    @Test
    fun `new high counts future-dated workouts`() {
        val ws = (1..6).map { wo("w$it", day(it), volume = 100.0 * it) }
        assertEquals(listOf("w6"), compute(ws, now = day(2)).sessionsOf(AwardId.NEW_HIGH))
    }

    // ---- Level up -----------------------------------------------------------------------------

    @Test
    fun `level up needs three beaten exercises that each have a last time`() {
        val ws = listOf(
            wo("w1", day(1), tops = mapOf("a" to lifted(100.0, 5), "b" to lifted(100.0, 5))),
            // Two beaten, and c is new: nothing.
            wo("w2", day(2), tops = abc(lifted(110.0, 5))),
            // All three beaten.
            wo("w3", day(3), tops = abc(lifted(120.0, 5))),
            // Six beaten is still one Level up.
            wo("w4", day(4), tops = abc(lifted(130.0, 5)) + mapOf("d" to lifted(1.0, 1)))
        )
        val s = compute(ws)
        assertEquals(listOf("w3", "w4"), s.sessionsOf(AwardId.LEVEL_UP))
        assertEquals(listOf(1, 2), s.of(AwardId.LEVEL_UP).map { it.tier })
        assertEquals(listOf(10, 10), s.of(AwardId.LEVEL_UP).map { it.points })
    }

    @Test
    fun `more reps at the same weight beats last time, more reps at a lighter weight doesn't`() {
        val first = wo("w1", day(1), tops = abc(lifted(100.0, 5)))
        fun levelUp(top: AwardTopSet) = compute(listOf(first, wo("w2", day(2), tops = abc(top)))).sessionsOf(AwardId.LEVEL_UP)
        assertEquals(listOf("w2"), levelUp(lifted(100.0, 6)))
        assertEquals(listOf("w2"), levelUp(lifted(100.0 + 1e-7, 6)))
        assertEquals(listOf("w2"), levelUp(lifted(100.5, 1)))
        assertEquals(emptyList<String>(), levelUp(lifted(100.0, 5)))
        assertEquals(emptyList<String>(), levelUp(lifted(100.0 + 1e-7, 5)))
        assertEquals(emptyList<String>(), levelUp(lifted(95.0, 20)))
        assertEquals(emptyList<String>(), levelUp(lifted(100.0, 4)))
    }

    @Test
    fun `a bodyweight exercise beats last time with more reps`() {
        val first = wo("w1", day(1), tops = mapOf("a" to lifted(100.0, 5), "b" to lifted(100.0, 5), "pull" to bodyweight(8)))
        fun levelUp(pull: AwardTopSet) =
            compute(listOf(first, wo("w2", day(2), tops = mapOf("a" to lifted(105.0, 5), "b" to lifted(105.0, 5), "pull" to pull))))
                .sessionsOf(AwardId.LEVEL_UP)
        assertEquals(listOf("w2"), levelUp(bodyweight(9)))
        assertEquals(emptyList<String>(), levelUp(bodyweight(8)))
        assertEquals(emptyList<String>(), levelUp(bodyweight(7)))
    }

    @Test
    fun `last time is the latest earlier workout with the exercise, not the best`() {
        val ws = listOf(
            wo("w1", day(1), tops = abc(lifted(150.0, 5))),
            wo("w2", day(2), tops = abc(lifted(100.0, 5))),
            // No a, b or c: last time stays w2.
            wo("other", day(3), tops = mapOf("d" to lifted(50.0, 5))),
            wo("w3", day(4), tops = abc(lifted(110.0, 5)))
        )
        assertEquals(listOf("w3"), compute(ws).sessionsOf(AwardId.LEVEL_UP))
    }

    @Test
    fun `a corrupt top set neither beats nor is beaten, but is last time`() {
        val corrupt = AwardTopSet(null, 0, bodyweight = false)
        val ws = listOf(
            wo("w1", day(1), tops = abc(lifted(100.0, 5))),
            wo("w2", day(2), tops = abc(corrupt)),
            wo("w3", day(3), tops = abc(lifted(200.0, 5))),
            wo("w4", day(4), tops = abc(lifted(210.0, 5)))
        )
        assertEquals(listOf("w4"), compute(ws).sessionsOf(AwardId.LEVEL_UP))
    }

    @Test
    fun `level up counts future-dated workouts`() {
        val ws = listOf(wo("w1", day(1), tops = abc(lifted(100.0, 5))), wo("w2", day(9), tops = abc(lifted(105.0, 5))))
        assertEquals(listOf("w2"), compute(ws, now = day(2)).sessionsOf(AwardId.LEVEL_UP))
    }

    @Test
    fun `top sets come from sets with reps, the heaviest then the most reps at it`() {
        val w = awardWorkoutOf(
            "s1", 0L,
            listOf(
                row("1", "a", 100.0, 3),
                row("2", "a", 100.0, 8, mode = "eccentric"),
                row("3", "a", 90.0, 12),
                // Heavier, but no reps.
                row("4", "a", 150.0, 0),
                row("5", "b", 80.0, 0),
                row("6", "pull", 0.0, 9, bodyweight = true),
                row("7", "pull", 25.0, 12, bodyweight = true),
                row("8", "c", Double.NaN, 5),
                row("9", "d", Double.POSITIVE_INFINITY, 5),
                row("10", "d", 60.0, 7)
            ),
            null
        )!!
        assertEquals(
            mapOf(
                "a" to lifted(100.0, 8),
                "pull" to bodyweight(12),
                "c" to AwardTopSet(null, 0, bodyweight = false),
                "d" to lifted(60.0, 7)
            ),
            w.topSets
        )
    }

    @Test
    fun `0-rep sets are ignored and don't become last time`() {
        val rows1 = listOf(row("1", "a", 100.0, 5), row("2", "b", 100.0, 5), row("3", "c", 100.0, 5))
        val zero = listOf(row("4", "a", 200.0, 0), row("5", "b", 200.0, 0), row("6", "c", 200.0, 0))
        val rows3 = listOf(row("7", "a", 105.0, 5), row("8", "b", 105.0, 5), row("9", "c", 105.0, 5))
        val ws = listOf(
            awardWorkoutOf("w1", day(1), rows1, null)!!,
            awardWorkoutOf("w2", day(2), zero, null)!!,
            awardWorkoutOf("w3", day(3), rows3, null)!!
        )
        assertEquals(emptyMap<String, AwardTopSet>(), ws[1].topSets)
        assertEquals(listOf("w3"), compute(ws).sessionsOf(AwardId.LEVEL_UP))
    }

    @Test
    fun `the set that beats the third exercise earns level up`() {
        val prior = listOf(awardWorkoutOf("w1", day(1), listOf(row("p1", "a", 100.0, 5), row("p2", "b", 100.0, 5), row("p3", "c", 100.0, 5)), null)!!)
        val rows = listOf(
            row("1", "a", 105.0, 5), // a beaten
            row("2", "a", 50.0, 5),
            row("3", "b", 100.0, 6), // b beaten: same weight, more reps
            row("4", "c", 100.0, 5), // c tied
            row("5", "c", 102.0, 1), // c beaten: the third
            row("6", "c", 110.0, 1)
        )
        val byIndex = rows.indices.map { earnedBySet(prior, "s", day(8), rows, it) }
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), emptyList(), listOf(AwardId.LEVEL_UP), emptyList<AwardId>()), byIndex)
    }

    // ---- Anniversary --------------------------------------------------------------------------

    @Test
    fun `anniversary is earned on the date, not the day before`() {
        val first = wo("first", ms(2025, 3, 10, 9))
        assertEquals(emptyList<String>(), compute(listOf(first, wo("eve", ms(2026, 3, 9, 23, 59)))).sessionsOf(AwardId.ANNIVERSARY))
        val s = compute(listOf(first, wo("eve", ms(2026, 3, 9, 23, 59)), wo("on", ms(2026, 3, 10, 0, 1)), wo("later", ms(2026, 3, 11))))
        assertEquals(listOf("on"), s.sessionsOf(AwardId.ANNIVERSARY))
        assertEquals(100, s.of(AwardId.ANNIVERSARY).single().points)
    }

    @Test
    fun `a Feb 29 first workout has its anniversary on Feb 28 in common years`() {
        val ws = listOf(
            wo("first", ms(2024, 2, 29)),
            wo("y1eve", ms(2025, 2, 27)),
            wo("y1", ms(2025, 2, 28)),
            wo("y2", ms(2026, 3, 1)),
            wo("y3", ms(2027, 2, 28)),
            // 2028 is a leap year: the 4th anniversary is Feb 29.
            wo("y4eve", ms(2028, 2, 28)),
            wo("y4", ms(2028, 2, 29))
        )
        val s = compute(ws)
        assertEquals(listOf("y1", "y2", "y3", "y4"), s.sessionsOf(AwardId.ANNIVERSARY))
        assertEquals(listOf(1, 2, 3, 4), s.of(AwardId.ANNIVERSARY).map { it.tier })
    }

    @Test
    fun `after a gap of years the next workout earns one anniversary`() {
        val ws = listOf(
            wo("first", ms(2022, 1, 15)),
            wo("back", ms(2024, 6, 1)),
            wo("same", ms(2024, 7, 1)),
            // The 2nd anniversary was missed; the 3rd is next.
            wo("y3", ms(2025, 1, 15))
        )
        val s = compute(ws)
        assertEquals(listOf("back", "y3"), s.sessionsOf(AwardId.ANNIVERSARY))
        assertEquals(listOf(1, 2), s.of(AwardId.ANNIVERSARY).map { it.tier })
    }

    @Test
    fun `future-dated workouts don't earn anniversaries or start the count`() {
        val ws = listOf(wo("first", ms(2024, 4, 1)), wo("y1", ms(2025, 4, 15)), wo("future", ms(2026, 4, 2)))
        val now = ms(2025, 5, 1)
        assertEquals(listOf("y1"), compute(ws, now = now).sessionsOf(AwardId.ANNIVERSARY))
        assertEquals(listOf("y1", "future"), compute(ws, now = ms(2026, 4, 2, 13)).sessionsOf(AwardId.ANNIVERSARY))
        // Only future-dated workouts: no first workout yet.
        val onlyFuture = listOf(wo("f1", ms(2026, 1, 1)), wo("f2", ms(2027, 1, 2)))
        assertEquals(emptyList<String>(), compute(onlyFuture, now = ms(2025, 1, 1)).sessionsOf(AwardId.ANNIVERSARY))
    }

    @Test
    fun `anniversaries compare local dates in the lifter's time zone`() {
        // 2025-03-09 23:00 in New York is already Mar 10 in UTC.
        val first = wo("first", ms(2025, 3, 9, 23, 0, ny))
        // 2026-03-09 noon: the anniversary in New York, a day early in UTC.
        val ws = listOf(first, wo("w", ms(2026, 3, 9, 12, 0, ny)))
        assertEquals(listOf("w"), compute(ws, tz = ny).sessionsOf(AwardId.ANNIVERSARY))
        assertEquals(emptyList<String>(), compute(ws, tz = utc).sessionsOf(AwardId.ANNIVERSARY))
    }

    @Test
    fun `the first set of the anniversary workout earns it`() {
        val prior = listOf(wo("first", ms(2025, 3, 10)))
        val rows = listOf(row("1", "a", 100.0, 5), row("2", "a", 100.0, 5))
        val start = ms(2026, 3, 10)
        assertEquals(listOf(AwardId.ANNIVERSARY), earnedBySet(prior, "s", start, rows, 0).filter { it in newIds })
        assertEquals(emptyList<AwardId>(), earnedBySet(prior, "s", start, rows, 1))
    }

    // ---- All three ----------------------------------------------------------------------------

    @Test
    fun `the three badges have no progress rows`() {
        val ws = (1..8).map { wo("w$it", ms(2025, 1, 1) + it * 60 * dayMs, volume = 100.0 * it, tops = abc(lifted(100.0 + it, 5))) }
        val s = compute(ws)
        assertEquals(setOf(AwardId.NEW_HIGH, AwardId.LEVEL_UP, AwardId.ANNIVERSARY), s.earned.map { it.id }.toSet() intersect newIds)
        assertTrue(s.progress.none { it.id in newIds }, s.progress.toString())
    }

    @Test
    fun `keys stay unique with every badge earned more than once`() {
        val ws = (0 until 30).map { i ->
            wo(
                "w$i", ms(2023, 1, 1) + i * 45L * dayMs,
                volume = 100.0 * (i + 1),
                tops = abc(lifted(100.0 + i, 5)),
                prs = 3
            )
        }
        val s = compute(ws)
        for (id in newIds) assertTrue(s.of(id).size > 1, "$id earned once or never")
        val keys = s.earned.map(AwardEngine::key)
        assertEquals(keys.size, keys.toSet().size)
        assertTrue("NEW_HIGH:sw5" in keys)
        assertTrue("LEVEL_UP:sw1" in keys)
        assertTrue("ANNIVERSARY:sw9" in keys)
        // Each award earned in one workout is one key.
        for (id in newIds) assertEquals(s.of(id).size, s.of(id).map { it.sessionId }.toSet().size)
    }

    @Test
    fun `a history that earns none of the three keeps its awards and score`() {
        // Under a year, equal volumes, no repeated exercise beaten.
        val ws = listOf(
            wo("a", day(0), volume = 12_000.0, prs = 3),
            wo("b", day(2), volume = 12_000.0),
            wo("c", day(9), volume = 12_000.0),
            wo("d", day(10), volume = 12_000.0),
            wo("e", day(60), volume = 12_000.0),
            wo("f", day(61), volume = 12_000.0),
            wo("g", day(62), volume = 12_000.0)
        )
        val s = compute(ws, now = day(70))
        assertTrue(s.earned.none { it.id in newIds }, s.earned.toString())
        assertEquals(
            listOf(
                AwardId.TOTAL_WEIGHT to "a", AwardId.WORKOUTS to "a", AwardId.PR_HAUL to "a", AwardId.BIG_DAY to "a",
                AwardId.BIG_DAY to "b", AwardId.STRONG_WEEK to "b",
                AwardId.BIG_DAY to "c",
                AwardId.BIG_DAY to "d", AwardId.STRONG_WEEK to "d",
                AwardId.BIG_DAY to "e", AwardId.COMEBACK to "e",
                AwardId.BIG_DAY to "f", AwardId.STRONG_WEEK to "f",
                AwardId.BIG_DAY to "g"
            ),
            s.earned.map { it.id to it.sessionId }
        )
        assertEquals(125, s.score)
    }
}
