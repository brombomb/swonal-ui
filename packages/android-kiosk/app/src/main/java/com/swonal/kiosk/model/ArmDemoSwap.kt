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
 * Which of the two shows in a space that holds the arm diagram and then the demo. The demo comes once the arms have
 * read right for [WAIT_MS], so a reading that hovers at the limit doesn't flicker; anything else brings the diagram
 * back at once. A tap on the demo keeps the diagram until the next exercise (or lifter). With the weight on, what
 * shows stays.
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
            rightSinceMs = null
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
