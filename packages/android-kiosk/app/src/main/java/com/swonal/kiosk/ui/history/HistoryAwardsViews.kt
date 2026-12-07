package com.swonal.kiosk.ui.history

import android.view.View
import android.view.ViewGroup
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
 * Keeps what the lifter is looking at in place when [added] has just appeared above it: once laid out, if
 * [added] starts above the top of the enclosing [ScrollView]'s viewport, the page scrolls down by its
 * height (with margins). Content the lifter can see the new view from (or nothing scrolled) moves as usual.
 */
internal fun keepContentInPlace(added: View) {
    added.post {
        var top = 0
        var child: View = added
        while (true) {
            top += child.top
            val parent = child.parent as? View ?: return@post
            if (parent is ScrollView) {
                val lp = added.layoutParams as? ViewGroup.MarginLayoutParams
                val height = added.height + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
                if (added.height > 0 && top < parent.scrollY) parent.scrollBy(0, height)
                return@post
            }
            child = parent
        }
    }
}
