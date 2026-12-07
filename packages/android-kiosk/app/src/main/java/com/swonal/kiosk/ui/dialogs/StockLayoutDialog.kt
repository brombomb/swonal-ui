package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.os.bundleOf
import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.model.ElementAppearance
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayoutCodec
import com.swonal.kiosk.model.editElement
import com.swonal.kiosk.ui.MainActivity
import com.swonal.kiosk.ui.StockWorkoutElements

class StockLayoutDialog : BaseSwonalDialog() {
    override val isFullScreen = true
    private val host get() = requireActivity() as MainActivity
    private val profile get() = requireArguments().getString("profile").orEmpty()
    private val theme get() = requireArguments().getString("theme").orEmpty()
    private var choices = emptyMap<String, ElementAppearance>()
    private val revealCards = mutableSetOf<WorkoutCard>()
    private var section: String? = null
    private var selected: String? = null
    private var picking = false
    private lateinit var list: LinearLayout

    internal fun allowed(): Boolean {
        val ui = repo.uiStateFlow.value
        return ui.activeUser?.id == profile && ui.activeThemeMode == theme &&
            !ui.authRequired && !ui.authChecking && !repo.isWeightCurrentlyEngaged() && repo.workoutScreenMayChange()
    }

    override fun onStart() {
        super.onStart()
        host.layoutEditorStarted(this)
        observePermission.run()
    }

    private val observePermission = object : Runnable {
        override fun run() {
            if (!isAdded) return
            if (!allowed()) dismissAllowingStateLoss() else view?.postDelayed(this, 250L)
        }
    }

    override fun onStop() {
        view?.removeCallbacks(observePermission)
        host.layoutEditorStopped(this)
        super.onStop()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val current = repo.uiStateFlow.value.workoutLayout
        choices = savedInstanceState?.getString("draft")?.let { WorkoutLayoutCodec.decode(it).elements(theme) }
            ?: current.elements(theme)
        section = savedInstanceState?.getString("section")
        savedInstanceState?.getStringArrayList("reveals")?.mapNotNullTo(revealCards) { WorkoutCard.fromWire(it) }
        val root = createFullScreenRoot()
        root.addView(createFullScreenHeader("Edit workout layout", repo.uiStateFlow.value.activeUser?.name))
        val (scroll, body) = createFullScreenScrollBody()
        list = body
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = LinearLayout(requireContext())
        fun action(label: String, click: () -> Unit) {
            actions.addView(makePillButton(label) { click() }, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        action("Reset elements") { choices = emptyMap(); revealCards.clear(); render() }
        action("Save layout") {
            if (allowed()) {
                var updated = repo.uiStateFlow.value.workoutLayout.withElements(theme, choices)
                for (card in revealCards) updated = updated.with(card, CardMode.SHOWN)
                repo.setWorkoutLayout(profile, updated)
            }
            dismissAllowingStateLoss()
        }
        root.addView(actions)
        render()
        return root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val draft = com.swonal.kiosk.model.WorkoutLayout.DEFAULT.withElements(theme, choices)
        outState.putString("draft", WorkoutLayoutCodec.encode(draft))
        outState.putString("section", section)
        outState.putStringArrayList("reveals", ArrayList(revealCards.map { it.wire }))
    }

    private fun render() {
        list.removeAllViews()
        val entries = host.stockElements.entries.filter { it.key != "mainColumn" }
        fun group(entry: StockWorkoutElements.Entry) = entry.ancestors.firstOrNull { it != "mainColumn" } ?: entry.key
        list.addView(makePillButton(if (picking) "Browse all elements" else "Pick on workout screen") {
            picking = !picking
            render()
        })
        if (picking) {
            val preview = host.layoutPicker { key ->
                val entry = entries.firstOrNull { it.key == key } ?: return@layoutPicker
                selected = key
                section = group(entry)
                picking = false
                render()
                val row = list.findViewWithTag<View>(key)
                row?.post { row.requestFocus(); row.requestRectangleOnScreen(android.graphics.Rect(0, 0, row.width, row.height)) }
            }
            list.addView(preview, LinearLayout.LayoutParams(-1, resources.displayMetrics.heightPixels * 2 / 3))
            return
        }
        for ((key, members) in entries.groupBy(::group)) {
            val title = members.first().label
            list.addView(makePillButton(if (section == key) "▾  $title" else "▸  $title") {
                section = if (section == key) null else key
                render()
            }.apply { minHeight = dp(48) })
            if (section != key) continue
            for (entry in members) addEntry(entry)
        }
    }

    private fun addEntry(entry: StockWorkoutElements.Entry) {
        val inherited = entry.ancestors.asReversed().firstNotNullOfOrNull { choices[it]?.percent } ?: 100
        val style = choices[entry.key] ?: ElementAppearance(inherited)
        val path = entry.ancestors + entry.key
        val cards = WorkoutCard.values().filter { c -> path.any { it in c.views } }
        val hiddenCard = cards.any { it !in revealCards && repo.uiStateFlow.value.workoutLayout.isHidden(it) }
        val hidden = hiddenCard || path.any { choices[it]?.minimized == true }
        val row = LinearLayout(requireContext()).apply {
            tag = entry.key
            gravity = android.view.Gravity.CENTER_VERTICAL
            if (selected == entry.key) setBackgroundColor(palette.bgDialog)
        }
        row.addView(TextView(requireContext()).apply {
            text = if (entry.fixed) "${entry.label} · Fixed" else entry.label
            setTextColor(palette.textPrimary)
            textSize = 15f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (!entry.fixed) {
            fun update(next: ElementAppearance) {
                if (!allowed()) { dismissAllowingStateLoss(); return }
                choices = choices.editElement(entry.key, next, entry.ancestors)
                if (!next.minimized) revealCards.addAll(cards.filter { repo.uiStateFlow.value.workoutLayout.isHidden(it) })
                render()
            }
            val size = makePillButton("${style.percent}%") {
                val sizes = ElementAppearance.SIZES
                update(style.copy(percent = sizes[(sizes.indexOf(style.percent) + 1) % sizes.size]))
            }.apply { contentDescription = "Size of ${entry.label}, ${style.percent} percent" }
            row.addView(size, LinearLayout.LayoutParams(-2, dp(48)))
            val verb = if (hidden) "Restore" else "Minimize"
            row.addView(makePillButton(verb) {
                update(style.copy(minimized = !hidden))
            }.apply { contentDescription = "$verb ${entry.label}" }, LinearLayout.LayoutParams(-2, dp(48)))
        }
        list.addView(row)
    }

    companion object {
        internal const val TAG = "stock_workout_layout"
        fun newInstance(profile: String, theme: String) = StockLayoutDialog().apply {
            arguments = bundleOf("profile" to profile, "theme" to theme)
        }
    }
}
