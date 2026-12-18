package com.swonal.kiosk.ui.dialogs.summary

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.roundToLong

/**
 * The summary's motion: the card's entrance, the hero count-up, cards popping in and bars growing.
 * Property animations only (alpha, scale, one TextView's digits), each started once and cancelled by
 * [cancelAll] from the dialog's `onDestroyView`. Nothing allocates or relayouts per frame. The system's
 * animator duration scale applies as to any [ValueAnimator] (0 jumps straight to the end).
 *
 * When not [enabled] (the dialog was recreated), every view is left as it ends, with no replay.
 */
internal class SummaryMotion(private val enabled: Boolean) {

    private val running = ArrayList<Animator>()

    /** The card fades in from a slightly smaller size. */
    fun enter(view: View) {
        if (!enabled) return
        start(AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(view, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(view, View.SCALE_X, ENTER_FROM_SCALE, 1f),
                ObjectAnimator.ofFloat(view, View.SCALE_Y, ENTER_FROM_SCALE, 1f)
            )
            duration = ENTER_MS
            interpolator = DecelerateInterpolator()
        })
    }

    /** [view] pops in, [index] steps after the first of its group. */
    fun pop(view: View, index: Int) {
        if (!enabled) return
        view.alpha = 0f
        start(AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(view, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(view, View.SCALE_X, POP_FROM_SCALE, 1f),
                ObjectAnimator.ofFloat(view, View.SCALE_Y, POP_FROM_SCALE, 1f)
            )
            duration = POP_MS
            startDelay = POP_DELAY_MS + index * POP_STAGGER_MS
            interpolator = DecelerateInterpolator()
        })
    }

    /** A bar grows from its left edge. */
    fun grow(view: View) {
        if (!enabled) return
        view.pivotX = 0f
        // Hidden from the start, not only once the delay is over.
        view.scaleX = 0f
        start(ObjectAnimator.ofFloat(view, View.SCALE_X, 0f, 1f).apply {
            duration = GROW_MS
            startDelay = GROW_DELAY_MS
            interpolator = DecelerateInterpolator()
        })
    }

    /**
     * Shows [target] in [text] with comma thousands, counting up from 0 when enabled. The view's width is
     * fixed to the final number first (its digits are tabular, so no frame is wider), so each frame only
     * redraws: the digits go into one reused buffer, never a new String.
     */
    fun countUp(text: TextView, target: Long) {
        val final = groupedWhole(target)
        text.text = final
        text.layoutParams.width = ceil(text.paint.measureText(final)).toInt() + text.paddingLeft + text.paddingRight
        if (!enabled || target <= 0L) return
        val buffer = CharArray(GROUPED_MAX_CHARS)
        var shown = 0L
        text.setText(buffer, 0, writeGrouped(shown, buffer))
        start(ValueAnimator.ofFloat(0f, 1f).apply {
            duration = COUNT_UP_MS
            interpolator = DecelerateInterpolator(COUNT_UP_EASE)
            addUpdateListener { animator ->
                val value = (target * animator.animatedFraction.toDouble()).roundToLong()
                if (value != shown) {
                    shown = value
                    text.setText(buffer, 0, writeGrouped(value, buffer))
                }
            }
        })
    }

    /** Cancels every running animation (the dialog's view is going away). */
    fun cancelAll() {
        val all = ArrayList(running)
        running.clear()
        all.forEach { it.cancel() }
    }

    private fun start(animator: Animator) {
        running.add(animator)
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                running.remove(animation)
            }
        })
        animator.start()
    }

    private companion object {
        const val ENTER_MS = 250L
        const val ENTER_FROM_SCALE = 0.96f
        const val POP_MS = 320L
        const val POP_DELAY_MS = 200L
        const val POP_STAGGER_MS = 80L
        const val POP_FROM_SCALE = 0.92f
        const val GROW_MS = 700L
        const val GROW_DELAY_MS = 150L
        const val COUNT_UP_MS = 900L
        const val COUNT_UP_EASE = 1.5f
    }
}
