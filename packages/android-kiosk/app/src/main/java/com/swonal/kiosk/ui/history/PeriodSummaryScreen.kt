package com.swonal.kiosk.ui.history

import android.view.View

/** Summary sub-screen (design §6). Placeholder: PR 8 replaces this file. */
class PeriodSummaryScreen(private val kind: PeriodKind, private val anchorMs: Long) : HistoryPage {
    override val title: String = "Summary"

    override fun createView(host: HistoryHost, lifterId: String): View =
        comingSoonView(host, title, "${kind.name.lowercase()} summary around $anchorMs.")
}
