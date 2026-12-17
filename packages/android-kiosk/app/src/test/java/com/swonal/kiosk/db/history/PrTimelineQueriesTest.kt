package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.TimeZone

class PrTimelineQueriesTest {

    private val db = SwonalDatabase(":memory:")
    private val alex = runBlocking { db.createUser("Alex").id }
    private val taylor = runBlocking { db.createUser("Taylor").id }
    private val deadlift = runBlocking { db.createExercise("Deadlift", "Legs / Posterior").id }
    private val pushUp = runBlocking { db.createExercise("Push-Up", "Chest", accessory = "BODYWEIGHT").id }

    @AfterEach
    fun close() = db.close()

    /** Each logged set is one second after the previous one, so logging order is time order. */
    private var clockMs = 1_772_542_800_000L // 2026-03-03T13:00Z
    private var setSeq = 0

    /**
     * Inserts a set of [lifter] at an explicit time ([atMs], or the next tick) and returns its id.
     * Ids are zero-padded so their order matches logging order, like the PR log's replay tiebreak.
     */
    private fun log(
        session: String,
        lifter: String,
        exercise: String,
        weightLb: Double,
        reps: Int,
        mode: String = "standard",
        atMs: Long? = null
    ): String {
        val ts = atMs ?: (clockMs + 1000).also { clockMs = it }
        val id = "set-%04d".format(++setSeq)
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                "VALUES ('$id', '$session', '$exercise', 1, '$mode', $weightLb, $reps, ${weightLb * reps}, '${IsoTime.formatUtc(ts)}', 0, '$lifter')"
        )
        return id
    }

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    /** Rebuilds the whole PR log from the sets (the same replay the upgrade and sync pulls run), then reads the timeline. */
    private suspend fun timeline(userId: String, includeFirsts: Boolean = true, exerciseId: String? = null): List<PrTimelineEntry> {
        db.withTx { c -> PrLog.rebuildUnlocked(c) }
        return db.prTimeline(userId, includeFirsts, exerciseId)
    }

    @Test
    fun `newest first, firsts optional, filtered by exercise and lifter`() = runBlocking {
        val w1 = db.createSession(alex, null).id
        log(w1, alex, deadlift, 175.0, 5) // first
        log(w1, alex, deadlift, 185.0, 5) // +10
        log(w1, alex, pushUp, 0.0, 12) // first
        log(w1, taylor, deadlift, 95.0, 5) // Taylor's first, not Alex's
        val w2 = db.createSession(alex, null).id
        log(w2, alex, pushUp, 0.0, 15) // +3 reps
        log(w2, alex, deadlift, 185.0, 7, mode = "eccentric") // +2 reps

        val all = timeline(alex)
        assertEquals(listOf(7, 15, 12, 5, 5), all.map { it.reps }, "newest first")
        assertEquals(listOf(w2, w2), all.take(2).map { it.sessionId })

        val prs = timeline(alex, includeFirsts = false)
        assertEquals(3, prs.size)
        assertTrue(prs.none { it.isFirst })
        assertEquals("eccentric", prs.first().mode)

        val lifts = timeline(alex, includeFirsts = false, exerciseId = deadlift)
        assertEquals(listOf(185.0, 185.0), lifts.map { it.weightLb })
        assertEquals("Deadlift", lifts.first().exerciseName)
        assertFalse(lifts.first().bodyweight)

        val ups = timeline(alex, exerciseId = pushUp)
        assertTrue(ups.all { it.bodyweight })
        assertEquals(listOf(15, 12), ups.map { it.reps })

        assertEquals(1, timeline(taylor).size)
        assertTrue(timeline(taylor, includeFirsts = false).isEmpty())
    }

    @Test
    fun `events in the same millisecond list in replay order`() = runBlocking {
        val w = db.createSession(alex, null).id
        val at = clockMs + 5_000
        // Same timestamp: replay takes set-0001 then set-0002, so 100 is the first and 110 the PR.
        log(w, alex, deadlift, 100.0, 5, atMs = at)
        log(w, alex, deadlift, 110.0, 5, atMs = at)
        repeat(5) { // event ids are random, so check the order holds every time the log is rebuilt
            val events = timeline(alex)
            assertEquals(listOf(110.0, 100.0), events.map { it.weightLb })
            assertEquals(listOf(false, true), events.map { it.isFirst })
        }
    }

    @Test
    fun `deleted sets and workouts are skipped`() = runBlocking {
        val w1 = db.createSession(alex, null).id
        log(w1, alex, deadlift, 100.0, 5)
        log(w1, alex, deadlift, 110.0, 5)
        val w2 = db.createSession(alex, null).id
        log(w2, alex, deadlift, 120.0, 5)
        assertEquals(listOf(120.0, 110.0, 100.0), timeline(alex).map { it.weightLb })

        exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = '$w2'")
        assertEquals(listOf(110.0, 100.0), timeline(alex).map { it.weightLb })

        exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE session_id = '$w1' AND weight_lb = 110.0")
        assertEquals(listOf(100.0), timeline(alex).map { it.weightLb })
    }

    @Test
    fun `record text shows the gain over the previous record`() = runBlocking {
        val w = db.createSession(alex, null).id
        log(w, alex, deadlift, 175.0, 5)
        log(w, alex, deadlift, 185.0, 5)
        log(w, alex, deadlift, 185.0, 8)
        log(w, alex, pushUp, 0.0, 12)
        log(w, alex, pushUp, 0.0, 15)
        // Bodyweight compares reps only (#135): heavier for fewer reps is no PR, more reps at a lower weight is.
        log(w, alex, pushUp, 20.0, 5)
        log(w, alex, pushUp, 20.0, 16)
        log(w, alex, pushUp, 0.0, 18)
        val texts = timeline(alex).map { PrTimelineRules.recordText(it, "LB") }
        assertEquals(
            listOf(
                "18 reps (+2)", "20 lb × 16 (+1 rep)", "15 reps (+3)", "12 reps",
                "185 lb × 8 (+3 reps)", "185 lb (+10)", "175 lb"
            ),
            texts
        )
    }

    private fun entry(
        weightLb: Double,
        reps: Int,
        prevWeightLb: Double?,
        prevReps: Int?,
        first: Boolean = false,
        bodyweight: Boolean = false,
        atMs: Long = 0L,
        exerciseId: String = "ex",
        name: String? = "Deadlift"
    ) = PrTimelineEntry(
        eventId = "e$atMs$weightLb$reps", sessionId = "s", exerciseId = exerciseId, exerciseName = name,
        bodyweight = bodyweight, isFirst = first, weightLb = weightLb, reps = reps, mode = "standard",
        prevWeightLb = prevWeightLb, prevReps = prevReps, achievedAtMs = atMs
    )

    @Test
    fun `gain is weight first, then reps at the same weight`() {
        assertEquals(PrGain.Weight(10.0), PrTimelineRules.gain(entry(185.0, 3, 175.0, 8)))
        assertEquals(PrGain.Reps(2), PrTimelineRules.gain(entry(185.0, 7, 185.0, 5)))
        assertNull(PrTimelineRules.gain(entry(185.0, 5, null, null, first = true)))
        assertNull(PrTimelineRules.gain(entry(185.0, 5, 185.0, 5)))
        assertNull(PrTimelineRules.gain(entry(180.0, 9, 185.0, 5)), "lighter for more reps is not a gain")
    }

    @Test
    fun `bodyweight gain is reps whatever the weight`() {
        assertEquals(PrGain.Reps(3), PrTimelineRules.gain(entry(0.0, 8, 20.0, 5, bodyweight = true)))
        assertEquals(PrGain.Reps(1), PrTimelineRules.gain(entry(30.0, 6, 20.0, 5, bodyweight = true)))
        assertNull(PrTimelineRules.gain(entry(30.0, 5, 20.0, 5, bodyweight = true)), "heavier, same reps")
        // No added weight on a non-bodyweight exercise: the weight rule, and reps-only text.
        assertEquals("12 reps (+2)", PrTimelineRules.recordText(entry(0.0, 12, 0.0, 10), "LB"))
    }

    @Test
    fun `a bodyweight first with added weight shows its reps`() {
        // The bodyweight record is reps, so a first shows them next to the added weight.
        assertEquals("20 lb × 5", PrTimelineRules.recordText(entry(20.0, 5, null, null, first = true, bodyweight = true), "LB"))
        assertEquals("5 reps", PrTimelineRules.recordText(entry(0.0, 5, null, null, first = true, bodyweight = true), "LB"))
        // An ordinary weight first stays weight only.
        assertEquals("185 lb", PrTimelineRules.recordText(entry(185.0, 5, null, null, first = true), "LB"))
    }

    @Test
    fun `kg rows show the gain between shown weights`() {
        // 100 lb = 45.4 kg, 110 lb = 49.9 kg.
        assertEquals("49.9 kg (+4.5)", PrTimelineRules.recordText(entry(110.0, 5, 100.0, 5), "KG"))
        assertEquals("1 rep", PrTimelineRules.recordText(entry(0.0, 1, null, null, first = true, bodyweight = true), "KG"))
        assertEquals("185 lb × 6 (+1 rep)", PrTimelineRules.recordText(entry(185.0, 6, 185.0, 5), "LB"))
    }

    @Test
    fun `bodyweight is the catalog accessory, as in the PR log`() {
        assertTrue(PrTimelineRules.isBodyweight("bodyweight"))
        assertTrue(PrTimelineRules.isBodyweight(" BODYWEIGHT "))
        assertTrue(PrTimelineRules.isBodyweight("\tBodyweight\r\n"))
        // Same characters as the PR log's SQL TRIM: other whitespace isn't trimmed there either.
        assertFalse(PrTimelineRules.isBodyweight("\u000BBODYWEIGHT"))
        assertFalse(PrTimelineRules.isBodyweight("HANDLES"))
        assertFalse(PrTimelineRules.isBodyweight(null))
    }

    @Test
    fun `mode tag only for non-standard modes`() {
        assertNull(PrTimelineRules.modeTag("standard"))
        assertNull(PrTimelineRules.modeTag("STANDARD"))
        assertNull(PrTimelineRules.modeTag(""))
        assertEquals("Eccentric", PrTimelineRules.modeTag("eccentric"))
        assertEquals("Smart Flex", PrTimelineRules.modeTag("SMART_FLEX"))
        assertEquals("pulse_wave", PrTimelineRules.modeTag("pulse_wave"))
    }

    @Test
    fun `mode tag names both parts of a combined mode and keeps every existing mode's tag`() {
        assertEquals("Chains + Burnout", PrTimelineRules.modeTag("CHAINS+BURNOUT"))
        assertEquals("Smart Flex + Spotter", PrTimelineRules.modeTag("smart_flex+spotter"))
        assertEquals("standard+spotter", PrTimelineRules.modeTag("standard+spotter"))
        val existing = mapOf(
            "standard" to null, "eccentric" to "Eccentric", "chains" to "Chains", "spotter" to "Spotter",
            "burnout" to "Burnout", "smart_flex" to "Smart Flex", "perturbation" to "perturbation"
        )
        for ((mode, tag) in existing) assertEquals(tag, PrTimelineRules.modeTag(mode), mode)
    }

    @Test
    fun `months group in local time, newest first`() {
        val ny = TimeZone.getTimeZone("America/New_York")
        // 2026-03-01T03:00Z is still Feb 28 in New York.
        val mar3 = 1_772_542_800_000L // 2026-03-03T13:00Z
        val feb28Local = 1_772_334_000_000L // 2026-03-01T03:00Z
        val jan10 = 1_768_050_000_000L // 2026-01-10T13:00Z
        val months = PrTimelineRules.byMonth(
            listOf(entry(1.0, 1, null, null, atMs = mar3), entry(2.0, 1, null, null, atMs = feb28Local), entry(3.0, 1, null, null, atMs = jan10)),
            ny
        )
        assertEquals(listOf(202603, 202602, 202601), months.map { it.monthKey })
        assertEquals(listOf(listOf(1.0), listOf(2.0), listOf(3.0)), months.map { m -> m.entries.map { it.weightLb } })
    }

    @Test
    fun `visible applies the firsts toggle and the exercise filter`() {
        val list = listOf(
            entry(185.0, 5, 175.0, 5, atMs = 3, exerciseId = "dl"),
            entry(0.0, 12, null, null, first = true, atMs = 2, exerciseId = "pu", name = "Push-Up"),
            entry(175.0, 5, null, null, first = true, atMs = 1, exerciseId = "dl")
        )
        assertEquals(listOf(3L), PrTimelineRules.visible(list, null, showFirsts = false).map { it.achievedAtMs })
        assertEquals(listOf(3L, 1L), PrTimelineRules.visible(list, "dl", showFirsts = true).map { it.achievedAtMs })
        assertEquals(listOf("dl" to "Deadlift", "pu" to "Push-Up"), PrTimelineRules.exercises(list))
    }
}
