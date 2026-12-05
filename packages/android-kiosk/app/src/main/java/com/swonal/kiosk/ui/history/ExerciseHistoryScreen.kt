package com.swonal.kiosk.ui.history

import android.view.View

/** Exercise sub-screen (design §8). Placeholder: PR 10a replaces this file. */
class ExerciseHistoryScreen(private val exerciseId: String) : HistoryPage {
    override val title: String = "Exercise"

    override fun createView(host: HistoryHost, lifterId: String): View =
        comingSoonView(host, title, "Exercise history for $exerciseId.")
}
