package com.swonal.kiosk.model

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Per-side steps: each set of a one-side move runs as Side 1, then Side 2. The expansion is checked
 * against packages/catalog/fixtures/per-side-steps.json, which server-app's tests check its web and
 * server flatteners against too, so the three can't drift apart.
 */
class PerSideStepsTest {

    private val fixture: JsonObject by lazy {
        // Unit tests run in packages/android-kiosk/app.
        val file = listOf("../../catalog/fixtures/per-side-steps.json", "../catalog/fixtures/per-side-steps.json")
            .map { File(it) }
            .firstOrNull { it.isFile }
            ?: error("per-side-steps.json not found from ${File(".").absolutePath}")
        SwonalJson.parseToJsonElement(file.readText()).jsonObject
    }

    private fun lookup(): (String) -> Boolean {
        val exercises = fixture.getValue("exercises").jsonArray.map { e ->
            val o = e.jsonObject
            val unilateral = o["unilateral"]?.jsonPrimitive?.content == "true"
            Exercise(
                id = o.getValue("id").jsonPrimitive.content,
                name = o.getValue("id").jsonPrimitive.content,
                muscleGroup = "Core",
                unilateral = unilateral,
                sides = ExerciseFields.effectiveSides(o["sides"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull, unilateral)
            )
        }
        return Units.oneSideLookup(exercises)
    }

    @Test
    fun `the switch pause is the shared value`() {
        assertEquals(fixture.getValue("switchSidesRestSeconds").jsonPrimitive.int, Units.SWITCH_SIDES_REST_SECONDS)
    }

    @Test
    fun `every fixture case expands to exactly its steps`() {
        val isOneSide = lookup()
        val cases = fixture.getValue("cases").jsonArray
        assertTrue(cases.size >= 5)
        for (c in cases) {
            val case = c.jsonObject
            val name = case.getValue("name").jsonPrimitive.content
            val blocks = SwonalJson.decodeFromJsonElement(ListSerializer(WorkoutBlock.serializer()), case.getValue("blocks"))
            val actual = Units.flattenTemplateBlocks(blocks, isOneSide).map {
                listOf(it.blockIndex, it.exerciseId, it.setNumber, it.totalSetsInItem, it.side, it.targetReps, it.restSeconds)
            }
            val expected = case.getValue("steps").jsonArray.map { s ->
                val o = s.jsonObject
                listOf(
                    o.getValue("blockIndex").jsonPrimitive.int,
                    o.getValue("exerciseId").jsonPrimitive.content,
                    o.getValue("setNumber").jsonPrimitive.int,
                    o.getValue("totalSetsInItem").jsonPrimitive.int,
                    o.getValue("side").jsonPrimitive.intOrNull,
                    o.getValue("targetReps").jsonPrimitive.int,
                    o.getValue("restSeconds").jsonPrimitive.int
                )
            }
            assertEquals(expected, actual, name)
            // Fields only the kiosk plays, where the case gives them.
            val steps = Units.flattenTemplateBlocks(blocks, isOneSide)
            case.getValue("steps").jsonArray.map { it.jsonObject }.forEachIndexed { i, o ->
                o["targetSeconds"]?.let { assertEquals(it.jsonPrimitive.intOrNull, steps[i].targetSeconds, "$name step $i") }
                o["programLoadPct"]?.let { assertEquals(it.jsonPrimitive.doubleOrNull, steps[i].programLoadPct, "$name step $i") }
                o["note"]?.let { assertEquals(it.jsonPrimitive.contentOrNull, steps[i].note, "$name step $i") }
            }
        }
    }

    @Test
    fun `both sides of a set carry the item's weight, mode and attachment`() {
        val item = WorkoutBlockItem("ex-pallof", sets = 1, targetReps = 10, mode = "eccentric", modifierPct = 20,
            targetWeightLb = 22.5, accessory = "HANDLES", autoWeight = true, perSide = true)
        val (one, two) = Units.flattenTemplateBlocks(listOf(WorkoutBlock(items = listOf(item))))
        assertEquals(one.copy(side = 2, restSeconds = 60), two)
        assertEquals(listOf(22.5, "eccentric", 20, "HANDLES", true), listOf(one.targetWeightLb, one.mode, one.modifierPct, one.accessory, one.autoWeight))
        assertTrue(PerSide.isSideSwitch(one, two))
        assertFalse(PerSide.isSideSwitch(two, one))
    }

    @Test
    fun `without a sides lookup only an explicit perSide splits a set`() {
        val blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-pallof", sets = 2))))
        assertEquals(2, Units.flattenTemplateBlocks(blocks).size)
        assertEquals(4, Units.flattenTemplateBlocks(blocks) { it == "ex-pallof" }.size)
    }

    @Test
    fun `perSide is optional on the wire and older routines read as following the exercise`() {
        val old = SwonalJson.decodeFromString(WorkoutBlockItem.serializer(), """{"exerciseId":"ex-1","sets":2}""")
        assertNull(old.perSide)
        val off = SwonalJson.decodeFromString(WorkoutBlockItem.serializer(), """{"exerciseId":"ex-1","perSide":false}""")
        assertEquals(false, off.perSide)
        assertTrue(SwonalJson.encodeToString(WorkoutBlockItem.serializer(), off).contains("\"perSide\":false"))
    }

    @Test
    fun `a side switch is only Side 1 to Side 2 of the same set`() {
        val steps = Units.flattenTemplateBlocks(
            listOf(
                WorkoutBlock(
                    blockType = "SUPERSET",
                    items = listOf(
                        WorkoutBlockItem("ex-pallof", sets = 2, perSide = true),
                        WorkoutBlockItem("ex-pallof", sets = 2, perSide = true)
                    )
                )
            )
        )
        // A1 s1, A1 s2, B1 s1, B1 s2, A2 s1, ...: A1 s2 -> B1 s1 is the next item, not a switch.
        assertEquals(listOf(true, false, true, false, true, false, true), steps.zipWithNext { a, b -> PerSide.isSideSwitch(a, b) })
        assertFalse(PerSide.isSideSwitch(null, steps[1]))
        assertFalse(PerSide.isSideSwitch(steps[0], null))
    }

    @Test
    fun `the set line names the side`() {
        val (one, two) = Units.flattenTemplateBlocks(
            listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-pallof", sets = 2, targetReps = 10, perSide = true))))
        )
        assertEquals("Set 1 of 2 • Side 1 of 2 • Target 10 reps", PerSide.setLine(one))
        assertEquals("Set 1 of 2 • Side 2 of 2 • Target 10 reps", PerSide.setLine(two))
        val plain = Units.flattenTemplateBlocks(listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-row", sets = 3, targetReps = 12)))))[0]
        // Unchanged for any other step.
        assertEquals("Set 1 of 3 • Target 12 reps", PerSide.setLine(plain))
    }

    @Test
    fun `the plan of a set carries its side, and a Free Lift set just the tag's`() {
        val (one, two) = Units.flattenTemplateBlocks(
            listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-pallof", sets = 1, targetReps = 10, targetWeightLb = 20.0, perSide = true))))
        )
        assertEquals(SetPlan(10, 20.0, 0, 1, side = 2), SetPlan.forStep(two, 1, "ex-pallof"))
        assertEquals(1, SetPlan.forLog(one, 0, "ex-pallof", freeLiftSide = 2).side)
        assertEquals(SetPlan(side = 2), SetPlan.forLog(null, 0, "ex-pallof", freeLiftSide = 2))
        assertEquals(SetPlan.NONE, SetPlan.forLog(null, 0, "ex-row", freeLiftSide = null))
        assertEquals(SetPlan.NONE, SetPlan.forLog(null, 0, "ex-pallof", freeLiftSide = 5))
        assertNull(SetPlan(side = 0).sanitized().side)
    }

    @Test
    fun `the Free Lift tag starts at Side 1 per exercise and flips`() {
        val none = FreeLiftSide()
        assertEquals(1, PerSide.freeLiftSide(none, "ex-pallof"))
        val afterSide1 = PerSide.otherSide("ex-pallof", 1)
        assertEquals(2, PerSide.freeLiftSide(afterSide1, "ex-pallof"))
        assertEquals(1, PerSide.freeLiftSide(PerSide.otherSide("ex-pallof", 2), "ex-pallof"))
        // Another exercise starts at Side 1, and coming back to this one doesn't keep a stale side forever:
        // the tag belongs to the exercise it was set on.
        assertEquals(1, PerSide.freeLiftSide(afterSide1, "ex-rdl"))
        assertEquals(1, PerSide.freeLiftSide(afterSide1, null))
        assertEquals("Side 2 ↔", PerSide.freeLiftLabel(2))
    }

    @Test
    fun `the builder pick stores only a change from what the move does`() {
        // One-side move: Both sides (default, null) <-> One side (false).
        assertTrue(PerSide.offersPick(null, oneSideMove = true))
        assertEquals("Both sides", PerSide.pickLabel(null, byDefault = true))
        assertEquals(false, PerSide.togglePick(null, byDefault = true))
        assertEquals("One side", PerSide.pickLabel(false, byDefault = true))
        assertNull(PerSide.togglePick(false, byDefault = true))
        // A together move offers no pick unless it was set to per side, and then turns it off.
        assertFalse(PerSide.offersPick(null, oneSideMove = false))
        assertTrue(PerSide.offersPick(true, oneSideMove = false))
        assertEquals("Both sides", PerSide.pickLabel(true, byDefault = false))
        assertNull(PerSide.togglePick(true, byDefault = false))
    }

    @Test
    fun `the builder pick matches the shared cases`() {
        for (c in fixture.getValue("builderPicks").jsonArray) {
            val case = c.jsonObject
            val name = case.getValue("name").jsonPrimitive.content
            val oneSide = case.getValue("oneSide").jsonPrimitive.content == "true"
            val item = SwonalJson.decodeFromJsonElement(
                WorkoutBlockItem.serializer(),
                JsonObject(
                    case.getValue("item").jsonObject + mapOf(
                        "exerciseId" to JsonPrimitive("x"), "sets" to JsonPrimitive(1), "targetReps" to JsonPrimitive(10)
                    )
                )
            )
            val byDefault = Units.perSideByDefault(item, oneSide)
            assertEquals(case.getValue("offered").jsonPrimitive.content == "true", PerSide.offersPick(item.perSide, oneSide), name)
            assertEquals(
                if (case.getValue("bothSides").jsonPrimitive.content == "true") "Both sides" else "One side",
                PerSide.pickLabel(item.perSide, byDefault), name
            )
            val after = case.getValue("afterTap").jsonPrimitive.content.toBooleanStrictOrNull()
            assertEquals(after, PerSide.togglePick(item.perSide, byDefault), name)
        }
    }

    @Test
    fun `merging the latest sets matches the shared cases, whichever side was lifted first`() {
        for (c in fixture.getValue("overloadSets").jsonArray) {
            val case = c.jsonObject
            val name = case.getValue("name").jsonPrimitive.content
            val rows = case.getValue("newestFirst").jsonArray.mapIndexed { i, r ->
                val o = r.jsonObject
                SetLog(
                    id = "$i", sessionId = "s", userId = "u", exerciseId = "ex", weightLb = 30.0,
                    repsCompleted = o.getValue("reps").jsonPrimitive.int, side = o.getValue("side").jsonPrimitive.content.toIntOrNull()
                )
            }
            val merged = PerSide.mergeSides(rows)
            assertEquals(case.getValue("lastReps").jsonPrimitive.int, merged.first().repsCompleted, name)
            // "Ready" needs the latest set finished; the reps and count rule is the engine's.
            val strong = merged.first().repsCompleted >= 10 ||
                (merged.size >= 2 && merged.take(2).all { it.repsCompleted >= 8 })
            assertEquals(case.getValue("ready").jsonPrimitive.content == "true", strong && PerSide.latestSetFinished(rows), name)
        }
    }

    @Test
    fun `sides left over by skipping steps of a routine are not one set`() {
        fun set(side: Int, number: Int, block: Int?) = SetLog(
            id = "$side-$number", sessionId = "s", userId = "u", exerciseId = "ex", setNumber = number, weightLb = 20.0,
            repsCompleted = 12, blockIndex = block, side = side
        )
        // Set 1's Side 1, then Next twice, then set 2's Side 2.
        val skipped = listOf(set(2, 2, 0), set(1, 1, 0))
        assertEquals(2, PerSide.mergeSides(skipped).size)
        assertEquals(false, PerSide.latestSetFinished(skipped))
        // The same set of another block isn't its other side either.
        assertEquals(false, PerSide.latestSetFinished(listOf(set(2, 1, 1), set(1, 1, 0))))
        // One set's two sides are, and Free Lift keeps pairing by order.
        assertEquals(true, PerSide.latestSetFinished(listOf(set(2, 1, 0), set(1, 1, 0))))
        assertEquals(true, PerSide.latestSetFinished(listOf(set(2, 2, null), set(1, 1, null))))
    }

    @Test
    fun `sets started on Side 2 are numbered as sets`() {
        assertEquals(listOf(1, 1, 2, 2), PerSide.setNumbers(listOf(2, 1, 2, 1)))
    }

    @Test
    fun `the two sides are one set wherever sets are counted or numbered`() {
        assertEquals(3, PerSide.setCount(listOf(1, 2, null, 1)))
        assertEquals(1, PerSide.setCount(listOf(2)))
        assertEquals(0, PerSide.setCount(emptyList()))
        assertEquals(listOf(1, 1, 2, 3, 3, 4), PerSide.setNumbers(listOf(1, 2, null, 1, 2, 2)))
    }

    @Test
    fun `merged sides are one set at the weaker side`() {
        fun set(id: String, side: Int?, reps: Int, lb: Double, session: String = "s") =
            SetLog(id = id, sessionId = session, userId = "u", exerciseId = "ex", weightLb = lb, repsCompleted = reps, side = side)
        val merged = PerSide.mergeSides(listOf(set("d", 2, 12, 30.0), set("c", 1, 6, 35.0), set("b", null, 9, 20.0), set("a", 1, 8, 20.0)))
        assertEquals(listOf(6 to 30.0, 9 to 20.0, 8 to 20.0), merged.map { it.repsCompleted to it.weightLb })
        // Another workout's Side 1 isn't this set's
        assertEquals(2, PerSide.mergeSides(listOf(set("b", 2, 8, 20.0), set("a", 1, 8, 20.0, session = "older"))).size)
    }

    @Test
    fun `a timed side's line shows its seconds`() {
        val item = WorkoutBlockItem("ex-pallof", sets = 1, targetReps = 1, targetSeconds = 40, perSide = true)
        val one = Units.flattenTemplateBlocks(listOf(WorkoutBlock(items = listOf(item))))[0]
        assertEquals("Set 1 of 1 • Side 1 of 2 • Target ${one.targetLabel()}", PerSide.setLine(one))
        assertTrue(one.targetLabel().contains("40"))
    }
}
