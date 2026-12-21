package com.swonal.kiosk.strength

import com.swonal.kiosk.db.CatalogExercise
import com.swonal.kiosk.db.ExerciseCatalogTest
import com.swonal.kiosk.db.history.HistoryRules
import com.swonal.kiosk.model.Units
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The move map pinned to packages/catalog/exercises.json, and [StrengthMoves.classify] (docs/history-design.md §15). */
class StrengthMovesTest {

    companion object {
        private const val PUSH_UP = "push-up"

        private val CATALOG_REGION = mapOf(
            "Chest" to StrengthRegion.UPPER, "Back" to StrengthRegion.UPPER, "Shoulders" to StrengthRegion.UPPER,
            "Arms" to StrengthRegion.UPPER, "Legs" to StrengthRegion.LOWER, "Legs / Posterior" to StrengthRegion.LOWER,
            "Core" to StrengthRegion.CORE
        )

        fun catalog(): List<CatalogExercise> = ExerciseCatalogTest.catalog()

        fun CatalogExercise.toStrength() =
            StrengthExercise(id, name, key, muscleGroup, accessory, place, sides, tracking)

        fun custom(
            group: String?, key: String? = null, accessory: String? = "HANDLES", place: String? = "tonal",
            tracking: String? = "reps"
        ) = StrengthExercise("x", "Custom", key, group, accessory, place, "together", tracking)
    }

    @Test
    fun `every rep-tracked cable move has a strength type`() {
        val keys = catalog().filter { it.place == "tonal" && it.tracking == "reps" }.map { it.key }.toSet()
        assertEquals(192, keys.size)
        assertEquals(keys, StrengthMoves.TYPES.keys)
    }

    @Test
    fun `each move's type is in the region of its catalog muscle group`() {
        for (e in catalog()) {
            val type = StrengthMoves.TYPES[e.key] ?: continue
            assertEquals(CATALOG_REGION.getValue(e.muscleGroup), type.region, e.key)
        }
    }

    @Test
    fun `the catalog classifies as 96 upper, 65 lower and 31 core exercises for scoring`() {
        val classes = catalog().associate { it.key to StrengthMoves.classify(it.toStrength()) }
        val regions = classes.values.filterIsInstance<StrengthClass.Scored>().groupingBy { it.group.region }.eachCount()
        assertEquals(mapOf(StrengthRegion.UPPER to 96, StrengthRegion.LOWER to 65, StrengthRegion.CORE to 31), regions)
        assertEquals(StrengthClass.NotScored(NotScoredReason.BODYWEIGHT), classes[PUSH_UP])
        for (e in catalog()) {
            val key = e.key
            val cls = classes.getValue(key)
            if (e.place == "off-tonal" || e.tracking == "time") {
                val reason = if (e.place == "off-tonal") NotScoredReason.BODYWEIGHT else NotScoredReason.TIMED
                assertEquals(StrengthClass.NotScored(reason), cls, key)
                continue
            }
            assertEquals(StrengthMoves.TYPES[key], (cls as StrengthClass.Scored).type, key)
        }
    }

    @Test
    fun `catalog moves land in History's display group`() {
        for (e in catalog()) {
            val cls = StrengthMoves.classify(e.toStrength()) as? StrengthClass.Scored ?: continue
            assertEquals(HistoryRules.displayMuscleGroup(e.muscleGroup), cls.group.label, e.key)
        }
    }

    @Test
    fun `types keep the design's baselines and compound flags`() {
        val expected = mapOf(
            "HORIZONTAL_PRESS" to "UPPER 120 c", "HORIZONTAL_PRESS_SINGLE" to "UPPER 60 c", "CHEST_FLY" to "UPPER 55",
            "CHEST_FLY_SINGLE" to "UPPER 28", "VERTICAL_PULL" to "UPPER 130 c", "VERTICAL_PULL_SINGLE" to "UPPER 65 c",
            "ROW" to "UPPER 120 c", "ROW_SINGLE" to "UPPER 60 c", "STRAIGHT_ARM_PULL" to "UPPER 55",
            "STRAIGHT_ARM_PULL_SINGLE" to "UPPER 28", "OVERHEAD_PRESS" to "UPPER 80 c",
            "OVERHEAD_PRESS_SINGLE" to "UPPER 40 c", "SHOULDER_RAISE" to "UPPER 30", "SHOULDER_RAISE_SINGLE" to "UPPER 15",
            "UPRIGHT_ROW" to "UPPER 65 c", "SHRUG" to "UPPER 140", "CURL" to "UPPER 65", "CURL_SINGLE" to "UPPER 33",
            "TRICEPS" to "UPPER 65", "TRICEPS_SINGLE" to "UPPER 33", "KICKBACK" to "UPPER 35", "KICKBACK_SINGLE" to "UPPER 18",
            "GENERIC_CHEST" to "UPPER 90", "GENERIC_BACK" to "UPPER 90", "GENERIC_SHOULDERS" to "UPPER 55",
            "GENERIC_ARMS" to "UPPER 65",
            "SQUAT" to "LOWER 110 c", "SQUAT_SINGLE" to "LOWER 55 c", "SPLIT_SQUAT" to "LOWER 70 c", "HINGE" to "LOWER 140 c",
            "HINGE_SINGLE" to "LOWER 70 c", "HIP_THRUST" to "LOWER 140 c", "PULL_THROUGH" to "LOWER 100 c",
            "SQUAT_PRESS" to "LOWER 60 c", "SQUAT_ROW" to "LOWER 90 c", "SQUAT_ROW_SINGLE" to "LOWER 45 c",
            "CALF_RAISE" to "LOWER 140", "ANKLE_STRAP" to "LOWER 30", "GENERIC_LEGS_SQUAT" to "LOWER 90",
            "GENERIC_LEGS_HINGE" to "LOWER 120",
            "CORE_CHOP" to "CORE 50", "CORE_ANTI_ROTATION" to "CORE 35", "CORE_CRUNCH" to "CORE 70",
            "CORE_STABILITY" to "CORE 30", "GENERIC_CORE" to "CORE 45"
        )
        val actual = StrengthMoveType.values().associate { t ->
            t.name to "${t.region.name} ${t.baselineLb.toInt()}${if (t.compound) " c" else ""}"
        }
        assertEquals(expected, actual)
        assertTrue(StrengthMoveType.values().all { it.baselineLb == it.baselineLb.toInt().toDouble() })
    }

    @Test
    fun `the machine max reaches 1000 points on every type`() {
        val best = Units.estimateEpley1Rm(Units.MAX_WEIGHT_LB, StrengthEngine.MAX_COUNTED_REPS)
        for (t in StrengthMoveType.values()) {
            assertTrue(StrengthEngine.POINTS_AT_BASELINE * best / t.baselineLb >= 1000.0, t.name)
        }
    }

    @Test
    fun `custom groups score as their group's generic type in any case or spacing`() {
        val cases = mapOf(
            "chest" to StrengthGroup.CHEST, " CHEST " to StrengthGroup.CHEST, "Back" to StrengthGroup.BACK,
            "shoulders" to StrengthGroup.SHOULDERS, "ARMS" to StrengthGroup.ARMS, "legs" to StrengthGroup.LEGS_SQUAT,
            "Legs / Posterior" to StrengthGroup.LEGS_HINGE, "core" to StrengthGroup.CORE
        )
        for ((text, group) in cases) {
            assertEquals(StrengthClass.Scored(group, StrengthMoves.genericType(group)), StrengthMoves.classify(custom(text)), text)
        }
        assertEquals(
            mapOf(
                StrengthGroup.CHEST to StrengthMoveType.GENERIC_CHEST, StrengthGroup.BACK to StrengthMoveType.GENERIC_BACK,
                StrengthGroup.SHOULDERS to StrengthMoveType.GENERIC_SHOULDERS, StrengthGroup.ARMS to StrengthMoveType.GENERIC_ARMS,
                StrengthGroup.LEGS_SQUAT to StrengthMoveType.GENERIC_LEGS_SQUAT,
                StrengthGroup.LEGS_HINGE to StrengthMoveType.GENERIC_LEGS_HINGE, StrengthGroup.CORE to StrengthMoveType.GENERIC_CORE
            ),
            StrengthGroup.values().associateWith { StrengthMoves.genericType(it) }
        )
        // Each generic type sits in its group's region.
        for (g in StrengthGroup.values()) assertEquals(g.region, StrengthMoves.genericType(g).region, g.name)
    }

    @Test
    fun `Full Body, blank, missing and unknown groups don't count`() {
        for (group in listOf("Full Body", "", "   ", null, "Glutes")) {
            assertEquals(StrengthClass.NotScored(NotScoredReason.OTHER_GROUP), StrengthMoves.classify(custom(group)), "$group")
        }
    }

    @Test
    fun `a catalog key keeps its type within its region and falls back to generic across regions`() {
        // bench-press is HORIZONTAL_PRESS (Upper). Edited to Back it stays a press; edited to Legs it can't be.
        assertEquals(
            StrengthClass.Scored(StrengthGroup.BACK, StrengthMoveType.HORIZONTAL_PRESS),
            StrengthMoves.classify(custom("Back", key = "bench-press"))
        )
        assertEquals(
            StrengthClass.Scored(StrengthGroup.LEGS_SQUAT, StrengthMoveType.GENERIC_LEGS_SQUAT),
            StrengthMoves.classify(custom("Legs", key = "bench-press"))
        )
        // An unknown key scores as its group's generic type.
        assertEquals(
            StrengthClass.Scored(StrengthGroup.CORE, StrengthMoveType.GENERIC_CORE),
            StrengthMoves.classify(custom("Core", key = "not-a-catalog-key"))
        )
    }

    @Test
    fun `alternating is read trimmed and case-insensitively`() {
        val ex = custom("Arms")
        assertTrue(StrengthMoves.isAlternating(ex.copy(sides = " Alternating ")))
        assertFalse(StrengthMoves.isAlternating(ex))
        assertFalse(StrengthMoves.isAlternating(ex.copy(sides = null)))
        assertFalse(StrengthMoves.isAlternating(null))
    }

    @Test
    fun `not-scored reasons, first match wins`() {
        assertEquals(StrengthClass.NotScored(NotScoredReason.UNKNOWN_EXERCISE), StrengthMoves.classify(null))
        assertEquals(
            StrengthClass.NotScored(NotScoredReason.BODYWEIGHT),
            StrengthMoves.classify(custom("Chest", accessory = " bodyweight ", place = "off-tonal", tracking = "time"))
        )
        assertEquals(
            StrengthClass.NotScored(NotScoredReason.OFF_TONAL),
            StrengthMoves.classify(custom("Chest", place = " Off-Tonal ", tracking = "time"))
        )
        assertEquals(
            StrengthClass.NotScored(NotScoredReason.TIMED),
            StrengthMoves.classify(custom("Full Body", tracking = " TIME "))
        )
        // Unset place and tracking (older rows) are on Tonal and by reps.
        assertEquals(
            StrengthClass.Scored(StrengthGroup.CHEST, StrengthMoveType.GENERIC_CHEST),
            StrengthMoves.classify(custom("Chest", accessory = null, place = null, tracking = null))
        )
    }
}
