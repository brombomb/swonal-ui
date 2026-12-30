package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.swonal.kiosk.layout.LayoutBoxMath

/**
 * A widget, a column or a row's card on a screen a layout file built. It takes no room at all while nothing in it
 * shows (music that isn't playing, a coach that isn't set up), so no empty card or gap is left behind.
 * [present] tells whether something does. In a row that never folds the widgets are always present and keep room for
 * what can come or go with the weight on, so that moves nothing; a card with nothing to see isn't drawn.
 */
class LayoutBox(context: Context) : LinearLayout(context) {
    var present: () -> Boolean = {
        (0 until childCount).any { getChildAt(it).let { c -> if (c is LayoutBox) c.present() else c.visibility != View.GONE } }
    }

    /** Whether there is something to see, where the views' visibility doesn't say (the record line's strip never hides). */
    var seen: (() -> Boolean)? = null

    /** For a row's card: each column's share of the width, given only to the columns with something in them. */
    var shares: List<Float>? = null

    /** The room between children that show: columns side by side, or widgets under each other. */
    var gapPx = 0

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
        if (gapPx > 0) {
            val boxes = (0 until childCount).map { getChildAt(it) as LayoutBox }
            LayoutBoxMath.gapsBefore(boxes.map { it.present() }, gapPx).forEachIndexed { i, gap ->
                val params = boxes[i].layoutParams as LayoutParams
                if (orientation == HORIZONTAL) params.leftMargin = gap else params.topMargin = gap
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun hasSomething(view: View): Boolean = view.visibility != View.GONE &&
        (view !is LayoutBox || view.seen?.invoke() ?: (0 until view.childCount).any { view.hasSomething(view.getChildAt(it)) })

    /** Not even the card's background for a card with nothing to see (Finish alone, before a workout runs). */
    override fun draw(canvas: Canvas) {
        if (hasSomething(this)) super.draw(canvas)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        // A child that came or went doesn't redraw its box when the box keeps its size.
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (height > 0) super.dispatchDraw(canvas)
    }
}

/**
 * One row of a built screen: [content] and, in the rest timer's spot, the timer over it. While the timer runs the
 * content is invisible, keeping its height, and the spot is never lower than the timer, folded or not.
 * [WorkoutColumnLayout] sets [folded] when the dial needs the room.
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

    /** What folding leaves of this row: the rest timer's spot when that shows here, else nothing. */
    val foldedHeight: Int get() = LayoutBoxMath.foldedRowHeight(restTimer != null, gapPx, timerPx)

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

    /** Whether the timer is in this spot right now, so presses in it are not to be canceled. */
    val showsTimer: Boolean get() = timerRunning

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        // Folded, only a timer that today's slot holds itself is left to see.
        val contentHidden = if (folded) ownTimer != null || !timerRunning else ownTimer != null && timerRunning
        holder.visibility = if (contentHidden) View.INVISIBLE else View.VISIBLE
        if (folded) {
            val height = foldedHeight
            if (height > 0) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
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
