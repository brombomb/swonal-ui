package com.swonal.kiosk.model

/** Colour of one part (height, rotation or angle) of one arm in the arm-setup diagram. */
enum class ArmPartStatus {
    /** The live reading is in the exercise's allowed set (green). */
    IN_SET,
    /** Not in the allowed set yet (amber), including "between notches". */
    ADJUST,
    /** No target to compare against (no movement selected) or the idle arm of a one-arm move. */
    NEUTRAL
}

/** One arm as the diagram draws it. Positions are already mapped to drawing units. */
data class ArmDiagramArm(
    val height: Int,
    val rotation: Int,
    val angle: Int,
    val heightStatus: ArmPartStatus,
    val rotationStatus: ArmPartStatus,
    val angleStatus: ArmPartStatus,
    /** 0 = bottom notch, 1 = top of the rail ([ArmSetupDiagramState.railTop]). */
    val heightFraction: Float,
    /**
     * Height reads 0 (carriage between notches): drawn at the last known notch. Defensive only: the
     * daemon forwards heights 1–12 and keeps the last value otherwise, so a V1 shouldn't send 0.
     */
    val heightBetween: Boolean,
    /** Top-down swing: 0 = stowed along the wall, 90 = straight out from the wall. */
    val rotationDeg: Float,
    /** Rotation reads 0 (between latches): drawn at the last known latch. Defensive only, as above. */
    val rotationBetween: Boolean,
    /** Tilt from straight down: 0 = folded, 36 = A1 (down) … 135 = A5 (up). */
    val angleDeg: Float,
    val folded: Boolean,
    val unlocked: Boolean,
    /** False for the idle arm of a one-arm move: drawn dimmed, its parts NEUTRAL. */
    val used: Boolean,
    /** All three parts in the allowed sets and the arm locked (same rule as [ArmAlignmentHelper]). */
    val matched: Boolean,
    /** Live numbers, e.g. "H4 R4 A2". */
    val label: String
)

/** Where the arms should be: every allowed value plus the recommended one. */
data class ArmDiagramTarget(
    val heightFractions: List<Float>,
    val recommendedHeightFraction: Float,
    val rotationDegs: List<Float>,
    val recommendedRotationDeg: Float,
    val angleDegs: List<Float>,
    val recommendedAngleDeg: Float,
    /** Compact target, e.g. "H9 R4–5 A4". */
    val text: String
)

data class ArmSetupDiagramState(
    /** Null when there is no active exercise: the diagram shows the live arms in neutral colours only. */
    val target: ArmDiagramTarget?,
    val left: ArmDiagramArm,
    val right: ArmDiagramArm,
    /** Highest notch drawn on the rail: 9 on a Tonal V1, more only if a reading or target needs it. */
    val railTop: Int,
    /** Every used arm matched: the whole box turns green. Same as [ArmAlignmentState.armsMatched]. */
    val allMatched: Boolean,
    val unilateral: Boolean,
    /** Null without a target. */
    val status: ArmAlignmentStatus?
)

/**
 * Pure state and geometry for the arm-setup diagram (front view of the two rails + a top-down rotation
 * fan under each arm). Scales are the Tonal V1 ones in [ArmPositionSets]: height 1 (bottom) … 9 (top),
 * rotation 1 stowed / 2–6 latches, angle 0 folded / 1 (down) … 5 (up).
 */
object ArmSetupDiagram {
    const val RAIL_TOP_V1 = 9

    /** Measured arm tilt per angle detent on a Tonal V1 (degrees from straight down), A0 = folded. */
    private val ANGLE_DEGREES = floatArrayOf(0f, 36f, 56f, 82f, 109f, 135f)

    /** Drawn swing per rotation latch. Schematic: stowed along the wall, R5 straight out (seen on a V1). */
    private val ROTATION_DEGREES = floatArrayOf(0f, 0f, 30f, 50f, 70f, 90f, 110f)

    fun heightFraction(height: Int, railTop: Int = RAIL_TOP_V1): Float {
        val top = railTop.coerceAtLeast(2)
        return ((height - 1).toFloat() / (top - 1)).coerceIn(0f, 1f)
    }

    fun angleDegrees(angle: Int): Float = ANGLE_DEGREES[angle.coerceIn(0, ANGLE_DEGREES.size - 1)]

    fun rotationDegrees(rotation: Int): Float = ROTATION_DEGREES[rotation.coerceIn(1, ROTATION_DEGREES.size - 1)]

    /**
     * Canvas angle (degrees clockwise from +x, y down) of a rotation-fan ray [swingDeg] away from the wall, for the
     * fan drawn on the arm's own side. The fans face outward: 0 (stowed) runs along the wall toward the outside
     * (left for the left arm, right for the right arm), and the swing opens downward, away from the wall.
     */
    fun fanCanvasAngle(swingDeg: Float, isLeft: Boolean): Float = if (isLeft) 180f - swingDeg else swingDeg

    /**
     * Whether redundant `H# R# A#` numeric text labels should be drawn. Hidden whenever the visual
     * arm-position diagram is shown; kept only as a text fallback when no diagram is rendered.
     */
    fun shouldShowNumericLabels(diagramShown: Boolean): Boolean = !diagramShown

    /**
     * Header text for the arm-setup card. When [diagramShown] is true, redundant `H# R# A#` target
     * codes are omitted because the rails and rotation fans already show the target visually.
     */
    fun headerText(state: ArmSetupDiagramState, diagramShown: Boolean = true): String {
        val target = state.target ?: return "NO MOVEMENT SELECTED"
        if (!shouldShowNumericLabels(diagramShown)) {
            return if (state.allMatched) "ARMS SET" else "ADJUST ARMS"
        }
        return if (state.allMatched) "ARMS SET  ${target.text}" else "TARGET  ${target.text}"
    }

    /**
     * Everything about the exercise that changes the drawing: the allowed sets, the recommended values
     * (the ghost arm) and one-arm. The kiosk redraws when this, the alignment status or the arms change.
     */
    fun targetKey(ex: Exercise): String =
        "${ex.id}|${ArmPositionSets.targetCoords(ex)}|" +
            "${ex.recommendedHeight},${ex.recommendedRotation},${ex.recommendedAngle}|${ex.unilateral}"

    fun build(
        frame: TelemetryFrame,
        ex: Exercise?,
        previous: ArmSetupDiagramState? = null
    ): ArmSetupDiagramState {
        val arms = frame.armPositions
        val alignment = ex?.let { ArmAlignmentHelper.evaluate(frame, it) }

        val railTop = buildList {
            add(RAIL_TOP_V1)
            add(arms.height.left)
            add(arms.height.right)
            if (ex != null) addAll(ArmPositionSets.heightSet(ex))
        }.max().coerceAtMost(ArmPositionSets.HEIGHT_RANGE.last)

        val leftUnlocked = alignment?.leftUnlocked
            ?: (arms.rotation.leftUnlocked || arms.height.leftUnlocked || arms.angle.leftUnlocked)
        val rightUnlocked = alignment?.rightUnlocked
            ?: (arms.rotation.rightUnlocked || arms.height.rightUnlocked || arms.angle.rightUnlocked)

        fun inSetCount(h: Int, r: Int, a: Int): Int {
            if (ex == null) return 0
            return listOf(
                ArmPositionSets.heightMatches(ex, h),
                ArmPositionSets.rotationMatches(ex, r),
                ArmPositionSets.angleMatches(ex, a)
            ).count { it }
        }

        // One-arm moves: the arm that matches (or is closer) is the working arm; the other is dimmed.
        val (leftUsed, rightUsed) = when {
            ex == null || alignment == null || !ex.unilateral -> true to true
            alignment.leftMatched && alignment.rightMatched -> true to true
            alignment.leftMatched -> true to false
            alignment.rightMatched -> false to true
            else -> {
                val l = inSetCount(arms.height.left, arms.rotation.left, arms.angle.left)
                val r = inSetCount(arms.height.right, arms.rotation.right, arms.angle.right)
                when {
                    l > r -> true to false
                    r > l -> false to true
                    else -> true to true
                }
            }
        }

        fun arm(
            h: Int,
            r: Int,
            a: Int,
            unlocked: Boolean,
            used: Boolean,
            matched: Boolean,
            prev: ArmDiagramArm?
        ): ArmDiagramArm {
            fun status(inSet: Boolean) = when {
                ex == null || !used -> ArmPartStatus.NEUTRAL
                inSet -> ArmPartStatus.IN_SET
                else -> ArmPartStatus.ADJUST
            }
            val heightBetween = h <= 0
            val rotationBetween = r <= 0
            return ArmDiagramArm(
                height = h,
                rotation = r,
                angle = a,
                heightStatus = status(ex != null && ArmPositionSets.heightMatches(ex, h)),
                rotationStatus = status(ex != null && ArmPositionSets.rotationMatches(ex, r)),
                angleStatus = status(ex != null && ArmPositionSets.angleMatches(ex, a)),
                // Between notches the reading is 0: keep drawing the last real notch so nothing jumps.
                heightFraction = if (heightBetween) prev?.heightFraction ?: 0f else heightFraction(h, railTop),
                heightBetween = heightBetween,
                rotationDeg = if (rotationBetween) prev?.rotationDeg ?: rotationDegrees(1) else rotationDegrees(r),
                rotationBetween = rotationBetween,
                angleDeg = angleDegrees(a),
                folded = a == ArmPositionSets.ANGLE_FOLDED,
                unlocked = unlocked,
                used = used,
                matched = matched,
                label = ArmPositionSets.liveCoords(h, r, a)
            )
        }

        val left = arm(
            arms.height.left,
            arms.rotation.left,
            arms.angle.left,
            leftUnlocked,
            leftUsed,
            alignment?.leftMatched == true,
            previous?.left
        )
        val right = arm(
            arms.height.right,
            arms.rotation.right,
            arms.angle.right,
            rightUnlocked,
            rightUsed,
            alignment?.rightMatched == true,
            previous?.right
        )

        val target = ex?.let {
            val heights = ArmPositionSets.heightSet(it)
            val rotations = ArmPositionSets.rotationSet(it)
            val angles = ArmPositionSets.angleSet(it)
            ArmDiagramTarget(
                heightFractions = heights.map { h -> heightFraction(h, railTop) },
                recommendedHeightFraction = heightFraction(
                    if (it.recommendedHeight in heights) it.recommendedHeight else heights.first(),
                    railTop
                ),
                rotationDegs = rotations.map { r -> rotationDegrees(r) },
                recommendedRotationDeg = rotationDegrees(
                    if (it.recommendedRotation in rotations) it.recommendedRotation else rotations.first()
                ),
                angleDegs = angles.map { a -> angleDegrees(a) },
                recommendedAngleDeg = angleDegrees(
                    if (it.recommendedAngle in angles) it.recommendedAngle else angles.first()
                ),
                text = ArmPositionSets.targetCoords(it)
            )
        }

        return ArmSetupDiagramState(
            target = target,
            left = left,
            right = right,
            railTop = railTop,
            allMatched = alignment?.armsMatched == true,
            unilateral = ex?.unilateral == true,
            status = alignment?.status
        )
    }
}
