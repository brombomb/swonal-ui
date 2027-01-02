package com.swonal.kiosk.model

import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AccessoriesTest {

    @Test
    fun `routine item pick beats the lifter default, which beats the catalog accessory`() {
        assertEquals("ROPE", Accessories.resolve("BAR", itemAccessory = "ROPE", userDefault = "HANDLES"))
        assertEquals("HANDLES", Accessories.resolve("BAR", itemAccessory = null, userDefault = "HANDLES"))
        assertEquals("BAR", Accessories.resolve("BAR", itemAccessory = null, userDefault = null))
        assertEquals("HANDLES", Accessories.resolve("bar", itemAccessory = "handles"))
    }

    @Test
    fun `bodyweight moves ignore the lifter default but honor an explicit item pick`() {
        assertEquals("BODYWEIGHT", Accessories.resolve("BODYWEIGHT", userDefault = "HANDLES"))
        assertEquals("BAR", Accessories.resolve("BODYWEIGHT", itemAccessory = "BAR", userDefault = "HANDLES"))
    }

    @Test
    fun `ankle-strap and pilates-loop moves ignore the lifter default but honor an explicit item pick`() {
        assertEquals("ANKLE_STRAPS", Accessories.resolve("ANKLE_STRAPS", null, "HANDLES"))
        assertEquals("ANKLE_STRAPS", Accessories.resolve("ankle_straps", null, "BAR"))
        assertEquals("ROPE", Accessories.resolve("ANKLE_STRAPS", "ROPE", "HANDLES"))
        assertEquals("PILATES_LOOPS", Accessories.resolve("PILATES_LOOPS", null, "HANDLES"))
        assertEquals("PILATES_LOOPS", Accessories.resolve("pilates_loops", null, "BAR"))
        assertEquals("PILATES_LOOPS", Accessories.resolve("pilates loops", null, "BAR"))
        assertEquals("PILATES_LOOPS", Accessories.resolve("loops", null, "HANDLES"))
        assertEquals("ROPE", Accessories.resolve("PILATES_LOOPS", "ROPE", "HANDLES"))
    }

    @Test
    fun `an exercise's accessory is read with the catalog's names`() {
        // As AccessoryCatalog (and the daemon) spell them, so a lifter default can't replace straps.
        assertEquals("ANKLE_STRAPS", Accessories.resolve("ankle straps", null, "BAR"))
        assertEquals("ANKLE_STRAPS", Accessories.resolve("Ankle-Straps", null, "HANDLES"))
        assertEquals("HANDLES", Accessories.resolve(" bar ", null, "HANDLES"))
        // An unknown one stays as stored, upper-cased, as before.
        assertEquals("KETTLEBELL", Accessories.resolve("kettlebell"))
        // Picks and defaults are the selectable subset of the same names.
        assertEquals(Accessories.SELECTABLE, AccessoryCatalog.ATTACHMENT_BUTTONS.filter { Accessories.normalize(it) != null })
    }

    @Test
    fun `unknown or blank values are treated as unset`() {
        assertNull(Accessories.normalize("KETTLEBELL"))
        assertNull(Accessories.normalize("BODYWEIGHT"))
        assertNull(Accessories.normalize(" "))
        assertNull(Accessories.normalize(null))
        assertEquals("ROPE", Accessories.normalize(" rope "))
        assertEquals("BAR", Accessories.resolve("BAR", itemAccessory = "KETTLEBELL", userDefault = "SANDBAG"))
        assertEquals("HANDLES", Accessories.resolve("", userDefault = null))
    }

    @Test
    fun `picker cycles default, handles, bar, rope and back to default`() {
        var current: String? = null
        val seen = (1..4).map { current = Accessories.cycle(current); current }
        assertEquals(listOf("HANDLES", "BAR", "ROPE", null), seen)
        assertEquals("Per exercise", Accessories.defaultLabel(null))
        assertEquals("HANDLES", Accessories.defaultLabel("handles"))
    }

    @Test
    fun `routine steps carry each item's accessory pick, and old routines decode without one`() {
        val blocks = listOf(
            WorkoutBlock(
                blockType = "SUPERSET",
                items = listOf(
                    WorkoutBlockItem(exerciseId = "a", sets = 2, accessory = "HANDLES"),
                    WorkoutBlockItem(exerciseId = "b", sets = 1)
                )
            )
        )
        val steps = Units.flattenTemplateBlocks(blocks)
        assertEquals(listOf("a" to "HANDLES", "b" to null, "a" to "HANDLES"), steps.map { it.exerciseId to it.accessory })

        val legacy = SwonalJson.decodeFromString<List<WorkoutBlock>>(
            """[{"blockType":"STRAIGHT_SET","restSeconds":60,"items":[{"exerciseId":"x","sets":3,"targetReps":10}]}]"""
        )
        assertNull(legacy[0].items[0].accessory)

        val roundTrip = SwonalJson.decodeFromString<List<WorkoutBlock>>(SwonalJson.encodeToString(blocks))
        assertEquals("HANDLES", roundTrip[0].items[0].accessory)
        assertNull(roundTrip[0].items[1].accessory)
    }
}
