package com.swonal.kiosk.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.ModeFanoutEvent
import com.swonal.kiosk.model.ModeIconKey
import com.swonal.kiosk.model.ModeIconSpec
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.util.IdleActivityTracker
import java.util.Locale

/**
 * Tap-to-expand monotone icon fan-out for lift modes when compact icon mode is enabled.
 *
 * Safety invariants:
 * - Never opens when [isWeightEngaged] is true.
 * - Non-focusable `PopupWindow` (`isOutsideTouchable = true`) so any tap outside closes it and
 *   still reaches `WEIGHT OFF` underneath.
 * - Never overlaps any view in [keepClear] (`centerLoadStage` / `loadDialView` and safety banners):
 *   measures before showing, aligns above/within the setup area if needed, refuses to open if no
 *   clear position exists, and auto-dismisses if a layout change causes overlap.
 * - Auto-dismisses on mode selection, outside tap, inactivity timeout, or weight engagement.
 */
internal class ModeFanoutPopup(
    private val keepClear: List<View>,
    private val isWeightEngaged: () -> Boolean,
    private val onSelectMode: (String) -> Unit,
    private val onStepModifier: (Int) -> Unit
) {
    enum class ShowResult { SHOWN, CLOSED, BLOCKED_WEIGHT, NO_ROOM }

    data class Snapshot(
        val activeMode: String,
        val modifierPct: Int,
        val experimentalEnabled: Boolean
    )

    private var popup: PopupWindow? = null
    private var rootContainer: LinearLayout? = null
    private var lastDismissAtMs = 0L
    private var layoutWatcher: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var watchedAnchor: View? = null
    private var currentPopupTop = 0
    private var currentPopupHeight = 0
    private var currentSnapshot = Snapshot(ModeCombos.STANDARD, 0, false)
    private var currentPalette: SwonalPalette? = null
    private val autoClose = Runnable { dismiss() }

    val isShowing: Boolean get() = popup?.isShowing == true

    fun toggle(anchor: View, snapshot: Snapshot, palette: SwonalPalette): ShowResult {
        if (isWeightEngaged()) {
            dismiss()
            return ShowResult.BLOCKED_WEIGHT
        }
        val next = ModeIconSpec.nextExpanded(isShowing, ModeFanoutEvent.TOGGLE, weightEngaged = false)
        if (!next) {
            dismiss()
            return ShowResult.CLOSED
        }
        if (SystemClock.uptimeMillis() - lastDismissAtMs < REOPEN_GUARD_MS) return ShowResult.CLOSED
        return show(anchor, snapshot, palette)
    }

    fun updateIfShowing(snapshot: Snapshot, palette: SwonalPalette) {
        currentSnapshot = snapshot
        currentPalette = palette
        if (isWeightEngaged()) {
            dismiss()
            return
        }
        val container = rootContainer ?: return
        if (!isShowing) return
        populate(container, snapshot, palette)
    }

    fun show(anchor: View, snapshot: Snapshot, palette: SwonalPalette): ShowResult {
        if (isWeightEngaged()) return ShowResult.BLOCKED_WEIGHT
        if (isShowing) {
            updateIfShowing(snapshot, palette)
            return ShowResult.SHOWN
        }
        if (!anchor.isAttachedToWindow) return ShowResult.NO_ROOM
        currentSnapshot = snapshot
        currentPalette = palette

        val ctx = anchor.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = palette.solidSurfaceDrawable(d, 16f, palette.borderTopHighlight)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        populate(container, snapshot, palette)

        val screenWidth = ctx.resources.displayMetrics.widthPixels
        val widthPx = minOf(dp(440), screenWidth - dp(24))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val popupHeight = container.measuredHeight
        val anchorLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)

        // Prefer dropping just under the collapsed pill; if that would overlap the load stage or a
        // safety banner, anchor above the bottom of the anchor so it stays cleanly above WEIGHT OFF.
        val belowTop = anchorLoc[1] + anchor.height + dp(GAP_DP)
        val alignedAboveTop = maxOf(dp(8), anchorLoc[1] + anchor.height - popupHeight)
        val chosenTop = when {
            !overlapsKeepClear(belowTop, popupHeight) -> belowTop
            !overlapsKeepClear(alignedAboveTop, popupHeight) -> alignedAboveTop
            else -> return ShowResult.NO_ROOM
        }

        val leftPx = (anchorLoc[0] + anchor.width - widthPx).coerceIn(dp(12), maxOf(dp(12), screenWidth - widthPx - dp(12)))
        currentPopupTop = chosenTop
        currentPopupHeight = popupHeight
        rootContainer = container

        popup = PopupWindow(container, widthPx, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 16f * d
            isOutsideTouchable = true
            setTouchInterceptor { _, _ ->
                IdleActivityTracker.noteActivity()
                scheduleAutoClose(container)
                false
            }
            setOnDismissListener {
                lastDismissAtMs = SystemClock.uptimeMillis()
                container.removeCallbacks(autoClose)
                stopWatchingLayout()
                rootContainer = null
                popup = null
            }
        }
        popup?.showAtLocation(anchor, Gravity.TOP or Gravity.START, leftPx, chosenTop)

        val watcher = ViewTreeObserver.OnGlobalLayoutListener {
            if (isShowing && (isWeightEngaged() || overlapsKeepClear(currentPopupTop, currentPopupHeight))) {
                dismiss()
            }
        }
        anchor.viewTreeObserver.addOnGlobalLayoutListener(watcher)
        watchedAnchor = anchor
        layoutWatcher = watcher
        scheduleAutoClose(container)
        return ShowResult.SHOWN
    }

    fun dismiss() {
        rootContainer?.removeCallbacks(autoClose)
        popup?.dismiss()
    }

    private fun populate(container: LinearLayout, snapshot: Snapshot, palette: SwonalPalette) {
        val ctx = container.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        container.removeAllViews()

        val norm = snapshot.activeMode.lowercase(Locale.US)
        val weightPart = ModeCombos.weightPart(norm)
        val assistPart = ModeCombos.assistPart(norm)

        container.addView(sectionHeader(ctx, "MODE · pick one", palette, d))

        val weightRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val weightModes = listOf(
            Triple("standard", "Standard", ModeIconKey.STANDARD),
            Triple("eccentric", "Eccentric", ModeIconKey.ECCENTRIC),
            Triple("chains", "Chains", ModeIconKey.CHAINS),
            Triple("smart_flex", "Smart Flex", ModeIconKey.SMART_FLEX)
        )
        weightModes.forEachIndexed { idx, (id, label, iconKey) ->
            val selected = weightPart == id
            weightRow.addView(
                modeIconTile(ctx, iconKey, label, selected, palette, d) {
                    onSelectMode(id)
                    if (!ModeIconSpec.nextExpanded(isShowing, ModeFanoutEvent.SELECT_MODE, isWeightEngaged())) {
                        dismiss()
                    }
                },
                LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                    if (idx < weightModes.lastIndex) marginEnd = dp(6)
                }
            )
        }
        container.addView(weightRow)

        container.addView(
            sectionHeader(ctx, "ASSIST · optional, adds to mode", palette, d).apply {
                (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(10)
            }
        )
        val assistRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val assists = listOf(
            Triple("spotter", "Spotter", ModeIconKey.SPOTTER),
            Triple("burnout", "Burnout", ModeIconKey.BURNOUT)
        )
        assists.forEachIndexed { idx, (id, label, iconKey) ->
            val selected = assistPart == id
            assistRow.addView(
                modeIconTile(ctx, iconKey, label, selected, palette, d) {
                    onSelectMode(id)
                    if (!ModeIconSpec.nextExpanded(isShowing, ModeFanoutEvent.SELECT_MODE, isWeightEngaged())) {
                        dismiss()
                    }
                },
                LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                    if (idx < assists.lastIndex) marginEnd = dp(6)
                }
            )
        }
        container.addView(assistRow)

        if (Units.modeSupportsModifier(norm)) {
            val effPct = Units.effectiveModifierPct(norm, snapshot.modifierPct)
            val sign = if (norm == "eccentric_reduction") "-" else "+"
            val modRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            val labelTv = TextView(ctx).apply {
                text = "MODIFIER"
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.textMuted)
            }
            val minusBtn = modifierStepButton(ctx, "-5%", "Decrease mode percentage", palette, d) {
                onStepModifier(-5)
            }
            val pctTv = TextView(ctx).apply {
                text = "$sign$effPct%"
                textSize = 14f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.accentTextColor)
                gravity = Gravity.CENTER
                minWidth = dp(56)
            }
            val plusBtn = modifierStepButton(ctx, "+5%", "Increase mode percentage", palette, d) {
                onStepModifier(5)
            }
            modRow.addView(labelTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            modRow.addView(minusBtn, LinearLayout.LayoutParams(dp(56), dp(48)))
            modRow.addView(pctTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            })
            modRow.addView(plusBtn, LinearLayout.LayoutParams(dp(56), dp(48)))
            container.addView(modRow)
        }

        if (snapshot.experimentalEnabled) {
            container.addView(
                sectionHeader(ctx, "EXPERIMENTAL", palette, d).apply {
                    setTextColor(if (palette.isDark) 0xFFFBBF24.toInt() else 0xFFB45309.toInt())
                    (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(10)
                }
            )
            val expModes = listOf(
                "bell_eccentric" to "Bell + Ecc",
                "reverse_chains_eccentric" to "Rev Chains + Ecc",
                "chains_eccentric" to "Chains + Ecc",
                "quadratic_eccentric" to "Quad + Ecc",
                "perturbation" to "Perturbation",
                "reverse_chains" to "Rev Chains",
                "eccentric_reduction" to "Ecc Reduction"
            )
            expModes.chunked(3).forEach { chunk ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                }
                chunk.forEachIndexed { idx, (id, label) ->
                    val selected = norm == id
                    val chip = TextView(ctx).apply {
                        text = label
                        textSize = 11f
                        setTypeface(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        maxLines = 1
                        isClickable = true
                        isFocusable = true
                        background = if (selected) palette.accentPillDrawable(d, 10f) else palette.elevatedPillDrawable(d, 10f)
                        setTextColor(if (selected) palette.accentTextColor else palette.textPrimary)
                        contentDescription = label
                        setOnClickListener {
                            onSelectMode(id)
                            dismiss()
                        }
                    }
                    row.addView(
                        chip,
                        LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                            if (idx < chunk.lastIndex) marginEnd = dp(6)
                        }
                    )
                }
                container.addView(row)
            }
        }
    }

    private fun sectionHeader(ctx: Context, title: String, palette: SwonalPalette, d: Float): TextView =
        TextView(ctx).apply {
            text = title
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

    private fun modeIconTile(
        ctx: Context,
        iconKey: ModeIconKey,
        label: String,
        selected: Boolean,
        palette: SwonalPalette,
        d: Float,
        onClick: () -> Unit
    ): LinearLayout {
        fun dp(v: Int) = (v * d).toInt()
        val fgColor = if (selected) palette.accentTextColor else palette.textPrimary
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            isSelected = selected
            contentDescription = label
            background = if (selected) palette.accentPillDrawable(d, 12f) else palette.elevatedPillDrawable(d, 12f)
            setPadding(dp(4), dp(6), dp(4), dp(6))
            setOnClickListener { onClick() }

            addView(
                ImageView(ctx).apply {
                    setImageResource(iconKey.drawableRes)
                    setColorFilter(fgColor, PorterDuff.Mode.SRC_IN)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(22), dp(22))
            )
            addView(
                TextView(ctx).apply {
                    text = label
                    textSize = 10.5f
                    maxLines = 1
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (selected) fgColor else ColorMath.withAlpha(palette.textPrimary, 0.85f))
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                }
            )
        }
    }

    private fun modifierStepButton(
        ctx: Context,
        label: String,
        description: String,
        palette: SwonalPalette,
        d: Float,
        onClick: () -> Unit
    ): TextView = TextView(ctx).apply {
        text = label
        textSize = 12f
        typeface = Typeface.MONOSPACE
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        contentDescription = description
        background = palette.elevatedPillDrawable(d, 10f)
        setTextColor(palette.textPrimary)
        setOnClickListener { onClick() }
    }

    private fun overlapsKeepClear(top: Int, height: Int): Boolean {
        val bottom = top + height
        val loc = IntArray(2)
        return keepClear.any { v ->
            if (!v.isShown || v.height <= 0) return@any false
            v.getLocationInWindow(loc)
            loc[1] < bottom && loc[1] + v.height > top
        }
    }

    private fun stopWatchingLayout() {
        val watcher = layoutWatcher ?: return
        watchedAnchor?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(watcher)
        layoutWatcher = null
        watchedAnchor = null
    }

    private fun scheduleAutoClose(target: View) {
        target.removeCallbacks(autoClose)
        target.postDelayed(autoClose, AUTO_CLOSE_MS)
    }

    companion object {
        private const val GAP_DP = 6
        private const val AUTO_CLOSE_MS = 12_000L
        private const val REOPEN_GUARD_MS = 250L
    }
}
