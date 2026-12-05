package com.swonal.kiosk.ui.history

import android.view.View

/** PRs tab (design §9). Placeholder: PR 11 replaces this file. */
class PrsTab : HistoryPage {
    override val title: String = "PRs"

    override fun createView(host: HistoryHost, lifterId: String): View =
        comingSoonView(host, title, "Your PR timeline.")
}
