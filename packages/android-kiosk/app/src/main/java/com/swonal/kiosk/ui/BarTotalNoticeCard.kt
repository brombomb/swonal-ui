package com.swonal.kiosk.ui

import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette

/**
 * The one-time Smart Bar note ([com.swonal.kiosk.model.BarTotalNotice]) as a card laid exactly over the exercise
 * heading card ([anchor]), never anywhere else: it covers no part of the load dial, WEIGHT OFF or the safety
 * banners above the heading, and showing or hiding it moves nothing (it is not in the layout's flow). It is not a
 * dialog: nothing waits for it, and the rest of the screen stays usable. It sits under the media stage and the lock
 * scrim ([belowLayer] and the layers after it), so those still cover it.
 */
internal class BarTotalNoticeCard(
    private val root: FrameLayout,
    private val anchor: View,
    private val belowLayer: View
) {
    private var card: LinearLayout? = null
    private var message: TextView? = null
    private var shownFor: String? = null

    /**
     * Asked before every frame while the card is up: the anchor can move or go out of sight with something above it,
     * which changes nothing in its own bounds or visibility.
     */
    private val follow = ViewTreeObserver.OnPreDrawListener {
        place()
        true
    }

    /** The lifter the card is up for, or null. */
    val lifter: String? get() = shownFor

    /** Shows [text] for [userId] ([onOk] when OK is tapped; the card then closes). */
    fun show(userId: String, text: String, palette: SwonalPalette, onOk: () -> Unit) {
        hide()
        val ctx = root.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val view = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = palette.dialogCardDrawable(d, 18f)
            setPadding(dp(22), dp(14), dp(16), dp(14))
            // Taps on the card stay on it (they don't reach the heading's buttons underneath).
            isClickable = true
            addView(TextView(ctx).apply {
                this.text = text
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = SwonalFonts.interBold(ctx)
                setTextColor(palette.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }.also { message = it })
            addView(TextView(ctx).apply {
                this.text = "OK"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = SwonalFonts.interExtraBold(ctx)
                setTextColor(palette.accentTextColor)
                background = palette.accentPillDrawable(d, 12f)
                minWidth = dp(88)
                minHeight = dp(48)
                isClickable = true
                isFocusable = true
                contentDescription = "OK, dismiss the bar total note"
                setOnClickListener {
                    hide()
                    onOk()
                }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginStart = dp(16)
                }
            })
        }
        root.addView(view, root.indexOfChild(belowLayer).coerceAtLeast(0), FrameLayout.LayoutParams(0, 0))
        card = view
        shownFor = userId
        anchor.viewTreeObserver.addOnPreDrawListener(follow)
        place()
    }

    /** Replaces the text of the card that is up (the lifter's unit changed); nothing when none is. */
    fun updateText(text: String) {
        val view = message ?: return
        if (view.text.toString() != text) view.text = text
    }

    fun hide() {
        card?.let { root.removeView(it) }
        card = null
        message = null
        shownFor = null
        anchor.viewTreeObserver.removeOnPreDrawListener(follow)
    }

    /** Lays the card over [anchor]'s bounds; hidden while the heading isn't on screen (a layout without it). */
    private fun place() {
        val view = card ?: return
        if (!anchor.isShown || anchor.width == 0 || anchor.height == 0) {
            view.visibility = View.GONE
            return
        }
        val a = IntArray(2).also { anchor.getLocationInWindow(it) }
        val r = IntArray(2).also { root.getLocationInWindow(it) }
        val lp = view.layoutParams as FrameLayout.LayoutParams
        val left = a[0] - r[0]
        val top = a[1] - r[1]
        if (lp.width != anchor.width || lp.height != anchor.height || lp.leftMargin != left || lp.topMargin != top) {
            lp.width = anchor.width
            lp.height = anchor.height
            lp.leftMargin = left
            lp.topMargin = top
            lp.gravity = Gravity.TOP or Gravity.START
            view.layoutParams = lp
        }
        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
    }
}
