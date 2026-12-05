package com.swonal.kiosk.ui.history

import android.view.View

/** Exercises tab (design §8). Placeholder: PR 10a replaces this file. */
class ExercisesTab : HistoryPage {
    override val title: String = "Exercises"

    override fun createView(host: HistoryHost, lifterId: String): View =
        comingSoonView(host, title, "Every exercise you've done.")
}
