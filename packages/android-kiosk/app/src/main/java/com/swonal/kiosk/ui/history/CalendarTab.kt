package com.swonal.kiosk.ui.history

import android.view.View

/** Calendar tab (design §5). Placeholder: PR 7 replaces this file. */
class CalendarTab : HistoryPage {
    override val title: String = "Calendar"

    override fun createView(host: HistoryHost, lifterId: String): View =
        comingSoonView(host, title, "Month calendar of your workouts.")
}
