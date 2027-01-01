package com.swonal.kiosk.ui.views

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import com.swonal.kiosk.R
import com.swonal.kiosk.layout.LayoutBoxMath

/**
 * The workout screen's main column. The load dial (WEIGHT ON/OFF) takes the height the other rows
 * leave, so a queued workout, the program strip or a long title could squeeze it. When that would make the
 * dial smaller than `kiosk_dial_min_size`, this folds the rows in [YIELDING_ROWS] to no height, one
 * at a time in that order, until the dial fits. They come back as soon as there is room. The routine
 * progress card goes first: it only takes height the other rows aren't using.
 *
 * The telemetry slot folds only down to the rest timer while that shows.
 *
 * Folding never touches a row's visibility, which stays the activity's to set. A folded row is not
 * drawn and has no area to tap, and a press already held on it is canceled. Rows not listed (setup,
 * reps, the load stage) never fold. Warnings take no height here: they float over the exercise and
 * setup cards.
 *
 * A screen a layout file built has [LayoutRowBox] rows instead ([setFoldingRows]), folded by the same rule.
 */
class WorkoutColumnLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val minDialPx = resources.getDimensionPixelSize(R.dimen.kiosk_dial_min_size)
    private val yieldingRows = arrayOfNulls<View>(YIELDING_ROWS.size)
    private val rowTopMargins = IntArray(YIELDING_ROWS.size)
    private val restTimerPx = resources.getDimensionPixelSize(R.dimen.kiosk_rest_timer_height)
    private var dial: View? = null
    private var restTimer: View? = null

    /** How many of [yieldingRows], from the first, are folded. */
    private var foldedCount = 0

    /** Which of [yieldingRows] had no height at the last layout. */
    private val wasCollapsed = BooleanArray(YIELDING_ROWS.size)

    override fun onFinishInflate() {
        super.onFinishInflate()
        dial = findViewById(R.id.loadDialView)
        restTimer = findViewById(R.id.restTimerOverlay)
        YIELDING_ROWS.forEachIndexed { i, id ->
            val row: View? = findViewById(id)
            yieldingRows[i] = row
            rowTopMargins[i] = (row?.layoutParams as? MarginLayoutParams)?.topMargin ?: 0
        }
    }

    /**
     * Puts [rows] (children of this column) in this order, after the children not named. The views stay the same
     * ones, with their listeners and state. Only for when nobody can be lifting: a row under a finger would move.
     */
    fun arrange(rows: List<View>) {
        require(rows.toSet().size == rows.size && rows.all { it.parent === this }) { "not rows of this column" }
        val first = childCount - rows.size
        if (rows.indices.all { getChildAt(first + it) === rows[it] }) return
        rows.forEach { removeView(it) }
        rows.forEach { addView(it, it.layoutParams) }
    }

    /** [row] now sits inside [by], which is the child to fold; nothing else changes. */
    fun replaceRow(row: View, by: View) {
        val i = yieldingRows.indexOfFirst { it === row }
        if (i >= 0) yieldingRows[i] = by
    }

    /** A built screen's rows that may fold, first to fold first; null for today's screen. */
    private var builtRows: List<LayoutRowBox>? = null
    private var builtCollapsed = emptySet<LayoutRowBox>()
    private var builtFolded = emptySet<LayoutRowBox>()

    /**
     * For a built screen: true while the weight is or may be on. Folded rows then stay folded; more fold only if the
     * dial would get too small. Today's screen doesn't read this.
     */
    var holdFolds = false
        set(value) {
            if (field == value) return
            field = value
            if (!value && builtRows != null) requestLayout()
        }

    /** For a built screen: its own rows fold, in this order, in place of [YIELDING_ROWS]. */
    fun setFoldingRows(rows: List<LayoutRowBox>) {
        builtRows = rows
        requestLayout()
    }

    /** [onMeasure] for a built screen. Lint goes by this function's name, but only [onMeasure] calls it. */
    @SuppressLint("WrongCall")
    private fun measureBuilt(rows: List<LayoutRowBox>, widthMeasureSpec: Int, heightMeasureSpec: Int) {
        builtFolded = LayoutBoxMath.fold(
            rows,
            keep = if (holdFolds) builtFolded else emptySet(),
            fits = { folded ->
                rows.forEach { setFolded(it, it in folded) }
                forceDialMeasure()
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                dial.let { it == null || it.measuredHeight >= minDialPx }
            },
            takesRoom = { LayoutBoxMath.takesRoom(it.measuredHeight, it.foldedHeight) }
        )
    }

    /** Every view from the row up to here has to be measured again, or Android answers from its cache. */
    private fun setFolded(row: LayoutRowBox, folded: Boolean) {
        row.folded = folded
        var view: View? = row
        while (view != null && view !== this) {
            view.forceLayout()
            view = view.parent as? View
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        builtRows?.let { return measureBuilt(it, widthMeasureSpec, heightMeasureSpec) }
        foldedCount = 0
        for (i in yieldingRows.indices) setTopMargin(i, rowTopMargins[i])
        forceDialMeasure()
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val dial = dial ?: return
        while (dial.measuredHeight < minDialPx && foldedCount < yieldingRows.size) {
            val i = foldedCount++
            val row = yieldingRows[i] ?: continue
            if (row.visibility == View.GONE) continue
            if (foldedHeight(row) == 0) setTopMargin(i, 0)
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    /**
     * Makes every pass below measure the dial again. Android answers a height the load stage was measured at before
     * from its cache, without measuring the dial inside it, so [dial] would still have its size from an earlier pass:
     * rows then folded and came back in turn, and the dial was squeezed, whenever other text on the screen changed.
     */
    private fun forceDialMeasure() {
        var view = dial
        while (view != null && view !== this) {
            view.forceLayout()
            view = view.parent as? View
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        builtRows?.let { rows ->
            val collapsed = rows.filter { it.folded && !it.showsTimer }.toSet()
            (collapsed - builtCollapsed).forEach { cancelPress(it) }
            builtCollapsed = collapsed
            return
        }
        for (i in yieldingRows.indices) {
            val row = yieldingRows[i] ?: continue
            val collapsed = i < foldedCount && foldedHeight(row) == 0
            if (collapsed && !wasCollapsed[i]) cancelPress(row)
            wasCollapsed[i] = collapsed
        }
    }

    /** A button held while its row folds away would still click on release: Android keeps the touch. */
    private fun cancelPress(row: View) {
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        row.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    /** Set in place: this runs while measuring, so it must not request another layout. */
    private fun setTopMargin(index: Int, px: Int) {
        (yieldingRows[index]?.layoutParams as? MarginLayoutParams)?.topMargin = px
    }

    private fun isFolded(child: View): Boolean {
        for (i in 0 until foldedCount) if (yieldingRows[i] === child) return true
        return false
    }

    /** What a folded [row] keeps: nothing, or the rest timer's height for the slot holding a running one. */
    private fun foldedHeight(row: View): Int =
        if (row.id == R.id.telemetrySlot && restTimer?.visibility == View.VISIBLE) restTimerPx else 0

    override fun measureChildWithMargins(
        child: View,
        parentWidthMeasureSpec: Int,
        widthUsed: Int,
        parentHeightMeasureSpec: Int,
        heightUsed: Int
    ) {
        if (isFolded(child)) {
            // Its usual width, so its text isn't laid out again when it comes back
            val lp = child.layoutParams as MarginLayoutParams
            val sides = paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin + widthUsed
            child.measure(
                getChildMeasureSpec(parentWidthMeasureSpec, sides, lp.width),
                MeasureSpec.makeMeasureSpec(foldedHeight(child), MeasureSpec.EXACTLY)
            )
        } else {
            super.measureChildWithMargins(child, parentWidthMeasureSpec, widthUsed, parentHeightMeasureSpec, heightUsed)
        }
    }

    // The column doesn't clip its children, so a folded row's contents would still be painted.
    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean =
        if (isFolded(child) && foldedHeight(child) == 0) false else super.drawChild(canvas, child, drawingTime)

    internal companion object {
        /** Rows that give their height to the dial, first to fold first. */
        val YIELDING_ROWS = intArrayOf(R.id.routineProgressStrip, R.id.footerRow, R.id.telemetrySlot, R.id.musicDock, R.id.programStrip)
    }
}
