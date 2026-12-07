package com.swonal.kiosk.ui.history

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ScrollView

/*
 * View helpers shared by the awards shown in History's pages (workout detail's card, the Lifetime line).
 */

/**
 * Makes [view] one TalkBack stop that reads [sentence]. A group's children are hidden from accessibility,
 * so their pieces aren't read again one by one. Nothing is made focusable: neither view is tappable.
 */
internal fun readAsOneStop(view: View, sentence: String) {
    view.contentDescription = sentence
    view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) {
            view.getChildAt(i).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    }
}

/** [shown] as TalkBack should hear it: without the " · " separators, which it would read out. */
internal fun spokenText(shown: String): String = shown.replace(" · ", ", ")

/**
 * Keeps what the lifter is looking at in place when [added] has just appeared above it: once laid out (just
 * before the next draw), if [added] starts above the top of the enclosing [ScrollView]'s viewport, the page
 * scrolls down by its height with margins ([scrollCorrection]). Content the lifter can see the new view from
 * (or nothing scrolled) moves as usual. Call it right after [added] is added or shown. It checks once: the
 * listener goes at the first pre-draw, or when [added] leaves the window before one.
 */
internal fun keepContentInPlace(added: View) {
    val observer = added.viewTreeObserver
    val once = object : ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
        override fun onPreDraw(): Boolean {
            stop()
            if (added.visibility == View.VISIBLE) scrollPastIfAbove(added)
            return true
        }

        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) = stop()

        fun stop() {
            added.removeOnAttachStateChangeListener(this)
            // The observer it was added to; once merged into the window's (dead), the live one holds it.
            (if (observer.isAlive) observer else added.viewTreeObserver).removeOnPreDrawListener(this)
        }
    }
    observer.addOnPreDrawListener(once)
    added.addOnAttachStateChangeListener(once)
}

private fun scrollPastIfAbove(added: View) {
    var top = 0
    var child: View = added
    while (true) {
        top += child.top
        val parent = child.parent as? View ?: return
        if (parent is ScrollView) {
            val lp = added.layoutParams as? ViewGroup.MarginLayoutParams
            val by = scrollCorrection(top, added.height, lp?.topMargin ?: 0, lp?.bottomMargin ?: 0, parent.scrollY)
            if (by > 0) parent.scrollBy(0, by)
            return
        }
        child = parent
    }
}

/**
 * How far to scroll so the content in view stays put when a view [height] px tall (plus its margins) has
 * appeared at [top] within the scrolled content: all of it when it starts above the viewport's top
 * ([scrollY]), else 0. Also 0 before the view has a height.
 */
internal fun scrollCorrection(top: Int, height: Int, topMargin: Int, bottomMargin: Int, scrollY: Int): Int =
    if (height > 0 && top < scrollY) height + topMargin + bottomMargin else 0
