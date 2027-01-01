package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UnitsAndMathTest {

    @Test
    fun `canonical LB to KG conversions and half-pound formatting match server-app`() {
        assertEquals(22.5, Units.lbToKg(50.0), 0.0001)
        assertEquals(22.7, Units.lbToKgExact(50.0), 0.0001)
        assertEquals(45.5, Units.lbToKg(100.0), 0.0001)
        assertEquals(45.4, Units.lbToKgExact(100.0), 0.0001)
        assertEquals("45.5", Units.formatDialWeightString(100.0, "KG", exact = false))
        assertEquals("45.4", Units.formatDialWeightString(100.0, "KG", exact = true))
        assertEquals("100", Units.formatDialWeightString(100.0, "LB", exact = false))
        // Preserves half-pound precision rather than rounding 22.5 -> 23
        assertEquals("22.5", Units.formatDialWeightString(22.5, "LB", exact = false))
        assertEquals("22.5", Units.formatDialWeightString(22.5, "LB", exact = true))
    }

    @Test
    fun `parseDisplayWeightToLb and stepWeightLb handle LB and KG bounds accurately`() {
        assertEquals(5.0, Units.parseDisplayWeightToLb(1.0, "LB"), 0.001)
        assertEquals(200.0, Units.parseDisplayWeightToLb(250.0, "LB"), 0.001)
        assertEquals(49.5, Units.parseDisplayWeightToLb(22.5, "KG"), 0.001)
        assertEquals(5.0, Units.parseDisplayWeightToLb(1.0, "KG"), 0.001)
        assertEquals(200.0, Units.parseDisplayWeightToLb(120.0, "KG"), 0.001)

        assertEquals(5.0, Units.stepWeightLb(5.0, -5.0, "LB"), 0.001)
        assertEquals(200.0, Units.stepWeightLb(198.0, 5.0, "LB"), 0.001)
        assertEquals(30.0, Units.stepWeightLb(25.0, 5.0, "LB"), 0.001)

        // KG stepping (+/- 0.5 kg and +/- 2.5 kg)
        val upHalfKg = Units.stepWeightLb(50.0, 0.5, "KG") // 22.5 + 0.5 = 23.0 kg -> 50.5 lb
        assertEquals(50.5, upHalfKg, 0.5)
        val upLargeKg = Units.stepWeightLb(50.0, 2.5, "KG") // 22.5 + 2.5 = 25.0 kg -> 55.0 lb
        assertEquals(55.0, upLargeKg, 0.5)
        assertEquals(5.0, Units.stepWeightLb(5.5, -2.5, "KG"), 0.001)
        assertEquals(200.0, Units.stepWeightLb(198.0, 2.5, "KG"), 0.001)

        // Eccentric +25% at 180 within 200 lb: the base stays 180 and the extra is trimmed to 11% (Tonal's own rule)
        assertEquals(180.0, Units.clampWeightForDynamicMode(180.0, "eccentric", 25), 0.001)
        assertEquals(11, Units.capModifierPct(180.0, "eccentric", 25))
        assertEquals(180.0, Units.clampWeightForDynamicMode(180.0, "spotter", 25), 0.001)
        assertEquals(0, Units.effectiveModifierPct("spotter", 25))
        assertEquals(25, Units.effectiveModifierPct("chains", 25))
    }

    @Test
    fun `velocity conversion and cable travel percent clamp cleanly`() {
        assertEquals(10.0, Units.convertVelocity(10.0, "LB"), 0.001)
        assertEquals(25.4, Units.convertVelocity(10.0, "KG"), 0.001)
        assertEquals("10.0 in/s", Units.formatVelocity(10.0, "LB"))
        assertEquals("25.4 cm/s", Units.formatVelocity(10.0, "KG"))
        assertEquals(0f, Units.cableTravelPercent(-10.0), 0.001f)
        assertEquals(50f, Units.cableTravelPercent(100.0), 0.001f)
        assertEquals(100f, Units.cableTravelPercent(250.0), 0.001f)
        assertEquals("1:05", Units.formatCountdown(65))
        assertEquals("1h 2m", Units.formatDurationHuman(3725))
        assertEquals("4m 05s", Units.formatDurationHuman(245))
        assertEquals("42s", Units.formatDurationHuman(42))
    }

    @Test
    fun `Epley 1RM formula matches server-app`() {
        assertEquals(100.0, Units.estimateEpley1Rm(100.0, 1), 0.001)
        assertEquals(133.3, Units.estimateEpley1Rm(100.0, 10), 0.001)
    }

    @Test
    fun `Epley 1RM is zero when no reps were completed`() {
        assertEquals(0.0, Units.estimateEpley1Rm(100.0, 0), 0.001)
    }

    @Test
    fun `symmetry metrics classify balanced drift critical and clamp puck symmetrically`() {
        val balanced = SymmetryMetrics.from(
            TelemetryFrame(
                leftCable = CableData(position = 50.0, loadLb = 25.0),
                rightCable = CableData(position = 58.0, loadLb = 25.0)
            )
        )
        assertEquals(SymmetryStatus.BALANCED, balanced.status)
        assertEquals(50, balanced.leftLoadPct)

        val drift = SymmetryMetrics.from(
            TelemetryFrame(
                leftCable = CableData(position = 50.0, loadLb = 30.0),
                rightCable = CableData(position = 95.0, loadLb = 20.0)
            )
        )
        assertEquals(SymmetryStatus.DRIFT, drift.status)
        assertEquals(60, drift.leftLoadPct)
        assertEquals(40, drift.rightLoadPct)

        val extremeLeft = SymmetryMetrics.from(
            TelemetryFrame(leftCable = CableData(position = 200.0), rightCable = CableData(position = 0.0))
        )
        val extremeRight = SymmetryMetrics.from(
            TelemetryFrame(leftCable = CableData(position = 0.0), rightCable = CableData(position = 200.0))
        )
        assertEquals(SymmetryStatus.CRITICAL, extremeRight.status)
        // Symmetric bounds around 50%: 6.0 and 94.0
        assertEquals(6.0f, extremeLeft.puckPercent, 0.01f)
        assertEquals(94.0f, extremeRight.puckPercent, 0.01f)
    }

    @Test
    fun `a cable shows the daemon's speed, and an estimate from an older daemon`() {
        assertEquals(30.0, Units.cableSpeedInS(CableData(velocity = 150.0, speedInS = 30.0)), 0.001)
        assertEquals(0.0, Units.cableSpeedInS(CableData(velocity = 150.0, speedInS = 0.0)), 0.001)
        assertEquals(30.0, Units.cableSpeedInS(CableData(velocity = -150.0)), 0.001)
        val old = SwonalJson.decodeFromString(CableData.serializer(), """{"position":1.0,"velocity":150.0}""")
        assertNull(old.speedInS)
        val new = SwonalJson.decodeFromString(CableData.serializer(), """{"velocity":150.0,"speed_in_s":31.5}""")
        assertEquals(31.5, Units.cableSpeedInS(new), 0.001)
    }

    @Test
    fun `the shown speed is the moving cables', with the set's fastest kept until it ends`() {
        val tracker = VbtTracker()
        fun frame(left: Double, right: Double, reps: Int = 0, on: Boolean = true) = tracker.update(
            TelemetryFrame(
                weightEnabled = on,
                repCount = reps,
                leftCable = CableData(speedInS = left),
                rightCable = CableData(speedInS = right)
            )
        )
        assertEquals(25.0, frame(30.0, 20.0).currentSpeedInS, 0.001)
        val oneArm = frame(0.0, 28.0)
        assertEquals(28.0, oneArm.currentSpeedInS, 0.001)
        assertEquals(28.0, oneArm.peakSetSpeedInS, 0.001)
        val still = frame(0.0, 0.0, reps = 1)
        assertEquals(0.0, still.currentSpeedInS, 0.001)
        assertEquals(28.0, still.peakSetSpeedInS, 0.001)
        // The tuned readings don't follow it
        assertEquals(0.0, still.peakSetVelocity, 0.001)
        assertEquals(0.0, still.velocityDropPct, 0.001)
        assertEquals(0.0, frame(10.0, 10.0, on = false).peakSetSpeedInS, 0.001)
    }

    @Test
    fun `an old daemon's moving cables without a velocity still show a speed, a new one's 0 stays 0`() {
        fun shown(speed: Double?): Double {
            val tracker = VbtTracker()
            var last = 0.0
            for (i in 0..3) {
                last = tracker.update(
                    TelemetryFrame(weightEnabled = true, leftCable = CableData(position = i * 30.0, speedInS = speed))
                ).currentSpeedInS
                Thread.sleep(60)
            }
            return last
        }
        assertTrue(shown(null) > 1.0)
        assertEquals(0.0, shown(0.0), 0.001)
    }

    @Test
    fun `VBT tracker detects fatigue alert and resets on disengage or reset_reps`() {
        val tracker = VbtTracker()
        tracker.update(
            TelemetryFrame(
                weightEnabled = true,
                repCount = 0,
                leftCable = CableData(velocity = 80.0),
                rightCable = CableData(velocity = 80.0)
            )
        )
        val afterRep1 = tracker.update(
            TelemetryFrame(
                weightEnabled = true,
                repCount = 1,
                leftCable = CableData(velocity = 75.0),
                rightCable = CableData(velocity = 75.0)
            )
        )
        assertFalse(afterRep1.fatigueAlert)
        assertEquals(0.0, afterRep1.velocityDropPct, 0.1)

        tracker.update(
            TelemetryFrame(
                weightEnabled = true,
                repCount = 1,
                leftCable = CableData(velocity = 52.0),
                rightCable = CableData(velocity = 52.0)
            )
        )
        val afterRep2 = tracker.update(
            TelemetryFrame(
                weightEnabled = true,
                repCount = 2,
                leftCable = CableData(velocity = 50.0),
                rightCable = CableData(velocity = 50.0)
            )
        )
        assertTrue(afterRep2.fatigueAlert)
        assertEquals(35.0, afterRep2.velocityDropPct, 0.5)

        // Reset reps while weight remains engaged must clear stale fatigue & velocity drop
        val afterResetReps = tracker.update(
            TelemetryFrame(
                weightEnabled = true,
                repCount = 0,
                leftCable = CableData(velocity = 0.0),
                rightCable = CableData(velocity = 0.0)
            )
        )
        assertFalse(afterResetReps.fatigueAlert)
        assertEquals(0.0, afterResetReps.velocityDropPct, 0.01)
    }

    @Test
    fun `flattenTemplateBlocks interleaves supersets and circuits including uneven set counts`() {
        val blocks = listOf(
            WorkoutBlock(
                blockType = "WARMUP",
                restSeconds = 30,
                items = listOf(WorkoutBlockItem(exerciseId = "ex-w", sets = 1, targetReps = 12, targetWeightLb = 20.0))
            ),
            WorkoutBlock(
                blockType = "SUPERSET",
                restSeconds = 45,
                items = listOf(
                    WorkoutBlockItem(exerciseId = "ex-b", sets = 3, targetReps = 10, targetWeightLb = 30.0),
                    WorkoutBlockItem(exerciseId = "ex-c", sets = 2, targetReps = 10, targetWeightLb = 20.0)
                )
            ),
            WorkoutBlock(
                blockType = "CIRCUIT",
                restSeconds = 60,
                items = listOf(
                    WorkoutBlockItem(exerciseId = "ex-d", sets = 2, targetReps = 15, targetWeightLb = 25.0),
                    WorkoutBlockItem(exerciseId = "ex-e", sets = 2, targetReps = 15, targetWeightLb = 25.0)
                )
            )
        )
        val steps = Units.flattenTemplateBlocks(blocks)
        assertEquals(
            listOf("ex-w", "ex-b", "ex-c", "ex-b", "ex-c", "ex-b", "ex-d", "ex-e", "ex-d", "ex-e"),
            steps.map { it.exerciseId }
        )
    }

    @Test
    fun `color contrast and light mode accent ink mix match CSS spec`() {
        val cyan = ColorMath.parseHexColor("#00F0FF")
        val darkBlue = ColorMath.parseHexColor("#1D4ED8")
        assertEquals(0xFF07090E.toInt(), ColorMath.getContrastTextColor(cyan))
        assertEquals(0xFFFFFFFF.toInt(), ColorMath.getContrastTextColor(darkBlue))
        assertEquals(0xFF00F0FF.toInt(), ColorMath.parseHexColor("not-a-color"))

        // 52% #00F0FF + 48% #0F172A -> R=7, G=136, B=153 -> #078899
        val ink = ColorMath.mixAccentInkLight(cyan)
        assertEquals("#078899", ColorMath.toHexString(ink))
    }

    @Test
    fun `ArmAlignmentHelper detects aligned, adjust, and unlocked lock-pin states`() {
        val ex = Exercise(
            id = "ex-curl",
            name = "Barbell Bicep Curl",
            muscleGroup = "Arms",
            accessory = "BAR",
            recommendedHeight = 1,
            recommendedRotation = 2,
            recommendedAngle = 1
        )

        val alignedFrame = TelemetryFrame(
            accessory = "BAR",
            armPositions = ArmPositions(
                height = ArmAxis(1, 1),
                rotation = ArmAxis(2, 2, leftUnlocked = false, rightUnlocked = false),
                angle = ArmAxis(1, 1)
            )
        )
        val aligned = ArmAlignmentHelper.evaluate(alignedFrame, ex)
        assertEquals(ArmAlignmentStatus.ALIGNED, aligned.status)
        assertTrue(aligned.leftMatched && aligned.rightMatched && aligned.accessoryMatched)
        assertTrue(aligned.badgeText.startsWith("ARMS ALIGNED"))

        val adjustFrame = alignedFrame.copy(
            armPositions = alignedFrame.armPositions.copy(height = ArmAxis(4, 1))
        )
        val adjust = ArmAlignmentHelper.evaluate(adjustFrame, ex)
        assertEquals(ArmAlignmentStatus.ADJUST, adjust.status)
        assertFalse(adjust.leftMatched)
        assertTrue(adjust.rightMatched)

        val unlockedFrame = alignedFrame.copy(
            armPositions = alignedFrame.armPositions.copy(
                rotation = ArmAxis(2, 2, leftUnlocked = false, rightUnlocked = true)
            )
        )
        val unlocked = ArmAlignmentHelper.evaluate(unlockedFrame, ex)
        assertEquals(ArmAlignmentStatus.UNLOCKED, unlocked.status)
        assertTrue(unlocked.rightUnlocked)
        assertTrue(unlocked.badgeText.startsWith("LOCK R ARM"))
    }

    @Test
    fun `modifier clamping and dynamic added weight respect mode limits`() {
        assertEquals(5, Units.clampModifierPctForMode("eccentric", 1))
        assertEquals(60, Units.clampModifierPctForMode("smart_flex", 90))
        assertEquals(100, Units.clampModifierPctForMode("chains", 150))
        assertEquals(0, Units.clampModifierPctForMode("standard", 25))
        assertEquals(25.0, Units.calculateDynamicAddedWeightLb(100.0, "eccentric", 25), 0.001)
        assertEquals(0.0, Units.calculateDynamicAddedWeightLb(100.0, "spotter", 25), 0.001)
    }

    @Test
    fun `experimental firmware ROM modes are identified and capped at 60 percent`() {
        val experimental = listOf(
            "bell_eccentric",
            "reverse_chains_eccentric",
            "chains_eccentric",
            "quadratic_eccentric",
            "perturbation",
            "reverse_chains",
            "eccentric_reduction"
        )
        assertEquals(experimental.toSet(), Units.EXPERIMENTAL_DYNAMIC_MODES)
        experimental.forEach { mode ->
            assertTrue(Units.isExperimentalMode(mode))
            assertTrue(Units.modeSupportsModifier(mode))
            assertEquals(25, Units.dynamicModeDefaultPct(mode))
            assertEquals(60, Units.effectiveModifierPct(mode, 90))
            assertEquals(5, Units.clampModifierPctForMode(mode, 1))
            assertEquals(60, Units.clampModifierPctForMode(mode, 90))
            assertEquals(180.0, Units.clampWeightForDynamicMode(180.0, mode, 60), 0.001)
            assertEquals(11, Units.capModifierPct(180.0, mode, 60))
        }
        assertFalse(Units.isExperimentalMode("standard"))
        assertFalse(Units.isExperimentalMode("smart_flex"))
    }

    @Test
    fun `motorPeakLb works in tenths of a pound as the daemon does`() {
        // 365 + floor(91.25 + 0.5) = 456 tenths: above the half-pound total's 45.5.
        assertEquals(45.6, Units.motorPeakLb(36.5, "eccentric", 25), 1e-9)
        assertEquals(150.0, Units.motorPeakLb(120.0, "eccentric", 25), 1e-9)
        // 1470 + floor(529.2 + 0.5) = 1999 tenths.
        assertEquals(199.9, Units.motorPeakLb(147.0, "chains", 36), 1e-9)
        // No modifier in Standard or Spotter.
        assertEquals(45.5, Units.motorPeakLb(45.5, "standard", 25), 1e-9)
        assertEquals(60.0, Units.motorPeakLb(60.0, "spotter", 25), 1e-9)
        // Matches Python round(weight_lb, 1) before converting to tenths on fractional range ends.
        assertEquals(60.5, Units.motorPeakLb(60.45, "standard", 0), 1e-9)
        assertEquals(5.5, Units.motorPeakLb(5.45, "standard", 0), 1e-9)
        assertEquals(60.1, Units.motorPeakLb(60.15, "standard", 0), 1e-9)
        assertEquals(60.5, Units.motorPeakLb(60.55, "standard", 0), 1e-9)
    }

    @Test
    fun `motorPeakLb matches daemon base-weight rounding at fractional limits and half-pound controls`() {
        // Fractional endpoint 50.15 lb: Python's round(50.15, 1) rounds the binary float to 50.1 (501 tenths),
        // not round(50.15 * 10) = 502.
        assertEquals(50.1, Units.motorPeakLb(50.15, "standard", 0), 1e-9)
        assertEquals(62.6, Units.motorPeakLb(50.15, "eccentric", 25), 1e-9)
        assertEquals(50.0, Units.motorPeakLb(50.05, "standard", 0), 1e-9)
        assertEquals(50.2, Units.motorPeakLb(50.25, "standard", 0), 1e-9)
        // Half-pound control 50.5 lb: both roundings agree (505 tenths; 505 + floor(505 * 25 / 100 + 0.5) = 631).
        assertEquals(50.5, Units.motorPeakLb(50.5, "standard", 0), 1e-9)
        assertEquals(63.1, Units.motorPeakLb(50.5, "eccentric", 25), 1e-9)
    }
}
