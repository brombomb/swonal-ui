package com.swonal.kiosk.net

import com.swonal.kiosk.model.ExercisePref
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RememberedSettingsCacheTest {

    private fun lift(
        exerciseId: String = "bench",
        weightLb: Double = 60.0,
        accessory: String = "ROPE",
        liftId: Long,
        logged: Boolean = false,
        routineTargetReps: Int? = null,
        reps: Int = 5
    ) = RememberedLift("alex", exerciseId, routineTargetReps, weightLb, "standard", 0, accessory, reps, liftId, logged)

    private val key = "alex|bench"

    @Test
    fun `a Free Lift lift is noted with its weight and attachment`() {
        val c = RememberedSettingsCache()
        c.note(lift(liftId = 1L))
        assertEquals(60.0, c.freeLift("alex", "bench")?.weightLb)
        assertEquals("ROPE", c.attachments()[key])
        assertEquals("bench", c.freeLiftNotedSince("alex", 0L))
    }

    @Test
    fun `a routine lift notes only its attachment`() {
        val c = RememberedSettingsCache()
        c.note(lift(liftId = 1L, routineTargetReps = 10))
        assertNull(c.freeLift("alex", "bench"))
        assertEquals("ROPE", c.attachments()[key])
        assertNull(c.freeLiftNotedSince("alex", 0L))
    }

    @Test
    fun `an older lift's note never replaces a newer one, and logged beats raw within a lift`() {
        val c = RememberedSettingsCache()
        c.note(lift(weightLb = 70.0, liftId = 2L))
        c.note(lift(weightLb = 60.0, liftId = 1L, logged = true))
        assertEquals(70.0, c.freeLift("alex", "bench")?.weightLb)
        c.note(lift(weightLb = 70.0, reps = 8, liftId = 2L, logged = true))
        c.note(lift(weightLb = 75.0, reps = 3, liftId = 2L, logged = false))
        assertEquals(8, c.freeLift("alex", "bench")?.lastReps)
    }

    @Test
    fun `a reload replaces what was loaded, but never a note made after the read began`() {
        val c = RememberedSettingsCache()
        c.note(lift(weightLb = 60.0, liftId = 1L))
        val versionAtRead = c.version()
        // Noted after the reload's version was read: newer than whatever the database returns
        c.note(lift(weightLb = 80.0, accessory = "BAR", liftId = 2L))
        val db = listOf(
            ExercisePref("alex", "bench", 60.0, accessory = "ROPE"),
            ExercisePref("alex", "row", 40.0, accessory = "HANDLES"),
            ExercisePref("taylor", "row", 30.0, accessory = "BAR", scope = ExercisePref.SCOPE_ATTACHMENT)
        )
        c.reload(db, versionAtRead)
        assertEquals(80.0, c.freeLift("alex", "bench")?.weightLb)
        assertEquals("BAR", c.attachments()[key])
        assertEquals(40.0, c.freeLift("alex", "row")?.weightLb)
        assertEquals("BAR", c.attachments()["taylor|row"])
        // A later reload that read after the note covers it: the database wins from then on
        c.reload(listOf(ExercisePref("alex", "bench", 85.0, accessory = "HANDLES")), c.version())
        assertEquals(85.0, c.freeLift("alex", "bench")?.weightLb)
        assertEquals("HANDLES", c.attachments()[key])
        assertNull(c.freeLift("alex", "row"))
    }

    @Test
    fun `an AUTO note made before the first read is used but isn't a read, and the read keeps it`() {
        val c = RememberedSettingsCache()
        assertFalse(c.isRead())
        // A set logged on an AUTO step (the kiosk's own, or a Companion's) before any read has landed
        val logged = lift(weightLb = 30.0, liftId = 1L, logged = true, routineTargetReps = 10, reps = 10)
        c.note(logged.copy(autoStep = true))
        val noted = c.routineAuto("alex", "bench", 10)?.weightLb
        assertNotNull(noted)
        // Known for that rep goal only: the cache as a whole is still unread
        assertFalse(c.isRead())
        assertNull(c.routineAuto("alex", "bench", 8))
        // The read began before the note (its save hadn't landed): the note wins over the older row it returns
        c.reload(
            listOf(
                ExercisePref("alex", "bench", 25.0, scope = ExercisePref.routineScope(10)),
                ExercisePref("alex", "bench", 40.0, scope = ExercisePref.routineScope(8))
            ),
            versionAtRead = 0L
        )
        assertTrue(c.isRead())
        assertEquals(noted, c.routineAuto("alex", "bench", 10)?.weightLb)
        assertEquals(40.0, c.routineAuto("alex", "bench", 8)?.weightLb)
    }

    @Test
    fun `an older reload applied after a newer one never undoes a note the newer one read`() {
        val c = RememberedSettingsCache()
        c.note(lift(weightLb = 80.0, liftId = 1L))
        val versionA = c.version()
        c.note(lift(weightLb = 100.0, accessory = "BAR", liftId = 2L))
        val versionB = c.version()
        // Reload B read after the note and lands first; reload A read before it and lands last
        c.reload(listOf(ExercisePref("alex", "bench", 100.0, accessory = "BAR")), versionB)
        c.reload(listOf(ExercisePref("alex", "bench", 80.0, accessory = "ROPE")), versionA)
        assertEquals(100.0, c.freeLift("alex", "bench")?.weightLb)
        assertEquals("BAR", c.attachments()[key])
    }

    @Test
    fun `the attachment row wins over the Free Lift row's attachment on a reload`() {
        val c = RememberedSettingsCache()
        c.reload(
            listOf(
                ExercisePref("alex", "bench", 60.0, accessory = "ROPE"),
                ExercisePref("alex", "bench", 60.0, accessory = "BAR", scope = ExercisePref.SCOPE_ATTACHMENT)
            ),
            c.version()
        )
        assertEquals("BAR", c.attachments()[key])
    }

    @Test
    fun `a reload keeps a note whose save failed until a later save of it lands`() {
        val c = RememberedSettingsCache()
        val dbRow = ExercisePref("alex", "bench", 50.0, accessory = "HANDLES")
        c.note(lift(weightLb = 65.0, accessory = "ROPE", liftId = 2L))
        // Both of the lift's saves failed: the database still has the 50 lb row
        c.markUnsaved("alex", "bench", ExercisePref.SCOPE_FREE_LIFT)
        c.markUnsaved("alex", "bench", ExercisePref.SCOPE_ATTACHMENT)
        // A reload whose read began after the note (its queued save had run, and failed)
        c.reload(listOf(dbRow), c.version())
        assertEquals(65.0, c.freeLift("alex", "bench")?.weightLb)
        assertEquals("ROPE", c.attachments()[key])
        // Saved since: the database is the source again
        c.markSaved("alex", "bench", ExercisePref.SCOPE_FREE_LIFT, 2L, false)
        c.markSaved("alex", "bench", ExercisePref.SCOPE_ATTACHMENT, 2L, false)
        c.reload(listOf(dbRow), c.version())
        assertEquals(50.0, c.freeLift("alex", "bench")?.weightLb)
        assertEquals("HANDLES", c.attachments()[key])
    }

    @Test
    fun `an older lift's save landing after a newer lift's save failed keeps the newer note`() {
        val c = RememberedSettingsCache()
        val olderRow = ExercisePref("alex", "bench", 50.0, accessory = "HANDLES")
        c.note(lift(weightLb = 50.0, accessory = "HANDLES", liftId = 1L))
        // A newer lift is noted, and both of its saves fail
        c.note(lift(weightLb = 65.0, accessory = "ROPE", liftId = 2L))
        c.markUnsaved("alex", "bench", ExercisePref.SCOPE_FREE_LIFT)
        c.markUnsaved("alex", "bench", ExercisePref.SCOPE_ATTACHMENT)
        // The older lift's logged correction is refused by the note, but its save lands
        c.note(lift(weightLb = 50.0, accessory = "HANDLES", liftId = 1L, logged = true))
        c.markSaved("alex", "bench", ExercisePref.SCOPE_FREE_LIFT, 1L, true)
        c.markSaved("alex", "bench", ExercisePref.SCOPE_ATTACHMENT, 1L, true)
        c.reload(listOf(olderRow), c.version())
        assertEquals(65.0, c.freeLift("alex", "bench")?.weightLb)
        assertEquals("ROPE", c.attachments()[key])
        // The newer lift's own Free Lift save landing makes the database the source again for that scope only
        c.markSaved("alex", "bench", ExercisePref.SCOPE_FREE_LIFT, 2L, false)
        c.reload(listOf(olderRow), c.version())
        assertEquals(50.0, c.freeLift("alex", "bench")?.weightLb)
        assertEquals("ROPE", c.attachments()[key])
    }

    @Test
    fun `a newest Free Lift note whose save failed still counts as noted since a later version`() {
        val c = RememberedSettingsCache()
        c.note(lift(exerciseId = "bench", liftId = 1L))
        val after = c.version()
        assertNull(c.freeLiftNotedSince("alex", after))
        c.markUnsaved("alex", "bench", ExercisePref.SCOPE_FREE_LIFT)
        assertEquals("bench", c.freeLiftNotedSince("alex", after))
        c.markSaved("alex", "bench", ExercisePref.SCOPE_FREE_LIFT, 1L, false)
        assertNull(c.freeLiftNotedSince("alex", after))
    }
}
