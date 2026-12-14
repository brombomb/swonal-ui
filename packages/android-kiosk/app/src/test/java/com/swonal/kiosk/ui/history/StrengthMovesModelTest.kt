package com.swonal.kiosk.ui.history

import com.swonal.kiosk.strength.NotScoredReason
import com.swonal.kiosk.strength.StrengthGroup
import com.swonal.kiosk.strength.StrengthMoveScore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StrengthMovesModelTest {

    private fun scored(id: String, name: String?, group: StrengthGroup, points: Int, strengthLb: Double, workouts: Int) =
        StrengthMoveScore(id, name, group, null, points, strengthLb, workouts)

    private fun notScored(id: String, name: String?, reason: NotScoredReason, group: StrengthGroup? = null, workouts: Int = 1) =
        StrengthMoveScore(id, name, group, reason, null, null, workouts)

    @Test
    fun `scored moves group by region in the report's order, not re-sorted`() {
        // Report order (R14): group order, then points desc; names are not alphabetical.
        val moves = listOf(
            scored("fly", "Cable Fly", StrengthGroup.CHEST, 300, 50.0, 2),
            scored("bench", "Bench Press", StrengthGroup.CHEST, 250, 60.0, 5),
            scored("row", "Seated Cable Row", StrengthGroup.BACK, 400, 96.0, 3),
            scored("squat", "Goblet Squat", StrengthGroup.LEGS_SQUAT, 450, 99.0, 1),
            scored("rdl", "Romanian Deadlift", StrengthGroup.LEGS_HINGE, 500, 140.0, 4),
            scored("chop", "Standing Woodchopper", StrengthGroup.CORE, 200, 20.0, 2),
            notScored("pushup", "Push-Up", NotScoredReason.BODYWEIGHT, StrengthGroup.CHEST)
        )
        val section = StrengthMovesModel.section(moves, "LB")
        assertEquals(listOf("Upper body", "Lower body", "Core"), section.regions.map { it.heading })
        assertEquals(listOf("Cable Fly", "Bench Press", "Seated Cable Row"), section.regions[0].moves.map { it.name })
        assertEquals(listOf("Goblet Squat", "Romanian Deadlift"), section.regions[1].moves.map { it.name })
        assertEquals(listOf("Standing Woodchopper"), section.regions[2].moves.map { it.name })
        assertEquals(listOf("300", "250", "400"), section.regions[0].moves.map { it.points })
        // A not-scored move never lands in a region, even when it carries a group.
        assertEquals(listOf("Push-Up"), section.notScored.map { it.name })
    }

    @Test
    fun `the given order is kept even when it isn't the engine's sort`() {
        // Out of R14 order on purpose (fewer points first, Back before Chest): re-sorting by group, points or
        // name would change it, so this pins that the section only groups by region.
        val moves = listOf(
            scored("bench", "Bench Press", StrengthGroup.CHEST, 250, 60.0, 5),
            scored("row", "Seated Cable Row", StrengthGroup.BACK, 400, 96.0, 3),
            scored("fly", "Cable Fly", StrengthGroup.CHEST, 300, 50.0, 2),
            scored("curl", "Bicep Curl", StrengthGroup.ARMS, 100, 26.0, 1),
            scored("arnold", "Arnold Press", StrengthGroup.SHOULDERS, 90, 14.4, 1)
        )
        assertEquals(
            listOf("Bench Press", "Seated Cable Row", "Cable Fly", "Bicep Curl", "Arnold Press"),
            StrengthMovesModel.section(moves, "LB").regions.single().moves.map { it.name }
        )
    }

    @Test
    fun `regions without a scored move are left out`() {
        val section = StrengthMovesModel.section(listOf(scored("chop", "Rotational Chop", StrengthGroup.CORE, 120, 12.0, 1)), "LB")
        assertEquals(listOf("Core"), section.regions.map { it.heading })
    }

    @Test
    fun `strength and workouts in pounds`() {
        val line = StrengthMovesModel.section(listOf(scored("b", "Bench Press", StrengthGroup.CHEST, 593, 142.34, 1)), "LB")
            .regions.single().moves.single()
        assertEquals("593", line.points)
        assertEquals("Est. 1RM 142.3 lb · 1 workout", line.detail)
        assertEquals("Bench Press, 593 points, estimated 1RM 142.3 lb, 1 workout", line.description)
    }

    @Test
    fun `strength in kilograms uses the app's half-kilo display rounding`() {
        // 100 lb = 45.36 kg, shown in 0.5 kg steps as everywhere else in History.
        val line = StrengthMovesModel.section(listOf(scored("b", "Bench Press", StrengthGroup.CHEST, 417, 100.0, 4)), "KG")
            .regions.single().moves.single()
        assertEquals("Est. 1RM 45.5 kg · 4 workouts", line.detail)
        assertEquals("Bench Press, 417 points, estimated 1RM 45.5 kg, 4 workouts", line.description)
    }

    @Test
    fun `every not-scored reason has its text, in the report's order`() {
        val moves = listOf(
            notScored("a", "Push-Up", NotScoredReason.BODYWEIGHT),
            notScored("b", "Treadmill Lunge", NotScoredReason.OFF_TONAL),
            notScored("c", "Plank Hold", NotScoredReason.TIMED),
            notScored("d", "Burpee Row", NotScoredReason.OTHER_GROUP),
            notScored("e", "Banded Curl", NotScoredReason.NO_WEIGHT, StrengthGroup.ARMS),
            notScored("f", "Old Move", NotScoredReason.UNKNOWN_EXERCISE)
        )
        val section = StrengthMovesModel.section(moves, "LB")
        assertTrue(section.regions.isEmpty())
        assertEquals(
            listOf(
                "Bodyweight move",
                "Done off the Tonal",
                "Timed move",
                "Custom move without a standard muscle group",
                "No weighted sets yet",
                "Exercise no longer in the library"
            ),
            section.notScored.map { it.reason }
        )
        assertEquals(listOf("Push-Up", "Treadmill Lunge", "Plank Hold", "Burpee Row", "Banded Curl", "Old Move"), section.notScored.map { it.name })
        assertEquals("Push-Up, not scored: Bodyweight move", section.notScored[0].description)
        // Every reason is covered above.
        assertEquals(NotScoredReason.entries.toSet(), moves.mapNotNull { it.notScored }.toSet())
    }

    @Test
    fun `a missing or blank name shows as Unknown exercise`() {
        val section = StrengthMovesModel.section(
            listOf(
                scored("x", null, StrengthGroup.BACK, 100, 24.0, 2),
                notScored("y", null, NotScoredReason.UNKNOWN_EXERCISE),
                notScored("z", "  ", NotScoredReason.BODYWEIGHT)
            ),
            "LB"
        )
        assertEquals("Unknown exercise", section.regions.single().moves.single().name)
        assertEquals("Unknown exercise, 100 points, estimated 1RM 24 lb, 2 workouts", section.regions.single().moves.single().description)
        assertEquals(listOf("Unknown exercise", "Unknown exercise"), section.notScored.map { it.name })
        assertEquals("Unknown exercise, not scored: Exercise no longer in the library", section.notScored[0].description)
    }

    @Test
    fun `an empty report has no moves to list`() {
        val section = StrengthMovesModel.section(emptyList(), "LB")
        assertTrue(section.regions.isEmpty())
        assertTrue(section.notScored.isEmpty())
    }

    @Test
    fun `how it works says Strength Score, names the regions and the 3-workout window`() {
        val lines = StrengthMovesModel.HOW_IT_WORKS
        assertTrue(lines.size in 3..5)
        assertEquals(
            "Your Strength Score is the average of the parts you train (Upper body, Lower body and Core). " +
                "Parts you haven't trained don't count yet.",
            lines[0]
        )
        assertEquals("Each move counts its best estimated 1RM from its last 3 workouts with a weighted set.", lines[1])
        assertEquals("Bodyweight, timed, off-Tonal and \"Full Body\" moves don't count.", lines[2])
        assertTrue(lines.last().startsWith("It's just for fun"))
        assertTrue(StrengthMovesModel.TITLE.contains("Strength Score"))
    }

    @Test
    fun `a single point reads as one point`() {
        val line = StrengthMovesModel.section(listOf(scored("k", "Kickback", StrengthGroup.ARMS, 1, 0.1, 1)), "LB")
            .regions.single().moves.single()
        assertEquals("1", line.points)
        assertEquals("Kickback, 1 point, estimated 1RM 0.1 lb, 1 workout", line.description)
        assertEquals("512 points", StrengthMovesModel.pointsText(512))
    }

    @Test
    fun `workouts are counted in words`() {
        assertEquals("1 workout", StrengthMovesModel.workoutsText(1))
        assertEquals("0 workouts", StrengthMovesModel.workoutsText(0))
        assertEquals("12 workouts", StrengthMovesModel.workoutsText(12))
    }
}
