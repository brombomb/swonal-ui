package com.swonal.kiosk.ui.views

import com.swonal.kiosk.model.PrAchievementDto
import com.swonal.kiosk.model.SetLogResponse
import com.swonal.kiosk.model.SwonalJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PrNotificationModelTest {

    @Test
    fun `evaluator returns empty for zero-rep sets`() {
        val result = PrAchievementEvaluator.evaluate(
            weightLb = 100.0,
            repsCompleted = 0,
            priorSets = emptyList()
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun `evaluator marks first-time weighted and bodyweight sets with null previousBest and delta`() {
        val weighted = PrAchievementEvaluator.evaluate(
            weightLb = 50.0,
            repsCompleted = 8,
            priorSets = emptyList()
        )
        assertEquals(1, weighted.size)
        assertEquals(PrNotificationType.ONE_REP_MAX.wireType, weighted[0].type)
        assertTrue(weighted[0].firstTime)
        assertNull(weighted[0].previousBest)
        assertNull(weighted[0].delta)

        val bodyweight = PrAchievementEvaluator.evaluate(
            weightLb = 0.0,
            repsCompleted = 15,
            bodyweight = true,
            priorSets = emptyList()
        )
        assertEquals(1, bodyweight.size)
        assertEquals(PrNotificationType.MAX_REPS.wireType, bodyweight[0].type)
        assertEquals(15.0, bodyweight[0].value)
        assertTrue(bodyweight[0].firstTime)
        assertNull(bodyweight[0].previousBest)
    }

    @Test
    fun `evaluator detects 1RM, max weight, rep PR, and set volume PRs accurately`() {
        val multi = PrAchievementEvaluator.evaluate(
            weightLb = 60.0,
            repsCompleted = 10,
            priorSets = listOf(PriorSetSample(weightLb = 50.0, repsCompleted = 8, volumeLb = 400.0))
        )
        assertEquals(
            listOf("one_rep_max", "max_weight", "max_reps", "set_volume"),
            multi.map { it.type }
        )
        val weightPr = multi.first { it.type == "max_weight" }
        assertEquals(60.0, weightPr.value)
        assertEquals(50.0, weightPr.previousBest)
        assertEquals(10.0, weightPr.delta)
        assertFalse(weightPr.firstTime)

        val repAndVol = PrAchievementEvaluator.evaluate(
            weightLb = 50.0,
            repsCompleted = 12,
            priorSets = listOf(PriorSetSample(weightLb = 50.0, repsCompleted = 10, volumeLb = 500.0))
        )
        assertEquals(
            listOf("one_rep_max", "max_reps", "set_volume"),
            repAndVol.map { it.type }
        )
        val repPr = repAndVol.first { it.type == "max_reps" }
        assertEquals(12.0, repPr.value)
        assertEquals(10.0, repPr.previousBest)
        assertEquals(2.0, repPr.delta)

        val volumeOnly = PrAchievementEvaluator.evaluate(
            weightLb = 65.0,
            repsCompleted = 10,
            priorSets = listOf(
                PriorSetSample(weightLb = 80.0, repsCompleted = 5, volumeLb = 400.0),
                PriorSetSample(weightLb = 40.0, repsCompleted = 15, volumeLb = 600.0)
            )
        )
        assertEquals(listOf("set_volume"), volumeOnly.map { it.type })
        assertEquals(650.0, volumeOnly[0].value)
        assertEquals(600.0, volumeOnly[0].previousBest)
        assertEquals(50.0, volumeOnly[0].delta)
    }

    @Test
    fun `evaluator uses weight-aware comparison for weighted rep PRs and keeps bodyweight rep-only`() {
        val sameWeightMoreReps = PrAchievementEvaluator.evaluate(
            weightLb = 100.0,
            repsCompleted = 6,
            priorSets = listOf(PriorSetSample(weightLb = 100.0, repsCompleted = 5, volumeLb = 500.0))
        )
        assertTrue(sameWeightMoreReps.any { it.type == "max_reps" })
        val repPr = sameWeightMoreReps.first { it.type == "max_reps" }
        assertEquals(6.0, repPr.value)
        assertEquals(5.0, repPr.previousBest)
        assertEquals(1.0, repPr.delta)
        assertFalse(repPr.firstTime)

        val lighterWeightMoreReps = PrAchievementEvaluator.evaluate(
            weightLb = 50.0,
            repsCompleted = 6,
            priorSets = listOf(PriorSetSample(weightLb = 100.0, repsCompleted = 5, volumeLb = 500.0))
        )
        assertTrue(lighterWeightMoreReps.none { it.type == "max_reps" })
        assertTrue(lighterWeightMoreReps.isEmpty())

        val bodyweightMoreReps = PrAchievementEvaluator.evaluate(
            weightLb = 0.0,
            repsCompleted = 16,
            bodyweight = true,
            priorSets = listOf(PriorSetSample(weightLb = 0.0, repsCompleted = 15, volumeLb = 0.0))
        )
        assertEquals(1, bodyweightMoreReps.size)
        assertEquals("max_reps", bodyweightMoreReps[0].type)
        assertEquals(16.0, bodyweightMoreReps[0].value)
        assertEquals(15.0, bodyweightMoreReps[0].previousBest)
        assertEquals(1.0, bodyweightMoreReps[0].delta)
        assertFalse(bodyweightMoreReps[0].firstTime)
    }

    @Test
    fun `evaluator uses storedFallback when no prior sets exist`() {
        val result = PrAchievementEvaluator.evaluate(
            weightLb = 55.0,
            repsCompleted = 1,
            priorSets = emptyList(),
            storedFallback = StoredPrFallback(maxWeightLb = 50.0, oneRepMaxEst = 50.0)
        )
        assertEquals(listOf("one_rep_max", "max_weight"), result.map { it.type })
        assertFalse(result[0].firstTime)
        assertEquals(5.0, result[0].delta)
    }

    @Test
    fun `formatter renders delta PR, first-time record, multiple PR types, KG, and bar totals`() {
        val deltaItem = PrNotificationFormatter.format(
            id = "set-1",
            exerciseName = "Bench Press",
            achievements = listOf(
                PrAchievementDto(
                    type = "max_weight",
                    value = 140.0,
                    previousBest = 135.0,
                    delta = 5.0,
                    unit = "lb",
                    firstTime = false
                )
            ),
            unit = "LB"
        )
        assertNotNull(deltaItem)
        assertEquals("MAX WEIGHT PR", deltaItem!!.badgeText)
        assertEquals("Bench Press", deltaItem.exerciseName)
        assertEquals("140 lb", deltaItem.valueText)
        assertEquals("NEW PR \u00B7 +5 lb", deltaItem.deltaText)
        assertEquals("Prev 135 lb", deltaItem.previousBestText)
        assertTrue(deltaItem.secondaryBadges.isEmpty())

        val firstItem = PrNotificationFormatter.format(
            id = "set-first",
            exerciseName = "Bicep Curl",
            achievements = listOf(
                PrAchievementDto(
                    type = "one_rep_max",
                    value = 45.0,
                    previousBest = null,
                    delta = null,
                    unit = "lb",
                    firstTime = true
                )
            ),
            unit = "LB"
        )
        assertNotNull(firstItem)
        assertEquals("FIRST RECORD", firstItem!!.deltaText)
        assertNull(firstItem.previousBestText)
        assertTrue(firstItem.firstTime)

        val multiBar = PrNotificationFormatter.format(
            id = "set-multi",
            exerciseName = "Barbell Squat",
            achievements = listOf(
                PrAchievementDto("set_volume", 1200.0, 1000.0, 200.0, "lb", false),
                PrAchievementDto("max_weight", 120.0, 110.0, 10.0, "lb", false),
                PrAchievementDto("one_rep_max", 160.0, 146.5, 13.5, "lb", false)
            ),
            unit = "LB",
            barMove = true,
            lifterName = "Sam"
        )
        assertNotNull(multiBar)
        assertEquals(PrNotificationType.ONE_REP_MAX, multiBar!!.type)
        assertEquals("1RM PR", multiBar.badgeText)
        assertEquals(listOf("WEIGHT", "VOLUME"), multiBar.secondaryBadges)
        assertEquals("320 lb total", multiBar.valueText)
        assertEquals("NEW PR \u00B7 +27 lb total", multiBar.deltaText)
        assertEquals("Prev 293 lb total", multiBar.previousBestText)
        assertEquals("Sam", multiBar.lifterName)

        val kgItem = PrNotificationFormatter.format(
            id = "set-kg",
            exerciseName = "Overhead Press",
            achievements = listOf(
                PrAchievementDto("max_weight", 100.0, 90.0, 10.0, "lb", false)
            ),
            unit = "KG"
        )
        assertNotNull(kgItem)
        assertEquals("45.5 kg", kgItem!!.valueText)
        assertEquals("NEW PR \u00B7 +4.5 kg", kgItem.deltaText)
        assertEquals("Prev 41 kg", kgItem.previousBestText)

        val repItem = PrNotificationFormatter.format(
            id = "set-rep",
            exerciseName = "Pull-Up",
            achievements = listOf(
                PrAchievementDto("max_reps", 14.0, 11.0, 3.0, "reps", false)
            ),
            unit = "KG"
        )
        assertNotNull(repItem)
        assertEquals("REP PR", repItem!!.badgeText)
        assertEquals("14 reps", repItem.valueText)
        assertEquals("NEW PR \u00B7 +3 reps", repItem.deltaText)
        assertEquals("Prev 11 reps", repItem.previousBestText)

        val unknownHistoryItem = PrNotificationFormatter.format(
            id = "set-unknown",
            exerciseName = "Bench Press",
            achievements = listOf(
                PrAchievementDto("max_weight", 80.0, null, null, "lb", false)
            ),
            unit = "LB"
        )
        assertNotNull(unknownHistoryItem)
        assertEquals("NEW PR", unknownHistoryItem!!.deltaText)
        assertNull(unknownHistoryItem.previousBestText)
    }

    @Test
    fun `queue handles FIFO ordering, ID deduplication, dismiss promotion, and clearAll`() {
        val first = PrNotificationFormatter.format(
            id = "set-1",
            exerciseName = "Bench Press",
            achievements = listOf(PrAchievementDto("max_weight", 100.0, 95.0, 5.0, "lb", false)),
            unit = "LB"
        )!!
        val second = PrNotificationFormatter.format(
            id = "set-2",
            exerciseName = "Lat Pulldown",
            achievements = listOf(PrAchievementDto("set_volume", 800.0, 700.0, 100.0, "lb", false)),
            unit = "LB"
        )!!

        val queue = PrNotificationQueue()
        assertTrue(queue.enqueue(first))
        assertEquals("set-1", queue.active?.id)
        assertEquals(0, queue.queuedCount)

        // Duplicate ID is ignored.
        assertFalse(queue.enqueue(first))
        assertEquals(0, queue.queuedCount)

        // Second PR queues FIFO behind active.
        assertFalse(queue.enqueue(second))
        assertEquals("set-1", queue.active?.id)
        assertEquals(1, queue.queuedCount)

        // Dismiss promotes second.
        val promoted = queue.dismissCurrent()
        assertEquals("set-2", promoted?.id)
        assertEquals("set-2", queue.active?.id)
        assertEquals(0, queue.queuedCount)

        // Dismiss empties queue.
        assertNull(queue.dismissCurrent())
        assertNull(queue.active)

        // ClearAll empties active & pending while preserving deduplication.
        val third = first.copy(id = "set-3")
        val fourth = second.copy(id = "set-4")
        assertTrue(queue.enqueue(third))
        assertFalse(queue.enqueue(fourth))
        queue.clearAll()
        assertNull(queue.active)
        assertEquals(0, queue.queuedCount)
        assertFalse(queue.enqueue(third))
        assertNull(queue.active)
    }

    @Test
    fun `resolveAchievements treats explicit empty prAchievements as authoritative and only falls back when null`() {
        val explicitEmpty = PrNotificationFormatter.resolveAchievements(
            prAchievements = emptyList(),
            newPr = true,
            firstTime = true,
            weightLb = 100.0,
            repsCompleted = 8,
            previousBestWeightLb = 90.0,
            previousBestReps = 8
        )
        assertTrue(explicitEmpty.isEmpty())

        val legacyOmitted = PrNotificationFormatter.resolveAchievements(
            prAchievements = null,
            newPr = true,
            firstTime = false,
            weightLb = 80.0,
            repsCompleted = 2,
            previousBestWeightLb = 75.0,
            previousBestReps = 20
        )
        assertEquals(listOf("max_weight"), legacyOmitted.map { it.type })
        assertEquals(80.0, legacyOmitted[0].value)
        assertEquals(75.0, legacyOmitted[0].previousBest)
        assertEquals(5.0, legacyOmitted[0].delta)
        assertFalse(legacyOmitted[0].firstTime)

        val unknownHistory = PrNotificationFormatter.resolveAchievements(
            prAchievements = null,
            newPr = true,
            firstTime = false,
            weightLb = 80.0,
            repsCompleted = 2,
            previousBestWeightLb = null,
            previousBestReps = null
        )
        assertEquals(1, unknownHistory.size)
        assertFalse(unknownHistory[0].firstTime)
        assertNull(unknownHistory[0].previousBest)

        val baseSetJson = """"setLog":{"id":"s1","sessionId":"sess1","exerciseId":"ex1","setNumber":1,"weightLb":100.0,"repsCompleted":8,"volumeLb":800.0,"timestamp":"2026-01-01T00:00:00Z"}"""
        val decodedExplicitEmpty = SwonalJson.decodeFromString(
            SetLogResponse.serializer(),
            """{$baseSetJson,"newPr":true,"prAchievements":[]}"""
        )
        assertNotNull(decodedExplicitEmpty.prAchievements)
        assertTrue(decodedExplicitEmpty.prAchievements!!.isEmpty())
        assertTrue(
            PrNotificationFormatter.resolveAchievements(
                prAchievements = decodedExplicitEmpty.prAchievements,
                newPr = decodedExplicitEmpty.newPr,
                firstTime = decodedExplicitEmpty.firstTime,
                weightLb = decodedExplicitEmpty.setLog.weightLb,
                repsCompleted = decodedExplicitEmpty.setLog.repsCompleted
            ).isEmpty()
        )

        val decodedLegacyOmitted = SwonalJson.decodeFromString(
            SetLogResponse.serializer(),
            """{$baseSetJson,"newPr":true}"""
        )
        assertNull(decodedLegacyOmitted.prAchievements)
        assertEquals(
            1,
            PrNotificationFormatter.resolveAchievements(
                prAchievements = decodedLegacyOmitted.prAchievements,
                newPr = decodedLegacyOmitted.newPr,
                firstTime = decodedLegacyOmitted.firstTime,
                weightLb = decodedLegacyOmitted.setLog.weightLb,
                repsCompleted = decodedLegacyOmitted.setLog.repsCompleted
            ).size
        )
    }
}
