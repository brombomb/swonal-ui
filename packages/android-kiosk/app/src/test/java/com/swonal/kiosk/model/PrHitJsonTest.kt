package com.swonal.kiosk.model

import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A summary's PRs are saved as JSON (dialog args, saved state): the record each one beat survives, and older saves still load. */
class PrHitJsonTest {

    @Test
    fun `a PR's previous record survives the round trip`() {
        val hits = listOf(
            PrHit("Bench", 186.0, 155.0, 6, userId = "alex", prevWeightLb = 150.0, prevReps = 6),
            PrHit("Pull-up", 0.0, 0.0, 15, userId = "alex", prevWeightLb = 0.0, prevReps = 12)
        )
        assertEquals(hits, SwonalJson.decodeFromString<List<PrHit>>(SwonalJson.encodeToString(hits)))
    }

    @Test
    fun `a PR saved without a previous record loads with none`() {
        val older = """[{"exerciseName":"Bench","oneRepMaxEst":186.0,"weightLb":155.0,"reps":6,"userId":"alex"}]"""
        assertEquals(listOf(PrHit("Bench", 186.0, 155.0, 6, userId = "alex")), SwonalJson.decodeFromString<List<PrHit>>(older))
        val hit = SwonalJson.decodeFromString<List<PrHit>>(older).single()
        assertEquals(null to null, hit.prevWeightLb to hit.prevReps)
    }

    @Test
    fun `a PR with a previous record loads it`() {
        val saved = """[{"exerciseName":"Bench","oneRepMaxEst":186.0,"weightLb":155.0,"reps":6,"userId":"alex","prevWeightLb":150.0,"prevReps":6}]"""
        val hit = SwonalJson.decodeFromString<List<PrHit>>(saved).single()
        assertEquals(150.0 to 6, hit.prevWeightLb to hit.prevReps)
    }
}
