package com.swonal.kiosk.model

/** How one setting (height, rotation or angle) of one arm compares with the exercise. */
enum class ArmPartStatus {
    /** The live reading is in the exercise's allowed set. */
    IN_SET,
    /** Not in the allowed set yet, including between notches. */
    ADJUST,
    /** Nothing to compare with: no exercise, or the idle arm of a one-arm move. */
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
    /** False for the idle arm of a one-arm move: it gets a guide only while it is being moved. */
    val used: Boolean,
    /** All three settings in the allowed sets and the arm locked (same rule as [ArmAlignmentHelper]). */
    val matched: Boolean
) {
    /** Folded away behind the machine, where the arm is sensed but doesn't lock. */
    val stored: Boolean
        get() = rotation < ArmPositionSets.ROTATION_LOCKS.first

    /** In position (or anywhere, with no exercise) but not locked: the only thing left to do is lock it. */
    val needsLock: Boolean
        get() = used && unlocked && !stored && heightStatus != ArmPartStatus.ADJUST &&
            rotationStatus != ArmPartStatus.ADJUST && angleStatus != ArmPartStatus.ADJUST
}

data class ArmGuideState(
    /** Every allowed value: any of them is a target. Empty with no exercise. */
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

    /** With no exercise ([ex] null) it only shows where the arms are: no targets, nothing to match. */
    fun build(frame: TelemetryFrame, ex: Exercise?, previous: ArmGuideState? = null): ArmGuideState {
        val arms = frame.armPositions
        if (ex == null) return untargeted(arms, previous)
        val alignment = ArmAlignmentHelper.evaluate(frame, ex)
        val heights = ArmPositionSets.heightSet(ex)

        fun inSetCount(h: Int, r: Int, a: Int): Int = listOf(
            ArmPositionSets.heightMatches(ex, h),
            ArmPositionSets.rotationMatches(ex, r),
            ArmPositionSets.angleMatches(ex, a)
        ).count { it }

        // One-arm moves: the arm that matches (or is closer) is the working arm. On a tie, both are guided.
        val (leftUsed, rightUsed) = when {
            !ArmAlignmentHelper.usesOneArm(ex) || alignment.leftMatched == alignment.rightMatched && alignment.leftMatched -> true to true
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

        val left = arm(
            arms.height.left, arms.rotation.left, arms.angle.left,
            alignment.leftUnlocked, leftUsed, alignment.leftMatched, previous?.left
        )
        val right = arm(
            arms.height.right, arms.rotation.right, arms.angle.right,
            alignment.rightUnlocked, rightUsed, alignment.rightMatched, previous?.right
        )
        return ArmGuideState(
            heights = heights,
            rotations = ArmPositionSets.rotationSet(ex),
            angles = ArmPositionSets.angleSet(ex),
            left = left,
            right = right,
            // The heights drawn, so the rail doesn't jump between notches either
            railTop = (heights + left.height + right.height + RAIL_TOP_V1).max()
                .coerceAtMost(ArmPositionSets.HEIGHT_RANGE.last),
            allMatched = alignment.armsMatched
        )
    }

    private fun untargeted(arms: ArmPositions, previous: ArmGuideState?): ArmGuideState {
        fun arm(h: Int, r: Int, a: Int, unlocked: Boolean, prev: ArmGuideArm?) = ArmGuideArm(
            height = if (h > 0) h else prev?.height ?: 1,
            rotation = if (r > 0) r else prev?.rotation ?: ArmPositionSets.ROTATION_LOCKS.first,
            angle = a,
            heightStatus = ArmPartStatus.IDLE,
            rotationStatus = ArmPartStatus.IDLE,
            angleStatus = ArmPartStatus.IDLE,
            unlocked = unlocked,
            used = true,
            matched = false
        )
        val left = arm(arms.height.left, arms.rotation.left, arms.angle.left, arms.unlocked(left = true), previous?.left)
        val right = arm(arms.height.right, arms.rotation.right, arms.angle.right, arms.unlocked(left = false), previous?.right)
        return ArmGuideState(
            heights = emptyList(),
            rotations = emptyList(),
            angles = emptyList(),
            left = left,
            right = right,
            railTop = maxOf(left.height, right.height, RAIL_TOP_V1).coerceAtMost(ArmPositionSets.HEIGHT_RANGE.last),
            allMatched = true
        )
    }

    /** What a screen reader says for one arm's guide. [moving]: it is up because the arm is being moved, even if unused. */
    fun describe(state: ArmGuideState, isLeft: Boolean, moving: Boolean = false): String {
        val arm = if (isLeft) state.left else state.right
        val side = if (isLeft) "Left arm" else "Right arm"
        val moves = listOfNotNull(
            "height to ${ArmPositionSets.formatSet(state.heights)}".takeIf { arm.heightStatus == ArmPartStatus.ADJUST },
            "rotation to ${ArmPositionSets.formatSet(state.rotations)}".takeIf { arm.rotationStatus == ArmPartStatus.ADJUST },
            "angle to ${ArmPositionSets.formatSet(state.angles)}".takeIf { arm.angleStatus == ArmPartStatus.ADJUST }
        )
        return when {
            !arm.used && !moving -> "$side not used"
            !arm.used || state.heights.isEmpty() -> "$side: height ${arm.height}, rotation ${arm.rotation}, angle ${arm.angle}${if (arm.needsLock) ", lock it" else ""}"
            arm.matched -> "$side set"
            arm.needsLock -> "$side: lock it"
            else -> "$side: ${if (arm.stored) "not latched, " else ""}move ${moves.joinToString(", ")}"
        }
    }
}

private fun ArmPositions.unlocked(left: Boolean): Boolean =
    if (left) rotation.leftUnlocked || height.leftUnlocked || angle.leftUnlocked
    else rotation.rightUnlocked || height.rightUnlocked || angle.rightUnlocked

/** Whether one arm is being moved: a setting just changed, or it is unlocked. Allocates nothing. */
private class ArmMotion(private val isLeft: Boolean) {
    private var seen = false
    private var height = 0
    private var rotation = 0
    private var angle = 0
    private var unlocked = false
    private var until = Long.MIN_VALUE

    /** Unlocked when last seen. A stored arm (rotation 1) never locks: it would count as moving for as long as it is put away. */
    val loose: Boolean get() = unlocked && rotation != ArmPositionSets.ROTATION_LOCKS.first - 1

    fun forget() {
        seen = false
        until = Long.MIN_VALUE
    }

    fun see(arms: ArmPositions, nowMs: Long): Boolean {
        val h = if (isLeft) arms.height.left else arms.height.right
        val r = if (isLeft) arms.rotation.left else arms.rotation.right
        val a = if (isLeft) arms.angle.left else arms.angle.right
        val u = arms.unlocked(isLeft)
        if (seen && (h != height || r != rotation || a != angle || u != unlocked)) until = nowMs + ArmGuideVisibility.MOVE_HOLD_MS
        seen = true
        height = h
        rotation = r
        angle = a
        unlocked = u
        return nowMs < until || loose
    }
}

/**
 * When the arm guides are on screen: whenever an arm is being moved, and from the moment an arm has to move until
 * every arm the move uses is in position. Never while the weight is on or the arm readings aren't live. The lifter
 * can show or hide them by hand: hidden lasts for the exercise or until an arm is moved, shown until the arms are
 * set or the weight goes on.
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
    private val leftMotion = ArmMotion(isLeft = true)
    private val rightMotion = ArmMotion(isLeft = false)
    private var leftMoves = false
    private var rightMoves = false

    /** The arm is being moved, or was until the guides began to fade: its guide is up even if the move doesn't use it. */
    var leftMoving = false
        private set
    var rightMoving = false
        private set

    /**
     * [exerciseKey] is null with no exercise: then only moving an arm brings the guides up. [live]: the arm readings
     * are current and the weight is off. [nowMs] is a monotonic clock.
     * Returns the phase now; [Phase.SET] holds until something changes, so the fade is never cut short.
     */
    fun update(exerciseKey: String?, allMatched: Boolean, live: Boolean, arms: ArmPositions? = null, nowMs: Long = 0L): Phase {
        if (exerciseKey != this.exerciseKey) {
            this.exerciseKey = exerciseKey
            choice = null
            phase = Phase.HIDDEN
        }
        val justSet = phase == Phase.SHOWN && allMatched && !matched
        this.live = live
        matched = allMatched
        var left = false
        var right = false
        if (live && arms != null) {
            left = leftMotion.see(arms, nowMs)
            right = rightMotion.see(arms, nowMs)
            // An arm that starts to move brings hidden guides back; hiding them during the move still works.
            if (choice == false && ((left && !leftMoves) || (right && !rightMoves))) choice = null
            leftMoves = left
            rightMoves = right
        } else {
            leftMotion.forget()
            rightMotion.forget()
            // Over a gap in the readings, only an arm that was loose before it is still on the same move after it
            leftMoves = leftMoves && leftMotion.loose
            rightMoves = rightMoves && rightMotion.loose
        }
        if (choice == true && (justSet || !live)) choice = null
        phase = when {
            !live || choice == false -> Phase.HIDDEN
            choice == true || left || right || (exerciseKey != null && !allMatched) -> Phase.SHOWN
            phase != Phase.HIDDEN -> Phase.SET
            else -> Phase.HIDDEN
        }
        leftMoving = left || (leftMoving && phase == Phase.SET)
        rightMoving = right || (rightMoving && phase == Phase.SET)
        return phase
    }

    /** The lifter tapped a cable bar: hide the guides if they are up, else show them (only with an exercise). */
    fun toggle() {
        if (live && (exerciseKey != null || phase == Phase.SHOWN)) choice = phase != Phase.SHOWN
    }

    companion object {
        /** How long after its last change an arm still counts as being moved: between notches nothing is reported. */
        const val MOVE_HOLD_MS = 2_500L
    }
}
