package com.swonal.kiosk.ui

import android.annotation.SuppressLint
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.swonal.kiosk.layout.LayoutItem
import com.swonal.kiosk.layout.PanelBox
import com.swonal.kiosk.layout.PanelPlacement
import com.swonal.kiosk.layout.PanelText
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.theme.SwonalPalette

/** One of a built screen's panels: its button on the screen, and the card with its widgets, hidden until opened. */
class WidgetPanel(val spec: LayoutItem.Panel, val button: TextView, val card: ScrollView)

/**
 * Opens and closes a built screen's panels, one at a time. An open one never covers [keepClear] or its button
 * ([PanelPlacement]): it moves when a warning appears or anything else moves, and closes when no room is left.
 */
@SuppressLint("RtlHardcoded")
internal class PanelHost(
    private val root: ViewGroup,
    private val panels: List<WidgetPanel>,
    /** The weight control, the warnings, and whatever takes the whole screen: all looked at before every frame. */
    private val keepClear: List<View>,
    below: View,
    private val beforeOpen: () -> Unit,
    private val onNoRoom: () -> Unit,
    private val onEmpty: () -> Unit
) {
    private val density = root.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()

    private var open: WidgetPanel? = null
    private var placed = false
    private var palette: SwonalPalette? = null
    private var mode: String? = null
    private var accessory: String? = null
    private val watcher = ViewTreeObserver.OnPreDrawListener { place() }

    val isOpen: Boolean get() = open != null

    init {
        // In the app's own window, not a popup window: every touch then passes MainActivity.dispatchTouchEvent, which
        // closes a panel and hands the same touch on unchanged, so one tap on WEIGHT OFF always turns the weight off.
        panels.forEach { panel ->
            panel.card.visibility = View.GONE
            panel.card.elevation = 16f * density
            panel.card.isClickable = true
            panel.card.setPadding(dp(PADDING_DP), dp(PADDING_DP), dp(PADDING_DP), dp(PADDING_DP))
            // LEFT, not START: [PanelPlacement] counts from the left, also in a language read from the right.
            root.addView(panel.card, root.indexOfChild(below), FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT))
            panel.button.setOnClickListener { if (open === panel) close() else open(panel) }
            PressFeedback.attachSingle(panel.button)
        }
    }

    val buttons: List<TextView> get() = panels.map { it.button }

    private fun open(panel: WidgetPanel) {
        close()
        beforeOpen()
        val params = panel.card.layoutParams
        params.width = minOf(dp(WIDTH_DP), root.width - 2 * dp(MARGIN_DP))
        params.height = ViewGroup.LayoutParams.WRAP_CONTENT
        // Laid out first, so its height is known; shown once it has its place.
        panel.card.visibility = View.INVISIBLE
        panel.card.requestLayout()
        open = panel
        placed = false
        style()
        root.viewTreeObserver.addOnPreDrawListener(watcher)
    }

    /**
     * [cards] are what the lifter hides: a panel with nothing but those has no button. Its room stays, so nothing
     * moves with it.
     */
    fun hide(cards: Set<WorkoutCard>) = panels.forEach { panel ->
        val shown = panel.spec.shownWithout(cards)
        if (!shown && open === panel) close()
        val visibility = if (shown) View.VISIBLE else View.INVISIBLE
        if (panel.button.visibility != visibility) panel.button.visibility = visibility
    }

    /** Whether there was one to close. */
    fun close(): Boolean {
        val panel = open ?: return false
        open = null
        root.viewTreeObserver.removeOnPreDrawListener(watcher)
        cancelPress(panel.card)
        panel.card.visibility = View.GONE
        style()
        return true
    }

    /** A touch starting outside the open panel and its button closes the panel. The touch itself is left alone. */
    fun onTouchDown(screenX: Float, screenY: Float) {
        val panel = open ?: return
        fun View.has(): Boolean {
            if (visibility != View.VISIBLE) return false
            val at = IntArray(2)
            getLocationOnScreen(at)
            return screenX >= at[0] && screenX < at[0] + width && screenY >= at[1] && screenY < at[1] + height
        }
        if (!panel.card.has() && !panel.button.has()) close()
    }

    /** Puts the open panel where it covers nothing it mustn't. False: it has to be laid out again before it is drawn. */
    private fun place(): Boolean {
        val panel = open ?: return true
        val card = panel.card
        val content = card.getChildAt(0)
        if (content.width == 0 && !placed) return true
        // Nothing in it has anything to show now, such as music without a player.
        if (content.height == 0) {
            val never = !placed
            close()
            if (never) onEmpty()
            return true
        }
        val origin = IntArray(2)
        root.getLocationInWindow(origin)
        fun box(view: View): PanelBox {
            val at = IntArray(2)
            view.getLocationInWindow(at)
            val left = at[0] - origin[0]
            val top = at[1] - origin[1]
            return PanelBox(left, top, left + view.width, top + view.height)
        }
        // A button folded away or under the rest timer takes its panel with it.
        val spot = if (!panel.button.isShown || panel.button.height == 0) null else PanelPlacement.place(
            screenWidth = root.width,
            screenHeight = root.height,
            button = box(panel.button),
            width = card.layoutParams.width,
            height = content.height + card.paddingTop + card.paddingBottom,
            keepClear = keepClear.filter { it.isShown && it.height > 0 }.map(::box),
            margin = dp(MARGIN_DP),
            gap = dp(GAP_DP),
            minHeight = dp(MIN_HEIGHT_DP)
        )
        if (spot == null) {
            val never = !placed
            close()
            if (never) onNoRoom()
            return true
        }
        if (placed && (card.translationX != spot.left.toFloat() || card.translationY != spot.top.toFloat())) cancelPress(card)
        if (card.layoutParams.height != spot.height || card.height != spot.height) {
            // Not touchable until it has its new size: at its new place with the old one it could lie over WEIGHT OFF
            // and take the tap. Nothing is drawn in between, so nothing blinks.
            cancelPress(card)
            card.visibility = View.INVISIBLE
            card.layoutParams.height = spot.height
            card.requestLayout()
            return false
        }
        card.translationX = spot.left.toFloat()
        card.translationY = spot.top.toFloat()
        placed = true
        card.visibility = View.VISIBLE
        return true
    }

    /** A button held while its panel moves or goes would still click on release. */
    private fun cancelPress(view: View) {
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        view.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    fun applyPalette(p: SwonalPalette) {
        palette = p
        style()
    }

    fun showMode(value: String) {
        mode = value
        label()
    }

    fun showAccessory(value: String) {
        accessory = value
        label()
    }

    private fun label() {
        panels.forEach {
            val text = PanelText.button(it.spec, mode, accessory)
            if (it.button.text.toString() != text) it.button.text = text
        }
    }

    private fun style() {
        val p = palette ?: return
        panels.forEach {
            it.button.background =
                if (it === open) p.accentMutedDrawable(density, 12f, 1.8f) else p.elevatedPillDrawable(density, 12f)
            it.button.setTextColor(p.textPrimary)
            it.card.background = p.panelCardDrawable(density, 16f)
        }
    }

    private companion object {
        /** As wide as the volume popup, which also takes the widest row of buttons. */
        const val WIDTH_DP = 560
        const val PADDING_DP = 12
        const val MARGIN_DP = 16
        const val GAP_DP = 8

        /** Less than this and a panel doesn't open. */
        const val MIN_HEIGHT_DP = 160
    }
}
