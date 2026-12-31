package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CoachQuestionTest {
    private val set = SetLog(id = "s", sessionId = "w", exerciseId = "a", repsCompleted = 8)
    private fun step(ex: String) = RoutineStep(0, "straight", 0, ex, 1, 3, 8, 40.0, "standard", 0, 60)
    private val steps = listOf(step("a"), step("b"), step("a"), step("b"))

    @Test
    fun `an exercise's last set is asked about once, and not while more of it is to come`() {
        assertFalse(Effort.asksAbout(set, "w", steps, 1, "b"))
        assertTrue(Effort.asksAbout(set, "w", steps, 3, "b"))
        assertFalse(Effort.asksAbout(set.copy(rpe = 7.0), "w", steps, 3, "b"))
        assertFalse(Effort.asksAbout(set.copy(repsCompleted = 0), "w", steps, 3, "b"))
        assertFalse(Effort.asksAbout(set, "another", steps, 3, "b"))
        assertFalse(Effort.asksAbout(set, "w", emptyList(), 0, "a"))
        assertTrue(Effort.asksAbout(set, "w", emptyList(), 0, "b"))
    }

    private fun next(last: SetLog? = null, idx: Int = 0, checkIn: CheckIn = CheckIn(), skipped: Set<String> = emptySet(), steps: List<RoutineStep> = this.steps) =
        CoachQuestion.next("w", "me", listOfNotNull(last), steps, idx, "b", checkIn, skipped)

    @Test
    fun `a routine asks how the lifter feels before its first set, one question at a time`() {
        var checkIn = CheckIn()
        CheckIn.Question.values().forEach { q ->
            val asked = next(checkIn = checkIn)
            assertEquals(q, (asked as CoachQuestion.Before).ask)
            checkIn = checkIn.with(q, q.answers.first().first)
        }
        assertNull(next(checkIn = checkIn))
        assertNull(next(skipped = setOf("w")))
        assertNull(next(idx = 1))
        assertNull(next(steps = emptyList()))
        assertNull(CoachQuestion.next(null, "me", emptyList(), steps, 0, "a", CheckIn(), emptySet()))
    }

    @Test
    fun `an effort question waved off stays away, and another workout's set asks nothing`() {
        assertTrue(next(set, 3) is CoachQuestion.Felt)
        assertNull(next(set, 3, skipped = setOf("s")))
        assertTrue(next(set.copy(sessionId = "earlier")) is CoachQuestion.Before)
    }

    @Test
    fun `with two lifters each is asked about their own set only`() {
        val mine = set.copy(id = "mine", userId = "me", timestamp = "2026-01-01T10:00:00Z")
        val theirs = set.copy(id = "theirs", userId = "you", timestamp = "2026-01-01T10:01:00Z")
        fun asked(lifter: String, sets: List<SetLog>, idx: Int = 3) = CoachQuestion.next("w", lifter, sets, steps, idx, "b", CheckIn(), emptySet())?.key
        assertEquals("mine", asked("me", listOf(mine, theirs)))
        assertEquals("theirs", asked("you", listOf(mine, theirs)))
        assertNull(asked("you", listOf(mine)))
        assertNull(asked("you", listOf(mine), idx = 0), "the check-in is the first lifter's")
    }

    @Test
    fun `answers add up in any order, and the first one to a question stays`() {
        val all = CheckIn("good", "some", "tight")
        assertEquals(all, CheckIn(sleep = "good").addedTo(all))
        assertEquals(all, all.addedTo(CheckIn(sleep = "good")))
        assertEquals(CheckIn("bad", "some", "tight"), all.addedTo(CheckIn(sleep = "bad")))
        assertEquals(all, all.addedTo(null))
    }
}
