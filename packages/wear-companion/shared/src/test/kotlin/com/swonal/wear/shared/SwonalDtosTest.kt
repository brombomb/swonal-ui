package com.swonal.wear.shared

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SwonalDtosTest {

    @Test
    fun `SwonalPersonalRecord decodes canonical kiosk and server fields`() {
        val raw = """
            {
              "id": "pr-1",
              "userId": "u-1",
              "exerciseId": "ex-1",
              "oneRepMaxEst": 165.5,
              "maxWeightLb": 140.0,
              "updatedAt": "2026-12-15T00:00:00Z",
              "exercise": { "id": "ex-1", "name": "Bench Press", "muscleGroup": "Chest" }
            }
        """.trimIndent()
        val pr = SwonalWearJson.decodeFromString(SwonalPersonalRecord.serializer(), raw)
        assertEquals(165.5, pr.resolved1Rm)
        assertEquals(140.0, pr.maxWeightLb)
        assertEquals("Bench Press", pr.resolvedExerciseName)
        assertEquals("2026-12-15T00:00:00Z", pr.updatedAt)
    }

    @Test
    fun `SwonalUserSummary decodes accentColor alongside avatarColor`() {
        val raw = """
            {
              "id": "u-1",
              "name": "Rob",
              "avatarColor": "#3B82F6",
              "accentColor": "#00F0FF",
              "weightUnit": "LB"
            }
        """.trimIndent()
        val user = SwonalWearJson.decodeFromString(SwonalUserSummary.serializer(), raw)
        assertEquals("#00F0FF", user.accentColor)
        assertEquals("#3B82F6", user.avatarColor)
    }
}
