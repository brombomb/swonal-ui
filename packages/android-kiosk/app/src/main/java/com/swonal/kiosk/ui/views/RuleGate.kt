package com.swonal.kiosk.ui.views

import android.annotation.SuppressLint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Takes [content]'s place in its parent, with its layout params, so a layout file's `when` can hide it without
 * touching [content]'s visibility, which stays the app's. Closed it is INVISIBLE: not drawn, tapped or read out, and
 * as large as before. While [content] is GONE the gate counts as GONE too, so it leaves no margins behind.
 */
@SuppressLint("ViewConstructor")
class RuleGate(content: View) : FrameLayout(content.context) {
    /** Null only while the view is being constructed, when Android may already ask for the visibility. */
    private var held: View? = null

    var isOpen = true
        private set

    init {
        val parent = content.parent as ViewGroup
        val index = parent.indexOfChild(content)
        val outer = content.layoutParams
        fun inside(size: Int) = if (size == LayoutParams.WRAP_CONTENT) size else LayoutParams.MATCH_PARENT
        parent.removeViewAt(index)
        addView(content, LayoutParams(inside(outer.width), inside(outer.height)))
        held = content
        parent.addView(this, index, outer)
    }

    override fun getVisibility(): Int {
        val content = held
        // Also while it is elsewhere (the volume row in its popup): the parent is then as it is without a gate.
        return if (content != null && (content.parent !== this || content.visibility == View.GONE)) View.GONE
        else super.getVisibility()
    }

    override fun getBaseline(): Int = held?.baseline ?: -1

    fun setOpen(open: Boolean) {
        if (open == isOpen) return
        isOpen = open
        // A button held while it goes would still click on release.
        if (!open) {
            val now = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        setVisibility(if (open) View.VISIBLE else View.INVISIBLE)
    }
}
