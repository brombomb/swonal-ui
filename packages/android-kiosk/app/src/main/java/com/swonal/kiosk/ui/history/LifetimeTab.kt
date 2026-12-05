package com.swonal.kiosk.ui.history

import android.view.View

/** Lifetime tab (design §11). Placeholder: PR 12 replaces this file. */
class LifetimeTab : HistoryPage {
    override val title: String = "Lifetime"

    override fun createView(host: HistoryHost, lifterId: String): View =
        comingSoonView(host, title, "Lifetime totals and year in review.")
}
