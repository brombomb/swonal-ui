package com.swonal.kiosk.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Rect
import android.provider.Settings
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.max

/** Observes the original stream, including touches delivered to clickable descendants. */
class WorkoutTilesLayout(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private var swipe: WorkoutTilesSwipe? = null

    internal fun onTileSwipe(
        profile: () -> String,
        vararg dragControls: View,
        enabled: () -> Boolean = { true },
        feedbackView: (Float) -> View = { this },
        pick: (Float) -> () -> Unit
    ) {
        val bounds = Rect()
        swipe = WorkoutTilesSwipe(this, restore = false, profile = profile, enabled = enabled, feedbackView = { feedbackView(it.x) }) { down ->
            val onDragControl = dragControls.any { control ->
                control.getDrawingRect(bounds)
                offsetDescendantRectToMyCoords(control, bounds)
                control.isShown && bounds.contains(down.x.toInt(), down.y.toInt())
            }
            if (onDragControl) null else pick(down.x)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        swipe?.dispatch(event) { super.dispatchTouchEvent(it) } ?: super.dispatchTouchEvent(event)
}

internal class WorkoutTilesSwipe(
    private val view: View,
    private val restore: Boolean,
    private val profile: () -> String,
    private val enabled: () -> Boolean = { true },
    private val feedbackView: (MotionEvent) -> View = { view },
    private val pick: (MotionEvent) -> (() -> Unit)?
) {
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private val density = view.resources.displayMetrics.density
    private val axisLockDistance = max(2f * slop, 24f * density)
    private val swipeDistance = max(3f * slop, 36f * density)
    private var startX = 0f
    private var startY = 0f
    private var startProfile = ""
    private var action: (() -> Unit)? = null
    private var rejected = false
    private var childCanceled = false
    private var feedback: View? = null
    private var dragging = false
    private var finishing: ObjectAnimator? = null

    fun dispatch(event: MotionEvent, normal: (MotionEvent) -> Boolean): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) finishing?.cancel()
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // Finish a just-released tile before hit-testing a rapid second gesture.
            finishing?.end()
            if (!view.isShown) return false
            action = if (enabled()) pick(event) else null
            startProfile = profile()
            startX = event.rawX
            startY = event.rawY
            rejected = false
            childCanceled = false
            dragging = false
            val scale = Settings.Global.getFloat(view.context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            feedback = if (action != null && scale > 0f) feedbackView(event) else null
            return normal(event) || action != null
        }
        val finish = action ?: return normal(event)
        val forward = (event.rawX - startX) * if (restore) 1f else -1f
        val vertical = abs(event.rawY - startY)
        val isSwipe = forward >= swipeDistance && forward > 1.4f * vertical
        if (event.pointerCount > 1 || event.actionMasked == MotionEvent.ACTION_CANCEL ||
            profile() != startProfile || !view.isShown || !enabled() ||
            (vertical >= axisLockDistance && vertical > 1.5f * abs(forward)) ||
            (-forward >= axisLockDistance && -forward > 1.4f * vertical)
        ) rejected = true

        // Cancel the original touch target before it can process a drag as a button release.
        // A small diagonal start can still develop into a deliberate horizontal swipe.
        if (!childCanceled && (rejected || max(abs(forward), vertical) > slop)) {
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            normal(cancel)
            cancel.recycle()
            childCanceled = true
        }
        if (!rejected && isSwipe && event.actionMasked == MotionEvent.ACTION_MOVE) {
            view.parent?.requestDisallowInterceptTouchEvent(true)
        }
        if (rejected) {
            settle()
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE &&
            (dragging || (forward > slop && forward > 1.4f * vertical))
        ) {
            feedback?.let { tile ->
                if (!dragging) tile.animate().cancel()
                dragging = true
                val travel = max(0f, forward - slop)
                val limit = minOf(96f * density, max(1f, tile.width * 0.45f))
                val offset = travel / (1f + travel / limit)
                tile.translationX = if (restore) offset else -offset
            }
        }
        if (!childCanceled) normal(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            action = null
            view.parent?.requestDisallowInterceptTouchEvent(false)
            if (event.actionMasked == MotionEvent.ACTION_UP && !rejected && isSwipe) {
                finishSwipe(finish)
            } else {
                settle()
            }
            feedback = null
        }
        return true
    }

    private fun settle() {
        if (!dragging) return
        dragging = false
        feedback?.animate()?.translationX(0f)?.setDuration(150)?.start()
    }

    private fun finishSwipe(finish: () -> Unit) {
        val tile = feedback
        if (tile == null) {
            finish()
            return
        }
        if (!tile.isAttachedToWindow || !tile.isShown) return
        val expectedProfile = startProfile
        val distance = minOf(96f * density, tile.width * 0.55f)
        tile.animate().cancel()
        val end = if (restore) distance else -distance
        val animation = ObjectAnimator.ofFloat(tile, View.TRANSLATION_X, tile.translationX, end)
        val detachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) = animation.cancel()
        }
        animation.addListener(object : AnimatorListenerAdapter() {
            private var canceled = false
            override fun onAnimationCancel(animation: Animator) { canceled = true }
            override fun onAnimationEnd(animation: Animator) {
                tile.removeOnAttachStateChangeListener(detachListener)
                finishing = null
                tile.translationX = 0f
                if (!canceled && view.isShown && tile.isShown && profile() == expectedProfile && enabled()) finish()
            }
        })
        tile.addOnAttachStateChangeListener(detachListener)
        finishing = animation
        animation.duration = 100
        animation.start()
    }
}
