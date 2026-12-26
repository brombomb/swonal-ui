package com.swonal.kiosk.theme

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The part of a theme pack that can change layout: its UI font family and corner style. */
data class ThemeStyle(val fontFamily: ThemeFontFamily, val corners: ThemeCorners) {
    companion object {
        /** Inter with standard corners: Classic, and what shows until a pack's style may apply. */
        val DEFAULT = ThemeStyle(ThemeFontFamily.DEFAULT, ThemeCorners.DEFAULT)

        fun of(pack: ThemePack) = ThemeStyle(pack.fontFamily, pack.corners)
    }
}

/** This palette with [style]'s font family and corners (its colors unchanged). */
fun SwonalPalette.withStyle(style: ThemeStyle): SwonalPalette =
    if (fontFamily == style.fontFamily && corners == style.corners) this
    else copy(fontFamily = style.fontFamily, corners = style.corners)

/**
 * Holds a theme pack's font and corners back while the weight may be on.
 *
 * A different font changes text heights, so it can relayout the main screen: the exercise header
 * above the load stage is wrap_content, and the dial sizes to the height left, so the dial and its
 * WEIGHT OFF tap target could shrink or move under a lifter's hand. The active lifter's pack can
 * change without anyone touching Settings (Work-In rotation switches lifters after a set, possibly
 * with the weight still on), so the style the screens show changes only while
 * `SwonalRepository.themeStyleMayChange()` holds: a fresh frame reads the weight off, newer than any
 * Weight On tap or Smart Handle press and past its settle window, on a link that has reconciled its
 * first frame. Colors don't move anything and still change at once.
 *
 * Before the first confirmed-off frame of this process, nothing has been shown yet and the kiosk may
 * have restarted mid-set, so the screens show [ThemeStyle.DEFAULT] (Inter, standard corners: the
 * layout the safety work was checked against) and switch to the pack's style at the first frame that
 * allows it.
 *
 * State lives for the process, so a recreated activity shows the same style as before.
 */
object ThemeStyleGate {
    @Volatile private var current: ThemeStyle? = null
    private val shownState = MutableStateFlow(ThemeStyle.DEFAULT)

    /** The style every screen shows now. */
    val shown: ThemeStyle
        get() = current ?: ThemeStyle.DEFAULT

    /**
     * [shown] as a flow, for screens open over the main one (History, the music picker, Settings): a
     * held style released by a telemetry frame changes no UI state, so they redraw from this.
     */
    val shownFlow: StateFlow<ThemeStyle> = shownState.asStateFlow()

    /** Whether the screens show [pack]'s font and corners now. Allocation-free, for telemetry frames. */
    fun isShowing(pack: ThemePack): Boolean {
        val s = shown
        return s.fontFamily == pack.fontFamily && s.corners == pack.corners
    }

    /** Decides and records the style to show for [desired]; see [decide]. Main thread. */
    fun update(desired: ThemeStyle, weightConfirmedOff: Boolean): ThemeStyle =
        decide(current, desired, weightConfirmedOff).also {
            current = it
            shownState.value = it
        }

    /**
     * The style to show, given what [shown] now (null: nothing yet this process), the active pack's
     * [desired] style, and whether a live frame confirms the weight off: [desired] once confirmed
     * off, else whatever is showing (Inter / standard before anything has been shown).
     */
    fun decide(shown: ThemeStyle?, desired: ThemeStyle, weightConfirmedOff: Boolean): ThemeStyle = when {
        weightConfirmedOff -> desired
        shown != null -> shown
        else -> ThemeStyle.DEFAULT
    }

    /** For tests: forget what has been shown. */
    internal fun resetForTest() {
        current = null
        shownState.value = ThemeStyle.DEFAULT
    }
}
