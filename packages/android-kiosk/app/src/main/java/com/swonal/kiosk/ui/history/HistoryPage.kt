package com.swonal.kiosk.ui.history

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/** What the History screen gives each page. */
interface HistoryHost {
    val context: Context
    val palette: SwonalPalette
    val repo: SwonalRepository

    /**
     * This page's own scope: cancelled when the page is replaced (tab switch, sub-screen change,
     * lifter change) or the screen closes, so a stale load never lands. Do DB work on Dispatchers.IO.
     */
    val scope: CoroutineScope
    val navigator: HistoryNavigator
    fun dp(value: Int): Int

    /**
     * Shows [dialog] (a [HistoryModalDialog]) over History once per [tag]; never while weight is
     * engaged or after state is saved.
     */
    fun showDialog(dialog: DialogFragment, tag: String)
}

/**
 * One tab or sub-screen of the History screen. Each lives in its own file.
 *
 * [createView] is called each time the page is shown and whenever the selected lifter changes;
 * the returned view fills the area under the tab bar (scroll inside it if needed). Tab instances
 * live as long as the screen, so fields (e.g. the month shown) survive tab and lifter switches.
 * A sub-screen object lives as long as its back-stack entry, so Back returns to the same object;
 * keep its loaded range and scroll position in fields and restore them in [createView].
 */
interface HistoryPage {
    val title: String
    fun createView(host: HistoryHost, lifterId: String): View
}

/** One child scope per shown page: starting the next page cancels the previous page's work. */
class PageScopes {
    private var current: Job? = null

    fun next(parent: CoroutineScope): CoroutineScope {
        current?.cancel()
        val job = SupervisorJob(parent.coroutineContext[Job])
        current = job
        return CoroutineScope(parent.coroutineContext + job)
    }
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
