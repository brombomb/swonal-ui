package com.swonal.kiosk.ui.views

import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import kotlin.math.roundToInt

/** Positions the camera preview outside the entire interactive load dial. */
class FloatingTrainerCamera(
    private val root: ViewGroup,
    private val panel: View,
    dragHandle: View,
    private val dial: View,
    private val mayChangeLayout: () -> Boolean
) {
    private val gap = (root.resources.displayMetrics.density * 12).roundToInt()
    private val dialBounds = Rect()
    private var showing = false
    private var desired = false
    private var pending = false
    private var savedX: Float? = null
    private var savedY: Float? = null
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { position() }

    init {
        panel.isClickable = true
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false
        @Suppress("ClickableViewAccessibility")
        dragHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = panel.x
                    startY = panel.y
                    dragging = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging && mayChangeLayout()) {
                        savedX = startX + event.rawX - downX
                        savedY = startY + event.rawY - downY
                        position()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    dragging = false
                    savedX = panel.x
                    savedY = panel.y
                    true
                }
                else -> true
            }
        }
    }

    /** Where the lifter dragged the panel to, so a rebuilt screen puts it back; null if they didn't. */
    var draggedTo: Pair<Float, Float>?
        get() = savedX?.let { x -> savedY?.let { y -> x to y } }
        set(value) {
            savedX = value?.first
            savedY = value?.second
        }

    fun setShowing(visible: Boolean) {
        desired = visible
        reconcile()
    }

    /** Called again after fresh local or server telemetry confirms the weight is off. */
    fun reconcile() {
        if (showing == desired && !pending) return
        if (!mayChangeLayout()) {
            pending = true
            // Hide stale pixels without changing the measured layout while the motor may be engaged.
            if (!desired && showing) panel.visibility = View.INVISIBLE
            return
        }
        pending = false
        if (showing == desired) {
            if (showing) position()
            return
        }
        showing = desired
        if (showing) {
            // Measure the panel before showing it so its first frame cannot cover the dial.
            panel.visibility = View.INVISIBLE
            root.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        } else {
            root.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
            panel.visibility = View.GONE
        }
    }

    private fun position() {
        if (!showing || panel.width == 0 || panel.height == 0 || dial.width == 0) return
        if (!mayChangeLayout()) {
            pending = true
            return
        }
        val maxX = root.width - panel.width - gap
        val maxY = root.height - panel.height - gap
        if (maxX < gap || maxY < gap) {
            panel.visibility = View.INVISIBLE
            return
        }

        dialBounds.set(0, 0, dial.width, dial.height)
        root.offsetDescendantRectToMyCoords(dial, dialBounds)
        dialBounds.inset(-gap, -gap)

        // Start at the right, near the dial. Project an overlapping placement to the closest
        // valid edge so the panel continues to follow the finger as it goes around the dial.
        val targetX = (savedX ?: maxX.toFloat()).coerceIn(gap.toFloat(), maxX.toFloat())
        val targetY = (savedY ?: dialBounds.top.toFloat()).coerceIn(gap.toFloat(), maxY.toFloat())
        var x = targetX
        var y = targetY
        if (x < dialBounds.right && x + panel.width > dialBounds.left &&
            y < dialBounds.bottom && y + panel.height > dialBounds.top
        ) {
            var bestDistance = Float.POSITIVE_INFINITY
            fun consider(candidateX: Float, candidateY: Float) {
                if (candidateX < gap || candidateX > maxX || candidateY < gap || candidateY > maxY) return
                val dx = targetX - candidateX
                val dy = targetY - candidateY
                val distance = dx * dx + dy * dy
                if (distance < bestDistance) {
                    bestDistance = distance
                    x = candidateX
                    y = candidateY
                }
            }
            consider(targetX, (dialBounds.top - panel.height).toFloat())
            consider(targetX, dialBounds.bottom.toFloat())
            consider((dialBounds.left - panel.width).toFloat(), targetY)
            consider(dialBounds.right.toFloat(), targetY)
            if (!bestDistance.isFinite()) {
                panel.visibility = View.INVISIBLE
                return
            }
        }
        panel.x = x
        panel.y = y
        panel.visibility = View.VISIBLE
    }
}
