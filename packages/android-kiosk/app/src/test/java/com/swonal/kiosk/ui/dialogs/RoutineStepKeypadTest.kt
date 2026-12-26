package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.RestTimerSettings
import com.swonal.kiosk.model.WeightLimits
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutineStepKeypadTest {

    private val default = WeightLimits.DEFAULT
    private val cap60 = WeightLimits(5.0, 60.0)
    private val from10 = WeightLimits(10.0, 60.0)
    private val from25 = WeightLimits(25.0, 200.0)
    private val only5 = WeightLimits(5.0, 5.0)

    private fun sets(value: Double) = RoutineStepKeypad.chooseCount(RoutineStepField.SETS, value)
    private fun reps(value: Double) = RoutineStepKeypad.chooseCount(RoutineStepField.REPS, value)
    private fun weight(value: Double, unit: String, limits: WeightLimits = default) =
        RoutineStepKeypad.chooseWeightDisplay(value, unit, limits)

    @Test
    fun `sets below 1 or not finite keep the keypad open, more than 100 saves 100`() {
        assertEquals(
            listOf(null, null, null, 1, 7, 20, 30, 100),
            listOf(0.0, -1.0, Double.NaN, 1.0, 7.0, 20.0, 30.0, 999.0).map { sets(it) }
        )
    }

    @Test
    fun `reps below 1 or not finite keep the keypad open, more than 500 saves 500`() {
        assertEquals(
            listOf(null, null, 1, 9, 100, 250, 500),
            listOf(0.0, Double.POSITIVE_INFINITY, 1.0, 9.0, 100.0, 250.0, 501.0).map { reps(it) }
        )
    }

    @Test
    fun `rest is 0 to 600 seconds, 0 is no rest, more than 600 saves 600`() {
        val rest = { v: Double -> RoutineStepKeypad.chooseCount(RoutineStepField.REST, v) }
        assertEquals(
            listOf(null, null, null, 0, 45, 75, 600, 600, 600),
            listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY, 0.0, 45.0, 75.0, 600.0, 601.0, 999.0).map(rest)
        )
        // Every quick choice, Off (0) included, is saved as is
        RestTimerSettings.QUICK_CHOICES_SECONDS.forEach { assertEquals(it, rest(it.toDouble())) }
        assertEquals(
            listOf("Off", "30 s", "45 s", "60 s", "75 s", "90 s", "120 s", "180 s"),
            RestTimerSettings.QUICK_CHOICES_SECONDS.map { RoutineStepKeypad.restPresetLabel(it) }
        )
    }

    private fun fits(
        field: RoutineStepField,
        keypadToken: String? = "t",
        blockExists: Boolean = true,
        stepExerciseId: String? = "bench",
        resultExerciseId: String = "bench",
        resultUnit: String = "LB"
    ) = RoutineStepKeypad.fitsDrafts(
        field, keypadToken, "t", blockExists, stepExerciseId, resultExerciseId, resultUnit, draftUnit = "LB"
    )

    @Test
    fun `a rest value goes into its block only while that block is there, for the same drafts`() {
        assertEquals(
            listOf(true, false, false, false),
            listOf(
                fits(RoutineStepField.REST, stepExerciseId = null, resultExerciseId = ""),
                fits(RoutineStepField.REST, blockExists = false, stepExerciseId = null, resultExerciseId = ""),
                fits(RoutineStepField.REST, keypadToken = "old", stepExerciseId = null, resultExerciseId = ""),
                fits(RoutineStepField.REST, keypadToken = null, stepExerciseId = null, resultExerciseId = "")
            )
        )
        // Rest is in seconds: the drafts' weight unit doesn't matter
        assertTrue(fits(RoutineStepField.REST, stepExerciseId = null, resultExerciseId = "", resultUnit = "KG"))
    }

    @Test
    fun `a step value goes into its step only while it holds the same exercise in the same unit`() {
        RoutineStepField.entries.filter { it != RoutineStepField.REST }.forEach { field ->
            assertEquals(
                listOf(true, false, false, false, false),
                listOf(
                    fits(field),
                    fits(field, stepExerciseId = null),
                    fits(field, stepExerciseId = "squat"),
                    fits(field, resultUnit = "KG"),
                    fits(field, keypadToken = "old")
                ),
                field.name
            )
        }
    }

    @Test
    fun `weight is not a count`() {
        assertThrows(IllegalArgumentException::class.java) {
            RoutineStepKeypad.chooseCount(RoutineStepField.WEIGHT, 5.0)
        }
    }

    @Test
    fun `lb weight 0 or less or not finite keeps the keypad open, else nearest half lb inside 5-200`() {
        assertEquals(
            listOf(null, null, null, null, 137.0, 5.0, 200.0, 99.5),
            listOf(0.0, -5.0, Double.NaN, Double.POSITIVE_INFINITY, 137.0, 3.0, 250.0, 99.5).map { weight(it, "LB") }
        )
        // A draft opened on 99.5 can be edited to one decimal (backspace, then a digit): it snaps to
        // the 0.5 lb grid like the main keypad
        assertEquals(listOf(99.5, 99.0, 44.0), listOf(99.3, 99.2, 44.1).map { weight(it, "LB") })
    }

    @Test
    fun `kg weight goes to the nearest half kg, inside the range the dial shows`() {
        assertEquals(
            listOf(20.5, 20.0, 2.5, 90.5, 42.5, null),
            listOf(20.3, 20.2, 1.0, 95.0, 42.3, 0.0).map { weight(it, "KG") }
        )
        // Lowercase unit is kg too
        assertEquals(20.5, weight(20.3, "kg"))
    }

    @Test
    fun `weight is kept inside the daemon's range at both ends`() {
        assertEquals(60.0, weight(80.0, "LB", cap60))
        assertEquals(27.0, weight(30.0, "KG", cap60)) // 60 lb shows as 27 kg
        assertEquals(10.0, weight(5.0, "LB", from10))
        assertEquals(4.5, weight(3.0, "KG", from10)) // 10 lb shows as 4.5 kg
        // A one-value range keeps every weight on it
        assertEquals(5.0, weight(45.0, "LB", only5))
        assertEquals(2.5, weight(45.0, "KG", only5))
    }

    private fun enabled(unit: String, limits: WeightLimits, model: String? = "tonal1") =
        KeypadPresets.weights(unit, model).map { it to RoutineStepKeypad.isWeightPresetEnabled(it.toDouble(), unit, limits) }

    @Test
    fun `quick weights can be picked only inside both ends of the range`() {
        assertEquals(
            listOf(10 to true, 25 to true, 35 to true, 50 to true, 75 to true, 100 to true),
            enabled("LB", default)
        )
        assertEquals(
            listOf(10 to true, 25 to true, 35 to true, 50 to true, 75 to false, 100 to false),
            enabled("LB", cap60)
        )
        assertEquals(
            listOf(10 to false, 25 to true, 35 to true, 50 to true, 75 to true, 100 to true),
            enabled("LB", from25)
        )
        assertEquals(
            listOf(5 to true, 10 to true, 15 to true, 25 to true, 35 to true, 45 to true),
            enabled("KG", default)
        )
        assertEquals(
            listOf(5 to true, 10 to true, 15 to true, 25 to true, 35 to false, 45 to false),
            enabled("KG", cap60)
        )
        // A one-value range below every quick weight disables them all
        assertEquals(List(6) { false }, enabled("LB", only5).map { it.second })
        assertEquals(List(6) { false }, enabled("KG", only5).map { it.second })
        // The ends themselves can be picked
        assertTrue(RoutineStepKeypad.isWeightPresetEnabled(60.0, "LB", cap60))
        assertTrue(RoutineStepKeypad.isWeightPresetEnabled(25.0, "LB", from25))
    }

    @Test
    fun `a kg quick weight whose real weight is over the cap can't be picked, though the dial rounds the cap up to it`() {
        // 99 lb reads 45 KG on the dial, but 45 kg is 99.2 lb
        val cap99 = WeightLimits.fromDaemon(5.0, 99.0, 100.0)
        assertEquals(45.0, cap99.maxDisplay("KG"))
        assertEquals(
            listOf(5 to true, 10 to true, 15 to true, 25 to true, 35 to true, 45 to false),
            enabled("KG", cap99)
        )
        // Just over 45 kg, it fits
        assertTrue(enabled("KG", WeightLimits.fromDaemon(5.0, 99.3, 100.0)).all { it.second })
        // The low end too: 11.1 lb reads 5 KG, but 5 kg is 11.0 lb
        assertFalse(RoutineStepKeypad.isWeightPresetEnabled(5.0, "KG", WeightLimits(11.1, 100.0)))
    }

    @Test
    fun `each machine's own limit leaves all six of its quick weights usable`() {
        val limits = mapOf(
            "tonal1" to WeightLimits.fromDaemon(5.0, 100.0, 100.0),
            "tonal2" to WeightLimits.fromDaemon(5.0, 125.0, 125.0)
        )
        limits.forEach { (model, range) ->
            listOf("LB", "KG").forEach { unit ->
                val choices = enabled(unit, range, model)
                assertEquals(6, choices.size)
                assertTrue(choices.all { it.second }, "$model $unit: $choices")
            }
        }
        // A lower configured cap still greys out what is above it
        assertEquals(
            listOf(10 to true, 25 to true, 50 to true, 75 to false, 100 to false, 125 to false),
            enabled("LB", cap60, "tonal2")
        )
    }

    @Test
    fun `a quick weight is highlighted when it is the step's weight, never on an AUTO step`() {
        assertTrue(RoutineStepKeypad.isWeightPresetActive(45.0, 45.0, auto = false))
        assertFalse(RoutineStepKeypad.isWeightPresetActive(45.0, 45.0, auto = true))
        assertFalse(RoutineStepKeypad.isWeightPresetActive(45.0, 45.5, auto = false))
        assertTrue(RoutineStepKeypad.isWeightPresetActive(20.0, 20.0, auto = false))
        assertFalse(RoutineStepKeypad.isWeightPresetActive(20.0, 20.5, auto = false))
    }

    @Test
    fun `AUTO makes a fixed step AUTO only while Auto-Adjust is still on`() {
        // (step is AUTO, Auto-Adjust on now) -> may choose AUTO
        assertEquals(
            listOf(true, true, true, false),
            listOf(true to true, true to false, false to true, false to false).map { (stepIsAuto, on) ->
                RoutineStepKeypad.mayChooseAuto(stepIsAuto, on)
            }
        )
        assertEquals("Auto-Adjust is off for this lifter, so AUTO isn't available", RoutineStepKeypad.AUTO_UNAVAILABLE_MESSAGE)
    }

    @Test
    fun `a keypad matches only the builder drafts it was opened for`() {
        assertEquals(
            listOf(true, false, false, false, false),
            listOf("a" to "a", "a" to "b", null to "a", "a" to null, null to null).map { (keypad, builder) ->
                RoutineStepKeypad.isSameDraft(keypad, builder)
            }
        )
    }

    @Test
    fun `titles name the exercise and the value`() {
        assertEquals("Bench Press: Target Weight (LB)", RoutineStepKeypad.title(RoutineStepField.WEIGHT, "Bench Press", "lb"))
        assertEquals("Bench Press: Target Weight (KG)", RoutineStepKeypad.title(RoutineStepField.WEIGHT, "Bench Press", "KG"))
        assertEquals("Bench Press: Sets", RoutineStepKeypad.title(RoutineStepField.SETS, "Bench Press", "LB"))
        assertEquals("Bench Press: Target Reps", RoutineStepKeypad.title(RoutineStepField.REPS, "Bench Press", "LB"))
        assertEquals("Block 2: Rest", RoutineStepKeypad.title(RoutineStepField.REST, "Block 2", "KG"))
    }

    @Test
    fun `range hints say what happens outside the range`() {
        // Weight: the main keypad's hint, then where other values go
        assertEquals(
            "Valid range: 5 – 200 LB  •  other values use the nearest end",
            RoutineStepKeypad.rangeHint(RoutineStepField.WEIGHT, "LB", default)
        )
        assertEquals(
            "Valid range: 5 – 60 LB  •  other values use the nearest end",
            RoutineStepKeypad.rangeHint(RoutineStepField.WEIGHT, "LB", cap60)
        )
        assertEquals(
            "Valid range: 2.5 – 90.5 KG (0.5 KG steps)  •  other values use the nearest end",
            RoutineStepKeypad.rangeHint(RoutineStepField.WEIGHT, "KG", default)
        )
        assertEquals("1 – 100 sets  •  more is saved as 100", RoutineStepKeypad.rangeHint(RoutineStepField.SETS, "LB", default))
        assertEquals("1 – 500 reps  •  more is saved as 500", RoutineStepKeypad.rangeHint(RoutineStepField.REPS, "KG", default))
        assertEquals(
            "0 – 600 seconds  •  0 = no rest  •  more is saved as 600",
            RoutineStepKeypad.rangeHint(RoutineStepField.REST, "LB", default)
        )
    }

    @Test
    fun `weight-on messages name what can't be changed`() {
        assertEquals(
            listOf(
                "Turn weight off to change the weight",
                "Turn weight off to change the sets",
                "Turn weight off to change the reps",
                "Turn weight off to change the rest"
            ),
            listOf(RoutineStepField.WEIGHT, RoutineStepField.SETS, RoutineStepField.REPS, RoutineStepField.REST).map {
                RoutineStepKeypad.weightOnMessage(it)
            }
        )
    }

    @Test
    fun `display weights drop a trailing point zero`() {
        assertEquals(
            listOf("137", "42.5", "5", "99.5", "0"),
            listOf(137.0, 42.5, 5.0, 99.5, 0.0).map { RoutineStepKeypad.formatDisplay(it) }
        )
    }

    @Test
    fun `quick choices are the main keypad's weights and fixed counts`() {
        // Tonal 1's unless the daemon says "tonal2": also with no model (an older daemon) or an unknown one
        listOf("tonal1", null, "", "tonal9").forEach { model ->
            assertEquals(listOf(10, 25, 35, 50, 75, 100), KeypadPresets.weights("LB", model))
            assertEquals(listOf(10, 25, 35, 50, 75, 100), KeypadPresets.weights("lb", model))
            assertEquals(listOf(5, 10, 15, 25, 35, 45), KeypadPresets.weights("KG", model))
        }
        assertEquals(listOf(10, 25, 50, 75, 100, 125), KeypadPresets.weights("LB", "tonal2"))
        assertEquals(listOf(5, 10, 20, 30, 45, 55), KeypadPresets.weights("kg", "tonal2"))
        // A Smart Bar move's are totals: the same loads per arm
        assertEquals(listOf(20, 50, 70, 100, 150, 200), KeypadPresets.weights("LB", "tonal1", barTotal = true))
        assertEquals(listOf(10, 20, 30, 50, 70, 90), KeypadPresets.weights("KG", "tonal1", barTotal = true))
        assertEquals(listOf(20, 50, 100, 150, 200, 250), KeypadPresets.weights("LB", "tonal2", barTotal = true))
        assertEquals(listOf(10, 20, 40, 60, 90, 110), KeypadPresets.weights("KG", "tonal2", barTotal = true))
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 8, 10), RoutineStepKeypad.SETS_PRESETS)
        assertEquals(listOf(5, 6, 8, 10, 12, 15, 20, 25), RoutineStepKeypad.REPS_PRESETS)
        // Every count choice is one the keypad saves as is
        RoutineStepKeypad.SETS_PRESETS.forEach { assertEquals(it, sets(it.toDouble())) }
        RoutineStepKeypad.REPS_PRESETS.forEach { assertEquals(it, reps(it.toDouble())) }
    }

    @Test
    fun `the AUTO lines are the agreed wording`() {
        assertEquals("Adjusts after each set from your reps", RoutineStepKeypad.AUTO_EXPLANATION)
        assertEquals("This step is AUTO. Type a weight to make it a fixed weight.", RoutineStepKeypad.AUTO_OFF_NOTE)
    }
}
