package com.swonal.kiosk.ui

import android.view.View

/**
 * One space of a built screen that holds both the arm diagram and the demo (`"then": "demo"`). Only visibility
 * changes, between VISIBLE and INVISIBLE, so nothing around it is moved or resized.
 */
class ArmDemoCell(
    private val space: View,
    private val diagram: View,
    private val demo: View,
    private val tap: View
) {
    val onScreen: Boolean get() = space.isShown

    fun onTapDemo(action: () -> Unit) = tap.setOnClickListener { action() }

    fun show(showDemo: Boolean) {
        val demoVisibility = if (showDemo) View.VISIBLE else View.INVISIBLE
        if (demo.visibility == demoVisibility) return
        demo.visibility = demoVisibility
        diagram.visibility = if (showDemo) View.INVISIBLE else View.VISIBLE
    }
}
