package com.swonal.kiosk.net

import com.swonal.kiosk.model.ExercisePref
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NewestReleaseTrackerTest {

    private val free = ExercisePref.SCOPE_FREE_LIFT
    private val attachment = ExercisePref.SCOPE_ATTACHMENT

    @Test
    fun `nothing saved yet - a save applies`() {
        assertTrue(NewestReleaseTracker().isCurrent("alex", "bench", free, 1L))
    }

    @Test
    fun `a late correction of lift A never replaces newer lift B's settings`() {
        val t = NewestReleaseTracker()
        t.record("alex", "bench", free, 1L) // A released and saved
        t.record("alex", "bench", free, 2L) // B released and saved while A's log was still running
        assertFalse(t.isCurrent("alex", "bench", free, 1L, logged = true))
        // Correcting B (still the newest) applies
        assertTrue(t.isCurrent("alex", "bench", free, 2L, logged = true))
    }

    @Test
    fun `an out-of-order older save never moves the record back`() {
        val t = NewestReleaseTracker()
        t.record("alex", "bench", free, 4L)
        // Lift 3's save ran after 4's: it is refused, and even if recorded it can't lower the mark
        assertFalse(t.isCurrent("alex", "bench", free, 3L))
        t.record("alex", "bench", free, 3L)
        assertTrue(t.isCurrent("alex", "bench", free, 4L))
        assertFalse(t.isCurrent("alex", "bench", free, 3L))
    }

    @Test
    fun `each lifter and exercise is tracked on its own`() {
        val t = NewestReleaseTracker()
        t.record("alex", "bench", free, 9L)
        assertTrue(t.isCurrent("taylor", "bench", free, 1L))
        assertTrue(t.isCurrent("alex", "row", free, 1L))
        assertFalse(t.isCurrent("alex", "bench", free, 8L))
    }

    @Test
    fun `each memory scope is tracked on its own`() {
        // A newer Bench save of the attachment row never blocks the older Free Lift row's correction
        val t = NewestReleaseTracker()
        t.record("alex", "bench", attachment, 7L)
        assertTrue(t.isCurrent("alex", "bench", free, 6L))
        assertFalse(t.isCurrent("alex", "bench", attachment, 6L))
    }

    @Test
    fun `reps after a mid-lift log are a newer lift, so the later release replaces the logged set`() {
        // Logged mid-lift as lift 3, which moves the lift number on to 4 for the reps done after it
        val t = NewestReleaseTracker()
        t.record("alex", "bench", free, 3L, logged = true)
        assertTrue(t.isCurrent("alex", "bench", free, 4L, logged = false))
        t.record("alex", "bench", free, 4L, logged = false)
        assertFalse(t.isCurrent("alex", "bench", free, 3L, logged = true))
    }

    @Test
    fun `the lift's own release racing its log never blocks the logged reps`() {
        val t = NewestReleaseTracker()
        // Lift 5 was released (raw) and saved first; its log's save comes after
        t.record("alex", "bench", free, 5L, logged = false)
        assertTrue(t.isCurrent("alex", "bench", free, 5L, logged = true))
        // A different (older) lift's save is still refused
        assertFalse(t.isCurrent("alex", "bench", free, 4L, logged = true))
    }

    @Test
    fun `a raw release save queued after the same lift's logged save never replaces the logged reps`() {
        val t = NewestReleaseTracker()
        t.record("alex", "bench", free, 4L, logged = true)
        assertFalse(t.isCurrent("alex", "bench", free, 4L, logged = false))
        // The other order: the raw save landed first, the logged save still applies and then wins
        val t2 = NewestReleaseTracker()
        t2.record("alex", "bench", free, 4L, logged = false)
        assertTrue(t2.isCurrent("alex", "bench", free, 4L, logged = true))
        t2.record("alex", "bench", free, 4L, logged = true)
        assertFalse(t2.isCurrent("alex", "bench", free, 4L, logged = false))
    }

    @Test
    fun `a different, newer lift still replaces a logged save, and an older one doesn't`() {
        val t = NewestReleaseTracker()
        t.record("alex", "bench", free, 4L, logged = true)
        assertTrue(t.isCurrent("alex", "bench", free, 6L, logged = false))
        t.record("alex", "bench", free, 6L, logged = false)
        assertFalse(t.isCurrent("alex", "bench", free, 3L, logged = true))
    }
}
