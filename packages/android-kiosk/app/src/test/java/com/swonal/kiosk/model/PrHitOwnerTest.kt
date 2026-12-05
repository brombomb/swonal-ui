package com.swonal.kiosk.model

import com.swonal.kiosk.net.KioskEffect
import com.swonal.kiosk.net.SwonalRepository
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Partner mode: a lifter's published workout lists only the PRs they set. */
class PrHitOwnerTest {
    @Test
    fun `only the lifter's own PR hits count, and an unattributed hit counts as theirs`() {
        val hits = listOf(
            PrHit("Bench", 120.0, 100.0, 5, userId = "alex"),
            PrHit("Squat", 150.0, 130.0, 3, userId = "taylor"),
            PrHit("Row", 90.0, 80.0, 4)
        )
        assertEquals(listOf("Bench", "Row"), hits.ownedBy("alex").map { it.exerciseName })
        assertEquals(listOf("Squat", "Row"), hits.ownedBy("taylor").map { it.exerciseName })
    }

    @Test
    fun `the post-workout summary lists only the owner's PRs`() {
        val hits = listOf(
            PrHit("Bench", 120.0, 100.0, 5, userId = "alex"),
            PrHit("Squat", 150.0, 130.0, 3, userId = "taylor")
        )
        val effect = KioskEffect.ShowWorkoutSummary.forOwner(WorkoutSession(id = "s1", userId = "alex"), hits)
        assertEquals(listOf("Bench"), effect.prHits.map { it.exerciseName })
    }

    @Test
    fun `Home Assistant's workout event counts every PR in the session, like its sets and volume`() {
        val hits = listOf(
            PrHit("Bench", 120.0, 100.0, 5, userId = "alex"),
            PrHit("Squat", 150.0, 130.0, 3, userId = "taylor")
        )
        val payload = SwonalRepository.workoutCompletedHaPayload(WorkoutSession(id = "s1", userId = "alex"), hits)
        assertEquals(2, payload["prCount"]!!.jsonPrimitive.int)
    }
}
