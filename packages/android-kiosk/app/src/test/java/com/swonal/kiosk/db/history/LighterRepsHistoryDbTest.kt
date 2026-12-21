package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.achievements.AwardTopSet
import com.swonal.kiosk.achievements.awardWorkoutOf
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.achievements.awardWorkoutsUnlocked
import com.swonal.kiosk.db.achievements.exercisesUnlocked
import com.swonal.kiosk.db.achievements.workoutSetRowsUnlocked
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.TimeZone

/**
 * Lighter reps (set_logs.assisted_reps) in History: rep totals count them, set rows carry them, and
 * records, best sets and the heaviest set keep reading full-weight reps only. Older sets (NULL) are unchanged.
 */
class LighterRepsHistoryDbTest {

    private val db = SwonalDatabase(":memory:")
    private val min = 60_000L
    private val day = 24 * 60 * min

    /** 2026-12-04T15:00:00Z. */
    private val t0 = 1_796_396_400_000L

    private val alex = runBlocking { db.createUser("Alex").id }
    private val press = runBlocking { db.createExercise("Lighter Press", "Chest").id }

    @AfterEach
    fun close() = db.close()

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun session(id: String, startMs: Long) =
        exec("INSERT INTO workout_sessions(id, user_id, started_at, completed_at, updated_at_ms) VALUES ('$id', '$alex', '${IsoTime.formatUtc(startMs)}', '${IsoTime.formatUtc(startMs + 30 * min)}', 0)")

    private fun set(id: String, sessionId: String, atMs: Long, weight: Double, reps: Int, assisted: Int?, mode: String = "standard", volume: Double = weight * reps) {
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, assisted_reps) " +
                "VALUES ('$id', '$sessionId', '$press', 1, '$mode', $weight, $reps, $volume, '${IsoTime.formatUtc(atMs)}', 0, '$alex', ${assisted ?: "NULL"})"
        )
    }

    /**
     * w0 (a day earlier): older sets only, no lighter-rep data (10 + 6 reps).
     * w1: 100 lb x 8 + 12 Burnout, 100 lb x 10 (older set), 120 lb x 0 + 6 Spotter (no full reps), 90 lb x 5 + 0 measured.
     */
    private fun seed() {
        session("w0", t0 - day)
        set("o1", "w0", t0 - day + 5 * min, 80.0, 10, null)
        set("o2", "w0", t0 - day + 10 * min, 80.0, 6, null)
        session("w1", t0)
        set("a1", "w1", t0 + 5 * min, 100.0, 8, 12, mode = "chains+burnout", volume = 1880.0)
        set("a2", "w1", t0 + 10 * min, 100.0, 10, null)
        set("a3", "w1", t0 + 15 * min, 120.0, 0, 6, mode = "spotter", volume = 600.0)
        set("a4", "w1", t0 + 20 * min, 90.0, 5, 0)
        runBlocking { db.withDb { PrLog.rebuildUnlocked(it) } }
    }

    /** w1's rep total: full reps 8 + 10 + 0 + 5, lighter reps 12 + 6. */
    private val w1Reps = 41

    @Test
    fun `History workout totals add lighter reps and older sets count as before`() = runBlocking {
        seed()
        val workouts = db.historyWorkouts(alex, t0 - 2 * day, t0 + day)
        assertEquals(listOf("w1", "w0"), workouts.map { it.sessionId })
        assertEquals(listOf(w1Reps, 16), workouts.map { it.reps })
        // Volume is the stored volume_lb, unchanged.
        assertEquals(listOf(1880.0 + 1000.0 + 600.0 + 450.0, 1280.0), workouts.map { it.volumeLb })
        assertEquals(w1Reps + 16, db.historyTotals(alex, t0 - 2 * day, t0 + day).reps)
        assertEquals(listOf(16, w1Reps), db.historyDailyTotals(alex, t0 - 2 * day, t0 + day, TimeZone.getTimeZone("UTC")).map { it.totals.reps })
    }

    @Test
    fun `a corrupt negative lighter-rep value never takes reps away from a total`() = runBlocking {
        session("w2", t0)
        set("n1", "w2", t0 + 5 * min, 100.0, 5, -3)
        assertEquals(listOf(5), db.historyWorkouts(alex, t0 - day, t0 + day).map { it.reps })
        assertEquals(5, db.exerciseHistoryWorkouts(alex, press).entries.single().reps)
        assertEquals(listOf(5L), db.withDb { c -> awardWorkoutsUnlocked(c, alex, exercisesUnlocked(c)).map { it.reps } })
        // The rows read it as no lighter reps too.
        assertEquals(listOf(0), db.workoutDetail("w2", alex)!!.exercises.single().sets.map { it.assistedReps })
        assertEquals(listOf(0), db.withDb { c -> workoutSetRowsUnlocked(c, alex, "w2").map { it.assistedReps } })
    }

    @Test
    fun `only the lighter reps the 500-rep cap leaves after the full reps count, in totals and rows`() = runBlocking {
        session("w3", t0)
        set("c1", "w3", t0 + 5 * min, 50.0, 495, 12, mode = "burnout")
        assertEquals(listOf(500), db.historyWorkouts(alex, t0 - day, t0 + day).map { it.reps })
        assertEquals(500, db.exerciseHistoryWorkouts(alex, press).entries.single().reps)
        val d = db.workoutDetail("w3", alex)!!
        assertEquals(500, d.summary.reps)
        assertEquals(listOf(5), d.exercises.single().sets.map { it.assistedReps })
        db.withDb { c ->
            assertEquals(listOf(5), workoutSetRowsUnlocked(c, alex, "w3").map { it.assistedReps })
            val w = awardWorkoutsUnlocked(c, alex, exercisesUnlocked(c)).single()
            assertEquals(500L, w.reps)
            assertEquals(w, awardWorkoutOf(w.sessionId, w.startMs, workoutSetRowsUnlocked(c, alex, "w3"), w.partnerJoinMs))
        }
    }

    @Test
    fun `workout detail rows carry lighter reps, the header counts them, the best set stays on full reps`() = runBlocking {
        seed()
        val d = db.workoutDetail("w1", alex)!!
        assertEquals(w1Reps, d.summary.reps)
        val sets = d.exercises.single().sets
        assertEquals(listOf(8, 10, 0, 5), sets.map { it.reps })
        assertEquals(listOf(12, 0, 6, 0), sets.map { it.assistedReps })
        // 100 x 10 beats 100 x 8 (+12 lighter) and 120 lb with no full rep.
        assertEquals(BestSet("a2", 100.0, 10), d.exercises.single().best)
        // Older sets read 0 lighter reps and keep their totals.
        val old = db.workoutDetail("w0", alex)!!
        assertEquals(16, old.summary.reps)
        assertEquals(listOf(0, 0), old.exercises.single().sets.map { it.assistedReps })
    }

    @Test
    fun `exercise history counts lighter reps in the workout total, its best set and records stay on full reps`() = runBlocking {
        seed()
        val entries = db.exerciseHistoryWorkouts(alex, press).entries
        assertEquals(listOf(w1Reps, 16), entries.map { it.reps })
        assertEquals(PrRule.Best(100.0, 10), entries.first().best)
        val header = db.exerciseHistoryHeader(alex, press)
        assertEquals(PrRule.Best(100.0, 10), header.pr)
        // The combined mode's best is 100 x 8, not 8 + 12; the all-lighter Spotter set has no full rep, so no Spotter best.
        assertEquals(listOf(ModeBest("chains+burnout", PrRule.Best(100.0, 8))), header.modeBests)
    }

    @Test
    fun `derived records (heaviest, estimated 1RM) use full reps only`() = runBlocking {
        seed()
        val pr = db.getPrForExercise(alex, press)!!
        // 120 lb had no full rep; 100 x 8 + 12 lighter would estimate 166.7 if lighter reps counted.
        assertEquals(100.0, pr.maxWeightLb)
        assertEquals(Units.estimateEpley1Rm(100.0, 10), pr.oneRepMaxEst)
    }

    @Test
    fun `muscle readiness counts a set with only lighter reps, never an empty one`() = runBlocking {
        session("w4", t0)
        set("r1", "w4", t0 + 5 * min, 120.0, 0, 6, mode = "spotter", volume = 600.0)
        set("r2", "w4", t0 + 6 * min, 120.0, 0, null, volume = 0.0)
        set("r3", "w4", t0 + 7 * min, 120.0, 0, 0, mode = "spotter", volume = 0.0)
        set("r4", "w4", t0 + 8 * min, 120.0, 0, -2, mode = "spotter", volume = 0.0)
        val estimate = db.muscleReadiness(alex, t0 + 60 * min)
        assertEquals(listOf("Chest" to 1.0), estimate.muscles.map { it.group to it.weightedSets })
        assertEquals(600.0, estimate.volumeLb)
    }

    @Test
    fun `the exercise chart's volume and set count include a set with only lighter reps`() = runBlocking {
        seed()
        val point = db.exerciseChartPoints(alex, press).single { it.sessionId == "w1" }
        assertEquals(1880.0 + 1000.0 + 600.0 + 450.0, point.volumeLb)
        assertEquals(4, point.setCount)
        // A workout with lighter reps only has no full-weight best, so no point.
        session("w4", t0 + day)
        set("l1", "w4", t0 + day + 5 * min, 120.0, 0, 6, mode = "spotter", volume = 600.0)
        assertEquals(listOf("w0", "w1"), db.exerciseChartPoints(alex, press).map { it.sessionId })
    }

    @Test
    fun `charts, Last Time and year-in-review exercise bests stay on full reps`() = runBlocking {
        seed()
        val point = db.exerciseChartPoints(alex, press).single { it.sessionId == "w1" }
        assertEquals(PrRule.Best(100.0, 10), point.best)
        assertEquals(PrRule.Best(100.0, 10), point.estimated1RmSet)
        assertEquals(10, point.maxReps)
        val last = LastTimeQueries.lastTime(db, alex, press, excludeSessionId = null)!!
        assertEquals("w1" to listOf(LastTimeSet(100.0, 8), LastTimeSet(100.0, 10), LastTimeSet(90.0, 5)), last.sessionId to last.sets)
        assertEquals(100.0, last.prWeightLb)
        assertEquals(
            mapOf("w0" to 80.0, "w1" to 100.0),
            db.historyExerciseWorkoutBests(alex, t0 - 2 * day, t0 + day).associate { it.sessionId to it.bestLb }
        )
    }

    @Test
    fun `award workouts add lighter reps in both the SQL and the row path, the heaviest set and top sets stay on full reps`() = runBlocking {
        seed()
        db.withDb { c ->
            val workouts = awardWorkoutsUnlocked(c, alex, exercisesUnlocked(c)).sortedBy { it.startMs }
            assertEquals(listOf(16L, w1Reps.toLong()), workouts.map { it.reps })
            assertEquals(listOf(80.0, 100.0), workouts.map { it.heaviestLb })
            // Level up's top set: 100 x 10, not 100 x 8 + 12 lighter (20) or the all-lighter 120 lb set.
            assertEquals(mapOf(press to AwardTopSet(100.0, 10, bodyweight = false)), workouts.last().topSets)
            for (w in workouts) {
                assertEquals(awardWorkoutOf(w.sessionId, w.startMs, workoutSetRowsUnlocked(c, alex, w.sessionId), w.partnerJoinMs), w)
            }
            assertEquals(listOf(12, 0, 6, 0), workoutSetRowsUnlocked(c, alex, "w1").map { it.assistedReps })
        }
    }

    @Test
    fun `a workout with only lighter reps counts its reps for awards but has no top set or heaviest set`() = runBlocking {
        session("w5", t0)
        set("l1", "w5", t0 + 5 * min, 120.0, 0, 6, mode = "spotter", volume = 600.0)
        db.withDb { c ->
            val w = awardWorkoutsUnlocked(c, alex, exercisesUnlocked(c)).single()
            assertEquals(6L, w.reps)
            assertEquals(emptyMap<String, AwardTopSet>(), w.topSets)
            assertEquals(null, w.heaviestLb)
            assertEquals(w, awardWorkoutOf(w.sessionId, w.startMs, workoutSetRowsUnlocked(c, alex, "w5"), w.partnerJoinMs))
        }
    }
}
