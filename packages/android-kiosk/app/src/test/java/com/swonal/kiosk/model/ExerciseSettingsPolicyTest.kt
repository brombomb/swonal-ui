package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExerciseSettingsPolicyTest {

    private val bench = Exercise(id = "bench", name = "Bench Press", muscleGroup = "Chest", accessory = "BAR")
    private val row = Exercise(id = "row", name = "Seated Row", muscleGroup = "Back", accessory = "HANDLES")

    private fun pref(
        weightLb: Double,
        mode: String = "chains",
        pct: Int = 25,
        accessory: String = "ROPE",
        scope: String = ExercisePref.SCOPE_FREE_LIFT
    ) = ExercisePref(
        userId = "u1", exerciseId = bench.id, weightLb = weightLb, mode = mode, modifierPct = pct,
        accessory = accessory, scope = scope
    )

    private fun routinePref(weightLb: Double, reps: Int = 10, accessory: String = "BAR") =
        pref(weightLb, mode = "standard", pct = 0, accessory = accessory, scope = ExercisePref.routineScope(reps))

    // --- A remembered attachment must not keep the bar-tilt cutout off ---

    @Test
    fun `a BAR exercise only restores the BAR automatically`() {
        val handlesOnBench = pref(60.0, accessory = "HANDLES")
        val free = ExerciseSettingsPolicy.forFreeLift(bench, handlesOnBench, fallbackWeightLb = null)
        assertEquals("BAR", free.accessory)
        assertFalse(free.accessoryRemembered)
        // The BAR itself, or any attachment on a non-BAR exercise, is restored
        assertEquals("BAR" to false, ExerciseSettingsPolicy.accessoryFor(bench, "bar"))
        assertEquals("ROPE" to true, ExerciseSettingsPolicy.accessoryFor(row, "ROPE"))
        assertEquals("BAR" to true, ExerciseSettingsPolicy.accessoryFor(row, "BAR"))
        assertEquals("HANDLES" to false, ExerciseSettingsPolicy.accessoryFor(row, null))
        assertEquals(null to false, ExerciseSettingsPolicy.accessoryFor(null, "ROPE"))
    }

    @Test
    fun `ankle straps are a normal non-BAR attachment`() {
        val kickback = Exercise(id = "kick", name = "Glute Kickback", muscleGroup = "Glutes", accessory = AccessoryCatalog.ANKLE_STRAPS)
        // Never restored on a BAR exercise (the bar-tilt cutout needs the BAR)
        assertEquals("BAR" to false, ExerciseSettingsPolicy.accessoryFor(bench, AccessoryCatalog.ANKLE_STRAPS))
        val free = ExerciseSettingsPolicy.forFreeLift(bench, pref(60.0, accessory = AccessoryCatalog.ANKLE_STRAPS), fallbackWeightLb = null)
        assertEquals("BAR", free.accessory)
        // Restored like any other attachment on a non-BAR exercise, and an ankle-straps exercise restores others
        assertEquals(AccessoryCatalog.ANKLE_STRAPS to true, ExerciseSettingsPolicy.accessoryFor(row, AccessoryCatalog.ANKLE_STRAPS))
        assertEquals(AccessoryCatalog.ANKLE_STRAPS to true, ExerciseSettingsPolicy.accessoryFor(row, "ankle straps"))
        assertEquals("HANDLES" to true, ExerciseSettingsPolicy.accessoryFor(kickback, "HANDLES"))
        assertEquals(AccessoryCatalog.ANKLE_STRAPS to false, ExerciseSettingsPolicy.accessoryFor(kickback, null))
        assertEquals(AccessoryCatalog.ANKLE_STRAPS to false, ExerciseSettingsPolicy.accessoryFor(kickback, "Ankle-Straps"))

        val legCircles = Exercise(id = "circles", name = "Pilates Leg Circles", muscleGroup = "Legs", accessory = AccessoryCatalog.PILATES_LOOPS)
        assertEquals("BAR" to false, ExerciseSettingsPolicy.accessoryFor(bench, AccessoryCatalog.PILATES_LOOPS))
        assertEquals(AccessoryCatalog.PILATES_LOOPS to true, ExerciseSettingsPolicy.accessoryFor(row, AccessoryCatalog.PILATES_LOOPS))
        assertEquals(AccessoryCatalog.PILATES_LOOPS to true, ExerciseSettingsPolicy.accessoryFor(row, "pilates loops"))
        assertEquals(AccessoryCatalog.PILATES_LOOPS to true, ExerciseSettingsPolicy.accessoryFor(row, "loops"))
        assertEquals("HANDLES" to true, ExerciseSettingsPolicy.accessoryFor(legCircles, "HANDLES"))
        assertEquals(AccessoryCatalog.PILATES_LOOPS to false, ExerciseSettingsPolicy.accessoryFor(legCircles, null))
        assertEquals(AccessoryCatalog.PILATES_LOOPS to false, ExerciseSettingsPolicy.accessoryFor(legCircles, "Pilates-Loops"))
    }

    @Test
    fun `a remembered routine attachment is restored on non-BAR exercises`() {
        // The attachment row (Free Lift or routine) comes before the catalog on a routine step's exercise
        assertEquals("ROPE", ExerciseSettingsPolicy.resolveAccessory(row.accessory, remembered = "ROPE"))
        // No memory: the catalog attachment
        assertEquals("HANDLES", ExerciseSettingsPolicy.resolveAccessory(row.accessory))
        // Never on a BAR exercise
        assertEquals("BAR", ExerciseSettingsPolicy.resolveAccessory(bench.accessory, remembered = "ROPE"))
    }

    // --- Free Lift ---

    @Test
    fun `free lift restores remembered settings`() {
        val remembered = ExerciseSettingsPolicy.forFreeLift(row, pref(42.0).copy(exerciseId = row.id), fallbackWeightLb = 85.0)
        assertEquals(42.0, remembered.weightLb)
        assertEquals("chains", remembered.mode)
        assertEquals(25, remembered.modifierPct)
        assertEquals("ROPE", remembered.accessory)
        assertTrue(remembered.remembered)
    }

    @Test
    fun `free lift ignores routine memories`() {
        val s = ExerciseSettingsPolicy.forFreeLift(bench, routinePref(110.0), fallbackWeightLb = 85.0)
        assertEquals(85.0, s.weightLb)
        assertFalse(s.remembered)
        // The attachment row is not Free Lift memory either
        val attachment = ExerciseSettingsPolicy.forFreeLift(
            bench, pref(70.0, scope = ExercisePref.SCOPE_ATTACHMENT), fallbackWeightLb = 85.0
        )
        assertEquals(85.0, attachment.weightLb)
        assertFalse(attachment.remembered)
    }

    @Test
    fun `free lift on a new exercise resets load modes but keeps spotter`() {
        listOf("chains", "eccentric", "smart_flex", "CHAINS").forEach { current ->
            val fresh = ExerciseSettingsPolicy.forFreeLift(bench, null, fallbackWeightLb = 85.0, currentMode = current)
            assertEquals("standard", fresh.mode, current)
            assertEquals(0, fresh.modifierPct, current)
        }
        listOf("spotter", "burnout", "standard", null).forEach { current ->
            val kept = ExerciseSettingsPolicy.forFreeLift(bench, null, fallbackWeightLb = 85.0, currentMode = current)
            assertNull(kept.mode, current.toString()) // leave the current mode as is
            assertNull(kept.modifierPct, current.toString())
        }
        val fresh = ExerciseSettingsPolicy.forFreeLift(bench, null, fallbackWeightLb = 85.0, currentMode = "chains")
        assertEquals(85.0, fresh.weightLb)
        assertEquals("BAR", fresh.accessory)
        assertFalse(fresh.remembered)
        // No memory and no suggestion: no weight, but the mode still resets
        val noWeight = ExerciseSettingsPolicy.forFreeLift(bench, null, fallbackWeightLb = null, currentMode = "eccentric")
        assertNull(noWeight.weightLb)
        assertEquals("standard", noWeight.mode)
        assertEquals(0, noWeight.modifierPct)
    }

    @Test
    fun `free lift on a new exercise resets a combined mode's weight mode and keeps its assist`() {
        val expected = mapOf(
            "chains+burnout" to "burnout",
            "eccentric+spotter" to "spotter",
            "smart_flex+burnout" to "burnout",
            "CHAINS+SPOTTER" to "spotter"
        )
        for ((current, reset) in expected) {
            val fresh = ExerciseSettingsPolicy.forFreeLift(bench, null, fallbackWeightLb = 85.0, currentMode = current)
            assertEquals(reset, fresh.mode, current)
            assertEquals(0, fresh.modifierPct, current)
            assertEquals(85.0, fresh.weightLb, current)
            assertFalse(fresh.remembered, current)
        }
        // An experimental or unknown mode is left as it is, as before.
        listOf("chains_eccentric", "perturbation+spotter").forEach { current ->
            val kept = ExerciseSettingsPolicy.forFreeLift(bench, null, fallbackWeightLb = 85.0, currentMode = current)
            assertNull(kept.mode, current)
            assertNull(kept.modifierPct, current)
        }
        // A remembered combined mode restores whole.
        val remembered = ExerciseSettingsPolicy.forFreeLift(
            bench, pref(70.0).copy(mode = "chains+burnout", modifierPct = 40), fallbackWeightLb = 85.0, currentMode = "eccentric+spotter"
        )
        assertEquals("chains+burnout", remembered.mode)
        assertEquals(40, remembered.modifierPct)
    }

    @Test
    fun `the PR-based start is 85 percent rounded to 5 lb`() {
        assertEquals(85.0, ExerciseSettingsPolicy.prBasedStartLb(100.0))
        assertEquals(45.0, ExerciseSettingsPolicy.prBasedStartLb(52.0))
        assertEquals(Units.MAX_WEIGHT_LB, ExerciseSettingsPolicy.prBasedStartLb(9999.0))
    }

    // --- After a set ---

    @Test
    fun `free lift saves the weight as used`() {
        val o = ExerciseSettingsPolicy.afterSet("u1", bench.id, 50.0, "standard", 0, "BAR", 6, routineTargetReps = null)!!
        assertEquals(50.0, o.weightLb)
        assertEquals(6, o.lastReps)
        assertNull(o.lastTargetReps)
        assertEquals(ExercisePref.SCOPE_FREE_LIFT, o.scope)
    }

    @Test
    fun `fixed routine steps remember nothing`() {
        assertNull(ExerciseSettingsPolicy.afterSet("u1", bench.id, 50.0, "standard", 0, "BAR", 6, routineTargetReps = 10))
    }

    @Test
    fun `remembered mode and accessory come from the set`() {
        val o = ExerciseSettingsPolicy.afterSet("u1", bench.id, 50.0, "eccentric", 20, "ROPE", 10, routineTargetReps = null)!!
        assertEquals("eccentric", o.mode)
        assertEquals(20, o.modifierPct)
        assertEquals("ROPE", o.accessory)
    }

    // --- Attachment order: item pick, remembered, lifter default, catalog ---

    private fun resolve(catalog: String, item: String? = null, remembered: String? = null, default: String? = null) =
        ExerciseSettingsPolicy.resolveAccessory(catalog, item, remembered, default)

    @Test
    fun `a routine item's own pick always wins`() {
        assertEquals("ROPE", resolve("HANDLES", item = "ROPE", remembered = "BAR", default = "HANDLES"))
        // An explicit pick is honoured even on a BAR exercise
        assertEquals("HANDLES", resolve("BAR", item = "HANDLES", remembered = "BAR"))
    }

    @Test
    fun `the remembered attachment comes before the lifter's default, then the catalog`() {
        assertEquals("ROPE", resolve("HANDLES", remembered = "ROPE", default = "BAR"))
        assertEquals("BAR", resolve("HANDLES", default = "BAR"))
        assertEquals("HANDLES", resolve("HANDLES"))
        assertEquals("BAR", resolve("BAR"))
    }

    @Test
    fun `a remembered attachment never replaces the BAR on a BAR exercise, a default does`() {
        // Memory: bar-tilt cutout stays on
        assertEquals("BAR", resolve("BAR", remembered = "HANDLES"))
        // ... falls through to the lifter's explicit default, which is honoured
        assertEquals("HANDLES", resolve("BAR", remembered = "ROPE", default = "HANDLES"))
        assertEquals("BAR", resolve("BAR", remembered = "BAR", default = "HANDLES"))
    }

    @Test
    fun `bodyweight, ankle-strap and pilates-loop moves keep their own accessory unless the item picks one`() {
        assertEquals("BODYWEIGHT", resolve("BODYWEIGHT", remembered = "HANDLES", default = "BAR"))
        assertEquals("ANKLE_STRAPS", resolve("ANKLE_STRAPS", remembered = "HANDLES", default = "ROPE"))
        assertEquals("ROPE", resolve("ANKLE_STRAPS", item = "ROPE"))
        assertEquals("PILATES_LOOPS", resolve("PILATES_LOOPS", remembered = "HANDLES", default = "ROPE"))
        assertEquals("ROPE", resolve("PILATES_LOOPS", item = "ROPE"))
    }

    @Test
    fun `an unknown or non-selectable remembered attachment is ignored`() {
        assertEquals("BAR", resolve("HANDLES", remembered = "ANKLE_STRAPS", default = "BAR"))
        assertEquals("BAR", resolve("HANDLES", remembered = "PILATES_LOOPS", default = "BAR"))
        assertEquals("HANDLES", resolve("HANDLES", remembered = "  "))
        assertEquals("HANDLES", resolve("HANDLES", remembered = "KETTLEBELL"))
    }

    @Test
    fun `resolveAccessory with no memory matches Accessories resolve`() {
        listOf("BAR", "HANDLES", "ROPE", "BODYWEIGHT", "ankle straps", "pilates loops", "loops", "kettlebell", "").forEach { catalog ->
            listOf(null, "HANDLES", "BAR", "ROPE", "SANDBAG").forEach { default ->
                assertEquals(
                    Accessories.resolve(catalog, null, default),
                    ExerciseSettingsPolicy.resolveAccessory(catalog, userDefault = default),
                    "$catalog / $default"
                )
            }
        }
    }

    @Test
    fun `the remembered attachment is the last one used, per lifter and exercise`() {
        val key = ExerciseSettingsPolicy::rememberedAccessoryKey
        val prefs = listOf(
            ExercisePref("alex", "bench", 60.0, accessory = "HANDLES"),
            // A routine rep-goal row (an AUTO weight) never counts as the attachment last used
            ExercisePref("alex", "row", 50.0, accessory = "BAR", scope = ExercisePref.routineScope(10)),
            ExercisePref("taylor", "bench", 40.0, accessory = "ROPE"),
            // The attachment memory (any finished set, Free Lift or routine) beats an older Free Lift row
            ExercisePref("taylor", "bench", 40.0, accessory = "BAR", scope = ExercisePref.SCOPE_ATTACHMENT)
        )
        val map = ExerciseSettingsPolicy.rememberedAccessories(prefs)
        assertEquals("HANDLES", map[key("alex", "bench")])
        assertNull(map[key("alex", "row")])
        assertEquals("BAR", map[key("taylor", "bench")])
    }

    @Test
    fun `every finished set leaves an attachment memory row, and only its attachment matters`() {
        val row = ExerciseSettingsPolicy.attachmentAfterSet("alex", "bench", 60.0, "ROPE")!!
        assertEquals(ExercisePref.SCOPE_ATTACHMENT, row.scope)
        assertEquals("ROPE", row.accessory)
        assertNull(ExerciseSettingsPolicy.attachmentAfterSet("alex", "bench", 60.0, " "))
    }
}
