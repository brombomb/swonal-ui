package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** The moves a lifter has logged, for the one-time Smart Bar note. */
class BarHistoryQueriesTest {

    private lateinit var db: SwonalDatabase

    @BeforeEach
    fun setUp() {
        db = SwonalDatabase(":memory:")
    }

    @AfterEach
    fun tearDown() = db.close()

    @Test
    fun `lists each move a lifter logged, theirs only, partner sets by their own lifter`() = runBlocking {
        val alex = db.createUser("Alex").id
        val blake = db.createUser("Blake").id
        val deadlift = db.createExercise("Bar Notice Deadlift", "Legs").id
        val bench = db.createExercise("Bar Notice Bench", "Chest").id
        db.withDb { it.execSQL("UPDATE exercises SET accessory = 'BAR' WHERE id = '$deadlift'") }
        val session = db.createSession(alex, null).id
        db.insertSetAndEvaluatePr(session, alex, deadlift, 1, "standard", 0, 40.0, 5, 200.0, null, 40.0)
        db.insertSetAndEvaluatePr(session, alex, bench, 2, "standard", 0, 30.0, 5, 150.0, null, 30.0)
        // A Work-In partner's set in Alex's workout is Blake's.
        db.insertSetAndEvaluatePr(session, blake, bench, 3, "standard", 0, 20.0, 5, 100.0, null, 20.0)

        assertEquals(setOf(deadlift, bench), BarHistoryQueries.loggedExerciseIds(db, alex))
        assertEquals(setOf(bench), BarHistoryQueries.loggedExerciseIds(db, blake))
        assertEquals(emptySet<String>(), BarHistoryQueries.loggedExerciseIds(db, "nobody"))
    }
}
