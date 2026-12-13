package com.swonal.kiosk.social

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** A shared workout's rep count adds the lifter's lighter reps (older sets, with none measured, count as before). */
class SwocialLighterRepsTest {

    @TempDir
    lateinit var tempDir: Path

    private val db by lazy { SwonalDatabase(tempDir.resolve("swocial_lighter.db").toFile().absolutePath) }

    @AfterEach
    fun tearDown() = db.close()

    private fun set(id: String, userId: String, reps: Int, assisted: Int?) =
        SetLog(id = id, sessionId = "w1", userId = userId, exerciseId = "e", weightLb = 100.0, repsCompleted = reps, assistedReps = assisted)

    @Test
    fun `the shared rep count adds the lifter's lighter reps only`() = runBlocking {
        val alex = db.createUser("Alex").id
        val social = LocalNostrSwocialEngine(db)
        // A closed local port: the relay send fails at once; the signed event is still returned.
        social.updateIdentitySettings(alex, shareWorkouts = true, relays = listOf("ws://127.0.0.1:1"))
        val session = WorkoutSession(
            id = "w1", userId = alex, startedAt = IsoTime.nowIso(), completedAt = IsoTime.nowIso(), totalVolume = 0.0,
            setLogs = listOf(
                set("a1", alex, 8, 12),
                set("a2", alex, 10, null),
                set("a3", alex, 0, 6),
                // A partner's set (and its lighter reps) isn't the lifter's.
                set("t1", "taylor", 5, 7)
            )
        )
        val ev = social.publishWorkout(session)!!
        val content = SwonalJson.parseToJsonElement(ev.content).jsonObject
        assertEquals(8 + 12 + 10 + 0 + 6, content.getValue("repsCount").jsonPrimitive.int)
        assertEquals(3, content.getValue("setsCount").jsonPrimitive.int)
    }

    @Test
    fun `the shared rep count keeps a set within the 500-rep cap`() = runBlocking {
        val alex = db.createUser("Alex").id
        val social = LocalNostrSwocialEngine(db)
        social.updateIdentitySettings(alex, shareWorkouts = true, relays = listOf("ws://127.0.0.1:1"))
        val session = WorkoutSession(
            id = "w1", userId = alex, startedAt = IsoTime.nowIso(), completedAt = IsoTime.nowIso(), totalVolume = 0.0,
            setLogs = listOf(set("a1", alex, 495, 12))
        )
        val content = SwonalJson.parseToJsonElement(social.publishWorkout(session)!!.content).jsonObject
        assertEquals(500, content.getValue("repsCount").jsonPrimitive.int)
    }
}
