package com.swonal.kiosk.ui.history

import com.swonal.kiosk.audio.SwonalSoundEngine
import com.swonal.kiosk.model.AutoCompleteSetTimer
import kotlin.math.abs

/**
 * Keeps the PR and award pop-ups out of the lifter's way: the pop-up steps aside (hides, and its
 * sound stops) the moment the lifter starts lifting, and none starts while they are mid-rep
 * ([liftingNow], from the motion [noteMotion] saw).
 *
 * A lift has started since the pop-up showed ([onShown], then [onFrame]) when the weight came on,
 * or, with the weight on, a cable was pulled out more than [AutoCompleteSetTimer.MOVE_RESET_CM]
 * past its anchor. As in [AutoCompleteSetTimer], letting a cable retract is not a lift (handles
 * settling after Auto-Complete): the anchor follows it down, and a later pull is measured from
 * there. While the weight is off nothing the cables do counts (slack cables, putting the handles
 * away): the anchors follow them. Replayed or snapshot frames (a server cache, a lost board link)
 * say nothing about the cables now and are ignored, so with no live frames the pop-up runs its
 * normal time; shown on such a frame, the watch starts from the first live one.
 *
 * Pure and allocation-free (primitives only): [onFrame] runs on every telemetry frame (~30 Hz)
 * while a pop-up shows. Not thread-safe: Main thread only. [awardCueOf] picks the sound an award
 * celebration adds (the repository schedules it; MainActivity plays it only while the pop-up shows).
 */
class CelebrationGuard {
    private var anchored = false
    /** When ([noteMotion]'s clock) a cable last moved under load, or -1 for never. */
    private var lastMovingAtMs = -1L
    private var weightWasOn = false
    private var leftAnchor = 0.0
    private var rightAnchor = 0.0

    /**
     * A pop-up just showed, with the weight and cables as the latest frame has them; a [replayed]
     * frame anchors nothing (the first live frame does).
     */
    fun onShown(weightOn: Boolean, leftPos: Double, rightPos: Double, replayed: Boolean) {
        anchored = !replayed
        weightWasOn = weightOn
        leftAnchor = leftPos
        rightAnchor = rightPos
    }

    /**
     * Every live telemetry frame, shown or not: remembers when a cable last moved under load (faster
     * than [AutoCompleteSetTimer.STILL_VELOCITY], the weight on), for [liftingNow]. [nowMs] is any
     * monotonic clock, the same one [liftingNow] gets.
     */
    fun noteMotion(weightOn: Boolean, leftVelocity: Double, rightVelocity: Double, replayed: Boolean, nowMs: Long) {
        if (movingUnderLoad(weightOn, leftVelocity, rightVelocity, replayed)) lastMovingAtMs = nowMs
    }

    /**
     * Mid-rep: the weight is on and a cable moved under load within the last [MOVING_LOOKBACK_MS], as
     * [noteMotion] timed it when the kiosk handled its frame. No pop-up starts then. Only those times
     * count, not the latest frame's own velocity, so a last frame that stops being replaced (a link
     * that drops without marking it stale) stops counting after the look-back; a local change that
     * re-publishes it (a weight tap) counts it once more. A replayed or snapshot frame is never moving,
     * and nothing that happened with the weight off counts.
     */
    fun liftingNow(weightOn: Boolean, nowMs: Long): Boolean =
        weightOn && lastMovingAtMs >= 0L && nowMs - lastMovingAtMs in 0L..MOVING_LOOKBACK_MS

    /** A telemetry frame while the pop-up shows: true when a lift has started (the pop-up steps aside). */
    fun onFrame(weightOn: Boolean, leftPos: Double, rightPos: Double, replayed: Boolean): Boolean {
        if (replayed) return false
        if (!anchored || !weightOn) {
            onShown(weightOn, leftPos, rightPos, replayed = false)
            return false
        }
        if (!weightWasOn) return true
        if (leftPos < leftAnchor) leftAnchor = leftPos
        if (rightPos < rightAnchor) rightAnchor = rightPos
        return leftPos - leftAnchor > AutoCompleteSetTimer.MOVE_RESET_CM ||
            rightPos - rightAnchor > AutoCompleteSetTimer.MOVE_RESET_CM
    }

    private fun movingUnderLoad(weightOn: Boolean, leftVelocity: Double, rightVelocity: Double, replayed: Boolean): Boolean =
        !replayed && weightOn &&
            (abs(leftVelocity) > AutoCompleteSetTimer.STILL_VELOCITY || abs(rightVelocity) > AutoCompleteSetTimer.STILL_VELOCITY)

    companion object {
        /**
         * How long after a cable last moved under load the lifter still counts as mid-rep ([liftingNow]):
         * at a rep's turnaround the cables slow below [AutoCompleteSetTimer.STILL_VELOCITY] for a frame
         * or two, and that must not let a pop-up start mid-set. Short enough that tapping Complete Set
         * just after the last rep (weight still on) still shows the set's card.
         */
        const val MOVING_LOOKBACK_MS: Long = 400L

        /**
         * The sound an award celebration adds after the set's own cue: the twinkle for a big award card,
         * the ding for a small one or an award line joining a PR card; null for anything else.
         */
        fun awardCueOf(event: PrCelebration.Event): SwonalSoundEngine.Cue? = when (event) {
            is PrCelebration.Award -> if (event.big) SwonalSoundEngine.Cue.AWARD_BIG else SwonalSoundEngine.Cue.AWARD_SMALL
            is PrCelebration.Celebrate -> if (event.award != null) SwonalSoundEngine.Cue.AWARD_SMALL else null
            is PrCelebration.FirstTime -> null
        }
    }
}
