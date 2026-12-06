package com.swonal.kiosk.ui.history

import android.view.View

/** Workout sub-screen (design §7). Placeholder: PR 9 replaces this file. */
class WorkoutDetailScreen(private val sessionId: String) : HistoryPage {
    override val title: String = "Workout"

    override fun createView(host: HistoryHost, lifterId: String): View =
        comingSoonView(host, title, "Workout detail for $sessionId.")
}
