package com.swonal.kiosk.model

/** What the arm diagram still asks of the lifter. */
enum class ArmsAsk {
    /** The arms are off target, or there is no live reading to tell. */
    NOT_RIGHT,

    /** A live reading has every arm the move uses on target and locked. */
    RIGHT,

    /** The move is done off the Tonal: there is nothing to set the arms to. */
    NOTHING
}

/**
 * Whether every arm the move uses is in place. [ArmAlignmentState.armsMatched] takes one arm for any unilateral move,
 * but an alternating one ([sides], [Exercise.sides]) uses both.
 */
fun armsInPlace(alignment: ArmAlignmentState?, sides: String): Boolean = alignment != null && alignment.armsMatched &&
    (sides != ExerciseFields.SIDES_ALTERNATING || (alignment.leftMatched && alignment.rightMatched))

/**
 * Which of the two shows in a space that holds the arm diagram and then the demo. The demo comes once the arms have
 * read right for [WAIT_MS], so a reading that hovers at the limit doesn't flicker; anything else brings the diagram
 * back at once. A tap on the demo keeps the diagram until the next exercise (or lifter). With the weight on, what
 * shows stays, except that a wait already running is let finish.
 */
class ArmDemoSwap {
    private var lifterId: String? = null
    private var exerciseId: String? = null
    private var rightSinceMs: Long? = null
    private var dismissed = false
    private var showing = false

    /**
     * Whether the demo shows now. [demoAvailable]: there is one, the lifter wants it and the screen can be seen.
     * [weightOn]: a live reading has the weight on.
     */
    fun showsDemo(lifterId: String?, exerciseId: String?, arms: ArmsAsk, demoAvailable: Boolean, weightOn: Boolean, nowMs: Long): Boolean {
        if (lifterId != this.lifterId || exerciseId != this.exerciseId) {
            this.lifterId = lifterId
            this.exerciseId = exerciseId
            dismissed = false
            showing = false
            rightSinceMs = null
        }
        if (!demoAvailable || dismissed) {
            showing = false
            rightSinceMs = null
            return false
        }
        if (weightOn) {
            // Arms that already read right keep their wait, or a quick handle press leaves the diagram for the whole set.
            val since = rightSinceMs
            if (arms != ArmsAsk.RIGHT) rightSinceMs = null
            else if (since != null && nowMs - since >= WAIT_MS) showing = true
            return showing
        }
        if (arms != ArmsAsk.RIGHT) rightSinceMs = null
        showing = when (arms) {
            ArmsAsk.NOT_RIGHT -> false
            ArmsAsk.NOTHING -> true
            ArmsAsk.RIGHT -> showing || nowMs - (rightSinceMs ?: nowMs.also { rightSinceMs = it }) >= WAIT_MS
        }
        return showing
    }

    /** The demo was tapped: the diagram, for the rest of this exercise. */
    fun dismiss() {
        dismissed = true
    }

    /** The screen went out of sight: the arms have to read right for [WAIT_MS] again. */
    fun restartWait() {
        showing = false
        rightSinceMs = null
    }

    companion object {
        const val WAIT_MS = 1_000L
    }
}
