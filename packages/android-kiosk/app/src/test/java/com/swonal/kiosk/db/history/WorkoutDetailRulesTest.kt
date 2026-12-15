package com.swonal.kiosk.db.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WorkoutDetailRulesTest {

    private fun set(id: String, weight: Double, reps: Int, exercise: String = "ex") = HistorySet(
        id = id, sessionId = "w", exerciseId = exercise, exerciseName = null, muscleGroup = null, accessory = null,
        setNumber = 1, mode = "standard", weightLb = weight, reps = reps, volumeLb = weight * reps, timestampMs = 0L
    )

    @Test
    fun `best set is the heaviest, more reps breaking a tie, earliest on a full tie`() {
        val sets = listOf(set("a", 60.0, 10), set("b", 65.0, 6), set("c", 65.0, 8), set("d", 65.0, 8))
        assertEquals("c", WorkoutDetailRules.bestSet(sets, bodyweight = false)?.setId)
    }

    @Test
    fun `sets without a rep never count`() {
        assertEquals("a", WorkoutDetailRules.bestSet(listOf(set("a", 60.0, 10), set("b", 90.0, 0)), false)?.setId)
        assertNull(WorkoutDetailRules.bestSet(listOf(set("b", 90.0, 0)), false))
    }

    @Test
    fun `bodyweight compares reps only`() {
        val sets = listOf(set("a", 10.0, 8), set("b", 0.0, 15))
        assertEquals("b", WorkoutDetailRules.bestSet(sets, bodyweight = true)?.setId)
        assertEquals("a", WorkoutDetailRules.bestSet(sets, bodyweight = false)?.setId)
        // Same reps: weight doesn't count for bodyweight, so the earlier set stays best (as the PR log sees it).
        assertEquals("c", WorkoutDetailRules.bestSet(listOf(set("c", 5.0, 15), set("d", 10.0, 15)), bodyweight = true)?.setId)
        assertEquals(Trend.SAME, WorkoutDetailRules.trend(BestSet("t", 10.0, 15), BestSet("l", 5.0, 15), true))
        assertTrue(WorkoutDetailRules.isBodyweight("bodyweight"))
        // Matched like the PR log: case and surrounding whitespace don't matter.
        assertTrue(WorkoutDetailRules.isBodyweight(" Bodyweight\t\n"))
        // The accessory alone decides, as the PR log does: 0 lb sets don't make an exercise bodyweight.
        assertFalse(WorkoutDetailRules.isBodyweight("HANDLES"))
        assertFalse(WorkoutDetailRules.isBodyweight(null))
    }

    @Test
    fun `trend compares best sets`() {
        val last = BestSet("l", 60.0, 10)
        assertEquals(Trend.UP, WorkoutDetailRules.trend(BestSet("t", 65.0, 10), last, false))
        assertEquals(Trend.UP, WorkoutDetailRules.trend(BestSet("t", 60.0, 11), last, false))
        assertEquals(Trend.SAME, WorkoutDetailRules.trend(BestSet("t", 60.0, 10), last, false))
        assertEquals(Trend.DOWN, WorkoutDetailRules.trend(BestSet("t", 55.0, 20), last, false))
        assertEquals(Trend.UP, WorkoutDetailRules.trend(BestSet("t", 55.0, 20), last, true))
    }

    @Test
    fun `mode tag hides Standard and keeps unknown modes raw`() {
        assertNull(WorkoutDetailRules.modeTag("standard"))
        assertNull(WorkoutDetailRules.modeTag("STANDARD"))
        assertNull(WorkoutDetailRules.modeTag(""))
        assertEquals("Eccentric", WorkoutDetailRules.modeTag("ECCENTRIC"))
        assertEquals("Smart Flex", WorkoutDetailRules.modeTag("smart_flex"))
        assertEquals("WAVE_LOAD", WorkoutDetailRules.modeTag("WAVE_LOAD"))
    }

    @Test
    fun `mode tag names both parts of a combined mode and keeps every existing mode's tag`() {
        assertEquals("Chains + Burnout", WorkoutDetailRules.modeTag("chains+burnout"))
        assertEquals("Smart Flex + Spotter", WorkoutDetailRules.modeTag(" SMART_FLEX+SPOTTER "))
        assertEquals("Eccentric + Burnout", WorkoutDetailRules.modeTag("eccentric+burnout"))
        // Not one of the combined modes: raw, as any unknown mode.
        assertEquals("perturbation+spotter", WorkoutDetailRules.modeTag("perturbation+spotter"))
        val existing = mapOf(
            "standard" to null, "eccentric" to "Eccentric", "chains" to "Chains", "spotter" to "Spotter",
            "burnout" to "Burnout", "smart_flex" to "Smart Flex", "chains_eccentric" to "chains_eccentric"
        )
        for ((mode, tag) in existing) assertEquals(tag, WorkoutDetailRules.modeTag(mode), mode)
    }

    @Test
    fun `exercises keep the order first done`() {
        val sets = listOf(set("1", 1.0, 1, "a"), set("2", 1.0, 1, "b"), set("3", 1.0, 1, "a"))
        assertEquals(listOf(listOf("1", "3"), listOf("2")), WorkoutDetailRules.groupByExercise(sets).map { g -> g.map { it.id } })
    }
}
