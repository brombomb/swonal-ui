package com.swonal.kiosk.ui.history

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlinx.coroutines.CoroutineScope

/** What the History screen gives each page. */
interface HistoryHost {
    val context: Context
    val palette: SwonalPalette
    val repo: SwonalRepository

    /** Tied to the screen's view: cancelled when it closes. Do DB work on Dispatchers.IO. */
    val scope: CoroutineScope
    val navigator: HistoryNavigator
    fun dp(value: Int): Int
}

/**
 * One tab or sub-screen of the History screen. Each lives in its own file.
 *
 * [createView] is called each time the page is shown and whenever the selected lifter changes;
 * the returned view fills the area under the tab bar (scroll inside it if needed). Tab instances
 * live as long as the screen, so fields (e.g. the month shown) survive tab and lifter switches.
 * Sub-screens are rebuilt from their route when shown again.
 */
interface HistoryPage {
    val title: String
    fun createView(host: HistoryHost, lifterId: String): View
}

/** Placeholder body for pages not built yet. */
internal fun comingSoonView(host: HistoryHost, title: String, detail: String): View {
    val ctx = host.context
    val p = host.palette
    return LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(host.dp(24), host.dp(48), host.dp(24), host.dp(48))
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        addView(TextView(ctx).apply {
            text = title
            textSize = 22f
            typeface = SwonalFonts.interBlack(ctx)
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
        })
        addView(TextView(ctx).apply {
            text = "Coming soon — $detail"
            textSize = 14f
            setTextColor(p.textMuted)
            gravity = Gravity.CENTER
            setPadding(0, host.dp(8), 0, 0)
        })
    }
}
