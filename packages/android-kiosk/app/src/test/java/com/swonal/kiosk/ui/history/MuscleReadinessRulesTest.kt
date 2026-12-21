package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.MuscleReadiness
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MuscleReadinessRulesTest {
    private fun m(g: String, e: Double, weighted: Double = e) = MuscleReadiness.Muscle(g, weighted, e, e, 0L, 0)

    @Test
    fun loadThresholds() {
        val rules = MuscleReadinessRules
        assertEquals(MuscleReadinessRules.Load.EMPTY, rules.load(null))
        assertEquals(MuscleReadinessRules.Load.HIGH, rules.load(m("Pecs", 3.0)))
        assertEquals(MuscleReadinessRules.Load.MID, rules.load(m("Pecs", 1.0)))
        assertEquals(MuscleReadinessRules.Load.LOW, rules.load(m("Pecs", 0.5)))
    }

    @Test
    fun rankedDropsUnloadedAndSortsHeaviestFirst() {
        val ranked = MuscleReadinessRules.ranked(listOf(m("Quads", 1.0), m("Lats", 0.0), m("Pecs", 4.0), m("Abs", 1.0)))
        assertEquals(listOf("Pecs", "Abs", "Quads"), ranked.map { it.group })
    }

    @Test
    fun statsSummariseTheWeek() {
        val stats = MuscleReadinessRules.stats(listOf(m("Pecs", 2.0, 10.5), m("Lats", 0.0, 4.0)), "1,000 lb")
        assertEquals("1 groups", stats[0].value)
        assertEquals("14.5", stats[1].value)
        assertEquals("1,000 lb", stats[2].value)
        assertEquals("Pecs", stats[3].value)
        assertEquals("10.5 weighted sets", stats[3].detail)
        assertEquals("—", MuscleReadinessRules.stats(emptyList(), "0 lb")[3].value)
    }

    @Test
    fun insightPrefersTheLightestMainGroup() {
        val i = MuscleReadinessRules.insight(listOf(m("Pecs", 4.0), m("Biceps", 0.8), m("Quads", 0.4)))
        assertEquals("Consider quads", i.title)
        assertEquals("Quads", i.reviewGroup)
        assertTrue(i.body.startsWith("Pecs has higher recent load."))
        assertNull(MuscleReadinessRules.insight(listOf(m("Pecs", 2.0))).reviewGroup)
        assertEquals("No recent muscle load", MuscleReadinessRules.insight(emptyList()).title)
    }

    @Test
    fun namesAndNumbers() {
        assertEquals("Legs · Posterior", MuscleReadinessRules.regionName("Legs / Posterior"))
        assertEquals("12", MuscleReadinessRules.number(12.0))
        assertEquals("12.5", MuscleReadinessRules.number(12.5))
        assertTrue("Pecs" in MuscleReadinessRules.ANATOMICAL_GROUPS)
    }
}
