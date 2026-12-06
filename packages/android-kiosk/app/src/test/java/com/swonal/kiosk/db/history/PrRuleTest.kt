package com.swonal.kiosk.db.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PrRuleTest {
    private fun kind(best: PrRule.Best?, weightLb: Double, reps: Int) = PrRule.evaluate(best, weightLb, reps).kind

    private val best = PrRule.Best(100.0, 5)

    @Test
    fun `first counted set is a first, not a pr`() {
        val outcome = PrRule.evaluate(null, 80.0, 8)
        assertEquals(PrLog.KIND_FIRST, outcome.kind)
        assertNull(outcome.previous)
    }

    @Test
    fun `a set with no reps never counts`() {
        assertNull(kind(null, 80.0, 0))
        assertNull(kind(best, 150.0, 0))
    }

    @Test
    fun `heavier is a pr whatever the reps`() {
        val outcome = PrRule.evaluate(best, 102.5, 1)
        assertEquals(PrLog.KIND_PR, outcome.kind)
        assertEquals(best, outcome.previous)
    }

    @Test
    fun `same top weight needs more reps`() {
        assertEquals(PrLog.KIND_PR, kind(best, 100.0, 6))
        assertNull(kind(best, 100.0, 5))
        assertNull(kind(best, 100.0, 4))
    }

    @Test
    fun `lighter is never a pr even for many more reps`() {
        assertNull(kind(best, 95.0, 20))
    }

    @Test
    fun `bodyweight compares reps only`() {
        val bw = PrRule.Best(0.0, 12)
        assertEquals(PrLog.KIND_FIRST, kind(null, 0.0, 10))
        assertEquals(PrLog.KIND_PR, kind(bw, 0.0, 13))
        assertNull(kind(bw, 0.0, 12))
    }

    @Test
    fun `a bodyweight exercise ignores the weight its sets carry`() {
        val best = PrRule.Best(100.0, 5)
        assertEquals(PrLog.KIND_PR, PrRule.evaluate(best, 95.0, 20, bodyweight = true).kind)
        assertNull(PrRule.evaluate(best, 110.0, 5, bodyweight = true).kind)
        assertNull(PrRule.evaluate(best, 110.0, 0, bodyweight = true).kind)
        assertEquals(PrLog.KIND_FIRST, PrRule.evaluate(null, 5.0, 15, bodyweight = true).kind)
    }

    @Test
    fun `floating point noise is not heavier`() {
        assertNull(kind(PrRule.Best(52.5, 5), 52.5 + 1e-9, 5))
    }
}
