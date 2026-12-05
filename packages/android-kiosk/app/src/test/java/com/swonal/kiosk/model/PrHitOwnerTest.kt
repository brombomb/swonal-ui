package com.swonal.kiosk.model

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
}
