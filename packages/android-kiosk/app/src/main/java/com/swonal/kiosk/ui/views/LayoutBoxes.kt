package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * A module, a column or a row's card on a screen a layout file built. It takes no room at all while nothing in it
 * shows (music that isn't playing, a coach that isn't set up), so no empty card or gap is left behind.
 * [present] tells whether something does.
 */
class LayoutBox(context: Context) : LinearLayout(context) {
    var present: () -> Boolean = {
        (0 until childCount).any { getChildAt(it).let { c -> if (c is LayoutBox) c.present() else c.visibility != View.GONE } }
    }

    /** For a row's card: each column's share of the width, given only to the columns with something in them. */
    var shares: List<Float>? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (!present()) {
            val width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(widthMeasureSpec) else 0
            setMeasuredDimension(width, 0)
            return
        }
        shares?.forEachIndexed { i, share ->
            val column = getChildAt(i) as LayoutBox
            // In place: this runs while measuring, so it must not request another layout.
            (column.layoutParams as LayoutParams).weight = if (column.present()) share else 0f
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (height > 0) super.dispatchDraw(canvas)
    }
}

/**
 * One row of a built screen: [content] and, in the rest timer's spot, the timer over it. While the timer runs the
 * content is invisible, keeping its height, and the spot is never lower than the timer. [WorkoutColumnLayout] sets
 * [folded] when the dial needs the room.
 */
class LayoutRowBox(
    context: Context,
    content: View?,
    private val present: () -> Boolean,
    /** The rest timer, when it shows in this row: the app's own view, moved here unless [content] already holds it. */
    private val restTimer: View? = null,
    moveTimer: Boolean = false,
    private val gapPx: Int = 0,
    private val timerPx: Int = 0
) : FrameLayout(context) {
    var folded = false

    /** What this row shows in the timer's spot; the box's own, so hiding it can't undo what the app set. */
    private val holder = FrameLayout(context)
    private val ownTimer = restTimer?.takeIf { moveTimer }

    init {
        content?.let {
            // The margins by hand: Android 6 drops them when a LinearLayout child goes into a FrameLayout.
            val old = it.layoutParams
            val params = LayoutParams(old?.width ?: LayoutParams.MATCH_PARENT, old?.height ?: LayoutParams.WRAP_CONTENT)
            (old as? MarginLayoutParams)?.let { m -> params.setMargins(m.leftMargin, m.topMargin, m.rightMargin, m.bottomMargin) }
            holder.addView(it, params)
        }
        addView(holder, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        ownTimer?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply { topMargin = gapPx })
            minimumHeight = gapPx + timerPx
        }
    }

    private val timerRunning: Boolean get() = restTimer?.visibility == View.VISIBLE

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (ownTimer != null) holder.visibility = if (timerRunning) View.INVISIBLE else View.VISIBLE
        if (folded) {
            if (timerRunning) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(gapPx + timerPx, MeasureSpec.EXACTLY))
            } else {
                setMeasuredDimension(width, 0)
            }
            return
        }
        if (ownTimer == null && !present()) {
            setMeasuredDimension(width, 0)
            return
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (ownTimer != null && timerRunning) {
            // The whole spot: a match_parent child of a wrap_content frame only gets its own height.
            ownTimer.measure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(measuredHeight - gapPx, MeasureSpec.EXACTLY)
            )
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (height > 0) super.dispatchDraw(canvas)
    }
}
