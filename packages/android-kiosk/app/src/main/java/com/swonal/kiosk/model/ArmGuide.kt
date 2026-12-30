package com.swonal.kiosk.model

/** How one setting (height, rotation or angle) of one arm compares with the exercise. */
enum class ArmPartStatus {
    /** The live reading is in the exercise's allowed set. */
    IN_SET,
    /** Not in the allowed set yet, including between notches. */
    ADJUST,
    /** The idle arm of a one-arm move. */
    IDLE
}

/** One arm as its guide draws it. Positions are the last real notches (see [ArmGuide.build]). */
data class ArmGuideArm(
    val height: Int,
    val rotation: Int,
    /** 0 = folded. */
    val angle: Int,
    val heightStatus: ArmPartStatus,
    val rotationStatus: ArmPartStatus,
    val angleStatus: ArmPartStatus,
    val unlocked: Boolean,
    /** False for the idle arm of a one-arm move: it gets no guide. */
    val used: Boolean,
    /** All three settings in the allowed sets and the arm locked (same rule as [ArmAlignmentHelper]). */
    val matched: Boolean
) {
    /** Folded away behind the machine, where the arm is sensed but doesn't lock. */
    val stored: Boolean
        get() = rotation < ArmPositionSets.ROTATION_LOCKS.first

    /** In position but not locked: the only thing left to do is lock it. */
    val needsLock: Boolean
        get() = used && unlocked && heightStatus == ArmPartStatus.IN_SET &&
            rotationStatus == ArmPartStatus.IN_SET && angleStatus == ArmPartStatus.IN_SET
}

data class ArmGuideState(
    /** Every allowed value: any of them is a target. */
    val heights: List<Int>,
    val rotations: List<Int>,
    val angles: List<Int>,
    val left: ArmGuideArm,
    val right: ArmGuideArm,
    /** Highest notch drawn: 9 on a Tonal V1, more only if a reading or target needs it. */
    val railTop: Int,
    /** Every arm the move uses is in position. Same as [ArmAlignmentState.armsMatched]. */
    val allMatched: Boolean
)

/**
 * Pure state for the arm guides beside the load dial. Scales are the Tonal V1 ones in [ArmPositionSets]:
 * height 1 (bottom) … 9 (top), rotation 2–6 (1 is storage, [ArmPositionSets.ROTATION_LOCKS]),
 * angle 0 folded / 1 (down) … 5 (up).
 */
object ArmGuide {
    const val RAIL_TOP_V1 = 9

    fun build(frame: TelemetryFrame, ex: Exercise, previous: ArmGuideState? = null): ArmGuideState {
        val arms = frame.armPositions
        val alignment = ArmAlignmentHelper.evaluate(frame, ex)
        val heights = ArmPositionSets.heightSet(ex)

        fun inSetCount(h: Int, r: Int, a: Int): Int = listOf(
            ArmPositionSets.heightMatches(ex, h),
            ArmPositionSets.rotationMatches(ex, r),
            ArmPositionSets.angleMatches(ex, a)
        ).count { it }

        // One-arm (one-side) moves: the arm that matches (or is closer) is the working arm. On a tie, both are guided.
        // Alternating moves (e.g. Resisted Dead Bug) have unilateral=true but sides="alternating" and need BOTH arms.
        val oneSide = ex.unilateral && ex.sides != ExerciseFields.SIDES_ALTERNATING
        val (leftUsed, rightUsed) = when {
            !oneSide || alignment.leftMatched == alignment.rightMatched && alignment.leftMatched -> true to true
            alignment.leftMatched -> true to false
            alignment.rightMatched -> false to true
            else -> {
                val l = inSetCount(arms.height.left, arms.rotation.left, arms.angle.left)
                val r = inSetCount(arms.height.right, arms.rotation.right, arms.angle.right)
                (l >= r) to (r >= l)
            }
        }

        fun arm(
            h: Int, r: Int, a: Int, unlocked: Boolean, used: Boolean, matched: Boolean, prev: ArmGuideArm?
        ): ArmGuideArm {
            fun status(inSet: Boolean) = when {
                !used -> ArmPartStatus.IDLE
                inSet -> ArmPartStatus.IN_SET
                else -> ArmPartStatus.ADJUST
            }
            return ArmGuideArm(
                // Between notches the reading is 0: keep pointing at the last real notch so nothing jumps.
                height = if (h > 0) h else prev?.height ?: 1,
                rotation = if (r > 0) r else prev?.rotation ?: ArmPositionSets.ROTATION_LOCKS.first,
                angle = a,
                heightStatus = status(ArmPositionSets.heightMatches(ex, h)),
                rotationStatus = status(ArmPositionSets.rotationMatches(ex, r)),
                angleStatus = status(ArmPositionSets.angleMatches(ex, a)),
                unlocked = unlocked,
                used = used,
                matched = used && matched
            )
        }

        return ArmGuideState(
            heights = heights,
            rotations = ArmPositionSets.rotationSet(ex),
            angles = ArmPositionSets.angleSet(ex),
            left = arm(
                arms.height.left, arms.rotation.left, arms.angle.left,
                alignment.leftUnlocked, leftUsed, alignment.leftMatched, previous?.left
            ),
            right = arm(
                arms.height.right, arms.rotation.right, arms.angle.right,
                alignment.rightUnlocked, rightUsed, alignment.rightMatched, previous?.right
            ),
            railTop = (heights + arms.height.left + arms.height.right + RAIL_TOP_V1).max()
                .coerceAtMost(ArmPositionSets.HEIGHT_RANGE.last),
            allMatched = alignment.armsMatched
        )
    }

    /** What a screen reader says for one arm's guide. */
    fun describe(state: ArmGuideState, isLeft: Boolean): String {
        val arm = if (isLeft) state.left else state.right
        val side = if (isLeft) "Left arm" else "Right arm"
        val moves = listOfNotNull(
            "height to ${ArmPositionSets.formatSet(state.heights)}".takeIf { arm.heightStatus == ArmPartStatus.ADJUST },
            "rotation to ${ArmPositionSets.formatSet(state.rotations)}".takeIf { arm.rotationStatus == ArmPartStatus.ADJUST },
            "angle to ${ArmPositionSets.formatSet(state.angles)}".takeIf { arm.angleStatus == ArmPartStatus.ADJUST }
        )
        return when {
            !arm.used -> "$side not used"
            arm.matched -> "$side set"
            arm.needsLock -> "$side: lock it"
            else -> "$side: ${if (arm.stored) "not latched, " else ""}move ${moves.joinToString(", ")}"
        }
    }
}

/**
 * When the arm guides are on screen: from the moment an arm has to move until every arm the move uses is in
 * position, and never while the weight is on or the arm readings aren't live. The lifter can show or hide them
 * by hand: hidden lasts for the exercise, shown until the arms are set or the weight goes on.
 */
class ArmGuideVisibility {
    enum class Phase {
        HIDDEN,
        SHOWN,
        /** The arms were just set: the guides turn green, then fade away. */
        SET
    }

    var phase: Phase = Phase.HIDDEN
        private set
    private var exerciseKey: String? = null
    private var live = false
    private var matched = false
    private var choice: Boolean? = null

    /**
     * [exerciseKey] is null with no exercise. [live]: the arm readings are current and the weight is off.
     * Returns the phase now; [Phase.SET] holds until something changes, so the fade is never cut short.
     */
    fun update(exerciseKey: String?, allMatched: Boolean, live: Boolean): Phase {
        if (exerciseKey != this.exerciseKey) {
            this.exerciseKey = exerciseKey
            choice = null
            phase = Phase.HIDDEN
        }
        val justSet = phase == Phase.SHOWN && allMatched && !matched
        this.live = live && exerciseKey != null
        matched = allMatched
        if (choice == true && (justSet || !this.live)) choice = null
        phase = when {
            !this.live || choice == false -> Phase.HIDDEN
            choice == true || !allMatched -> Phase.SHOWN
            justSet || phase == Phase.SET -> Phase.SET
            else -> Phase.HIDDEN
        }
        return phase
    }

    /** True when the lifter manually tapped a cable bar to hide the guides for this exercise. */
    val isManuallyHidden: Boolean
        get() = choice == false

    /** True when the lifter manually tapped a cable bar to show the guides (even if already aligned). */
    val isManuallyShown: Boolean
        get() = choice == true

    /** The lifter tapped a cable bar: hide the guides if they are up, else show them. */
    fun toggle(currentlyShown: Boolean = phase == Phase.SHOWN) {
        if (live) choice = !currentlyShown
    }
}
