package com.swonal.kiosk.ui

import android.util.TypedValue
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.R
import com.swonal.kiosk.model.ElementAppearance
import kotlin.math.roundToInt

/** Captures stock measurements once. Workout logic keeps ownership of visibility and listeners. */
internal class StockWorkoutElements(private val root: ViewGroup) {
    data class Entry(val key: String, val label: String, val ancestors: List<String>, val fixed: Boolean)

    private val entriesByKey = linkedMapOf<String, Entry>()
    val entries: Collection<Entry> get() = entriesByKey.values
    private val measurements = mutableListOf<Measurement>()
    private var applied: Map<String, ElementAppearance> = emptyMap()
    private var checkingFit = false
    private var layoutDirty = true
    private val changedLayout = ViewTreeObserver.OnGlobalLayoutListener { layoutDirty = true }
    private val protectedViews = listOf(R.id.loadDialView, R.id.btnQuickPrefs, R.id.btnHardwareStatus,
        R.id.safetyCutoutBanner, R.id.bootMotorNoticeBanner).mapNotNull { root.findViewById<View>(it) }
    private val bounds = Rect()
    private val fitCheck = ViewTreeObserver.OnPreDrawListener {
        if (!layoutDirty || root.width == 0 || root.height == 0) return@OnPreDrawListener true
        layoutDirty = false
        if (protectedViews.all(::fitsOnScreen)) return@OnPreDrawListener true
        // This state or viewport has insufficient room. Reflow before drawing the unsafe layout.
        stopCheckingFit()
        render(applied, allowGrowth = false)
        false
    }

    private fun fitsOnScreen(view: View): Boolean {
        if (!view.isShown) return true
        bounds.set(0, 0, view.width, view.height)
        root.offsetDescendantRectToMyCoords(view, bounds)
        val touch = (48 * view.resources.displayMetrics.density).roundToInt()
        if (view.id == R.id.loadDialView && minOf(bounds.height(), bounds.width()) < touch) return false
        return !bounds.isEmpty && bounds.left >= 0 && bounds.top >= 0 &&
            bounds.right <= root.width && bounds.bottom <= root.height &&
            view.getLocalVisibleRect(bounds) && bounds.width() == view.width && bounds.height() == view.height
    }

    fun stopCheckingFit() {
        if (!checkingFit) return
        root.viewTreeObserver.removeOnGlobalLayoutListener(changedLayout)
        root.viewTreeObserver.removeOnPreDrawListener(fitCheck)
        checkingFit = false
    }

    init {
        // Keep a recovery path into the editor as well as the existing load controls and alerts.
        // Structural ancestors stay in place, but their optional children can still be edited.
        val containers = setOf("mainColumn", "topStatusBar", "centerLoadStage", "setControlDeck")
        val protected = setOf(
            "loadDialView", "tvWeightCenterInfo", "btnQuickPrefs", "btnHardwareStatus",
            "safetyCutoutBanner", "bootMotorNoticeBanner", "btnCancelAutoComplete", "musicErrorRow"
        )
        fun visit(view: View, ancestors: List<String>, inheritedLock: Boolean) {
            val key = if (view.id == View.NO_ID) null else
                runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
            val locked = inheritedLock || key in protected
            val path = if (key != null) ancestors + key else ancestors
            if (key != null) {
                val raw = key.replace(Regex("^(?:btn|tv|iv|pv)(?=[A-Z])"), "")
                    .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
                val label = LABELS[key] ?: raw.replaceFirstChar { it.uppercaseChar() }
                entriesByKey[key] = Entry(key, label, ancestors, locked || key in containers)
            }
            if (view !== root && !locked) measurements.add(Measurement(view, path))
            // Third-party media widgets own their internal control and surface hierarchy.
            if (view is ViewGroup && key != "pvFormDemo") {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), path, locked)
            }
        }
        visit(root, emptyList(), false)
        val fixedAncestors = entries.filter { it.key in protected }.flatMap { it.ancestors }.toSet()
        fixedAncestors.forEach { key -> entriesByKey[key]?.let { entriesByKey[key] = it.copy(fixed = true) } }
    }

    fun apply(choices: Map<String, ElementAppearance>) {
        if (applied == choices) return
        stopCheckingFit()
        applied = choices
        val grow = choices.any { (key, style) -> style.percent > 100 && entriesByKey[key]?.fixed == false }
        if (grow) {
            checkingFit = true
            layoutDirty = true
            root.viewTreeObserver.addOnGlobalLayoutListener(changedLayout)
            root.viewTreeObserver.addOnPreDrawListener(fitCheck)
        }
        render(choices, allowGrowth = grow)
    }

    private fun render(choices: Map<String, ElementAppearance>, allowGrowth: Boolean) {
        val allowed = choices.filterKeys { entriesByKey[it]?.fixed == false }
        for (node in measurements) node.apply(allowed, allowGrowth)
    }

    private class Measurement(val view: View, val path: List<String>) {
        private val original = view.layoutParams
        private val width = original.width
        private val height = original.height
        private val weight = (original as? LinearLayout.LayoutParams)?.weight
        private val textPx = (view as? TextView)?.textSize
        private val padding = intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        private val margins = (original as? ViewGroup.MarginLayoutParams)?.let {
            intArrayOf(it.leftMargin, it.topMargin, it.rightMargin, it.bottomMargin, it.marginStart, it.marginEnd)
        }
        private val relativeMargins = (original as? ViewGroup.MarginLayoutParams)?.isMarginRelative == true
        private val accessible = view.importantForAccessibility
        private val focusable = view.isFocusable
        private val touchFocusable = view.isFocusableInTouchMode
        private val touchFloor = (48 * view.resources.displayMetrics.density).roundToInt()
        private var lastPercent = 100
        private var wasHidden = false

        fun apply(choices: Map<String, ElementAppearance>, allowGrowth: Boolean) {
            // A child override controls its own size, while minimizing a parent hides the subtree.
            val requested = path.asReversed().firstNotNullOfOrNull { choices[it]?.percent } ?: 100
            val percent = if (allowGrowth) requested else minOf(requested, 100)
            val hidden = path.any { choices[it]?.minimized == true }
            if (percent == lastPercent && hidden == wasHidden) return
            val params = view.layoutParams
            fun scaled(n: Int) = (n * percent / 100f).roundToInt()
            fun dimension(n: Int): Int {
                if (hidden) return 0
                if (n <= 0) return n
                val minimum = if (view.isClickable || view.isFocusable) minOf(touchFloor, n) else 1
                return scaled(n).coerceAtLeast(minimum)
            }
            params.width = dimension(width)
            params.height = dimension(height)
            if (params is LinearLayout.LayoutParams && weight != null) {
                params.weight = when {
                    hidden -> 0f
                    (view.parent as? LinearLayout)?.orientation == LinearLayout.HORIZONTAL -> weight * percent / 100f
                    else -> weight
                }
            }
            if (params is ViewGroup.MarginLayoutParams && margins != null) {
                fun margin(i: Int) = if (hidden) 0 else scaled(margins[i])
                params.setMargins(margin(0), margin(1), margin(2), margin(3))
                if (relativeMargins) {
                    params.marginStart = margin(4)
                    params.marginEnd = margin(5)
                }
            }
            if (view is TextView && textPx != null && lastPercent != percent) {
                view.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx * percent / 100f)
            }
            if (lastPercent != percent) {
                view.setPadding(scaled(padding[0]), scaled(padding[1]), scaled(padding[2]), scaled(padding[3]))
            }
            view.importantForAccessibility = if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else accessible
            if (hidden != wasHidden) {
                view.isFocusableInTouchMode = !hidden && touchFocusable
                view.isFocusable = !hidden && focusable
            }
            view.layoutParams = params
            lastPercent = percent
            wasHidden = hidden
        }
    }

    companion object {
        private val LABELS = mapOf(
            "mainColumn" to "Workout screen", "exerciseHeaderCard" to "Exercise header",
            "centerLoadStage" to "Weight controls", "topStatusBar" to "Status bar",
            "stepperDemoRow" to "Navigation and demo", "telemetryStrip" to "Live telemetry",
            "setControlDeck" to "Set controls", "musicDock" to "Music and audio",
            "pvFormDemo" to "Demo video", "ivFormDemo" to "Demo image",
            "tvCompletedReps" to "Completed reps", "tvTargetReps" to "Target reps"
        )
    }
}
