package com.swonal.kiosk.ui

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.util.IdleActivityTracker

/**
 * The audio bar's DEVICE volume + Voice row in a small popup under the top bar, for lifters whose
 * audio layout is "Speaker button". The row itself (with its listeners and styling) moves from the
 * dock into the popup while it is open and back when it closes, so there is one volume control.
 *
 * The popup is not focusable: a tap outside it closes it and still reaches the screen underneath
 * (the WEIGHT OFF dial included). It closes after [AUTO_CLOSE_MS] without a touch, when the caller
 * reports the weight coming on, or via [dismiss]. It never reaches down to [keepClearOf] (the load
 * stage): if it would, it isn't shown.
 */
internal class AudioControlsPopup(
    private val dock: ViewGroup,
    private val row: View,
    private val keepClearOf: View
) {
    private var popup: PopupWindow? = null
    private var rowIndex = -1
    private var rowParams: ViewGroup.LayoutParams? = null
    private var rowVisibility = View.VISIBLE
    private val autoClose = Runnable { dismiss() }

    val isShowing: Boolean get() = popup?.isShowing == true

    fun toggle(anchor: View, palette: SwonalPalette) {
        if (isShowing) dismiss() else show(anchor, palette)
    }

    fun show(anchor: View, palette: SwonalPalette) {
        if (isShowing || !anchor.isAttachedToWindow) return
        val ctx = anchor.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = palette.solidSurfaceDrawable(d, 16f, palette.borderTopHighlight)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val widthPx = minOf(dp(560), ctx.resources.displayMetrics.widthPixels - dp(32))

        // Move the row from the dock into the popup.
        rowIndex = dock.indexOfChild(row)
        rowParams = row.layoutParams
        rowVisibility = row.visibility
        dock.removeView(row)
        row.visibility = View.VISIBLE
        container.addView(
            row,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Never over the load stage: measure first and refuse if it would reach it.
        container.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val anchorLoc = IntArray(2).also { anchor.getLocationInWindow(it) }
        val stageLoc = IntArray(2).also { keepClearOf.getLocationInWindow(it) }
        val popupBottom = anchorLoc[1] + anchor.height + dp(GAP_DP) + container.measuredHeight
        if (keepClearOf.height > 0 && popupBottom >= stageLoc[1]) {
            restoreRow(container)
            return
        }

        popup = PopupWindow(container, widthPx, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 16f * d
            isOutsideTouchable = true
            setTouchInterceptor { _, _ ->
                IdleActivityTracker.noteActivity()
                scheduleAutoClose()
                false
            }
            setOnDismissListener {
                restoreRow(container)
                popup = null
            }
        }
        popup?.showAsDropDown(anchor, 0, dp(GAP_DP), Gravity.END)
        scheduleAutoClose()
    }

    fun dismiss() {
        popup?.dismiss()
    }

    private fun scheduleAutoClose() {
        row.removeCallbacks(autoClose)
        row.postDelayed(autoClose, AUTO_CLOSE_MS)
    }

    private fun restoreRow(container: ViewGroup) {
        row.removeCallbacks(autoClose)
        if (row.parent === container) container.removeView(row)
        if (row.parent == null) {
            val index = rowIndex.takeIf { it in 0..dock.childCount } ?: dock.childCount
            dock.addView(row, index, rowParams ?: row.layoutParams)
            row.visibility = rowVisibility
        }
    }

    companion object {
        const val AUTO_CLOSE_MS = 8_000L
        private const val GAP_DP = 8
    }
}
