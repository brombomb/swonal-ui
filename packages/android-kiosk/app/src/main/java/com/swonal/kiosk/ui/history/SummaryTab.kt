package com.swonal.kiosk.ui.history

import android.view.View

/** Summary tab (design §6). Placeholder: PR 8 replaces this file. */
class SummaryTab : HistoryPage {
    override val title: String = "Summary"

    override fun createView(host: HistoryHost, lifterId: String): View =
        comingSoonView(host, title, "Week and month summaries and streaks.")
}
