package com.swonal.kiosk.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import com.swonal.kiosk.databinding.ActivityKioskBinding
import kotlin.math.abs
import kotlin.math.roundToInt

/** Keeps the same bound Android views, listeners and state in either arrangement. */
internal class WorkoutTilesOrder(private val binding: ActivityKioskBinding) {
    private val context = binding.root.context
    private val tiles = with(binding) {
        mapOf(
            "toolbar" to listOf(topStatusBar),
            "exercise" to listOf(exerciseHeaderCard),
            "navigation" to listOf(btnPrevExercise, btnNextExercise),
            "demo" to listOf(formDemoSlot),
            "load" to listOf(loadDialFrame),
            "cables" to listOf(leftCableBar, rightCableBar),
            "steppers" to listOf(weightSteppers),
            "records" to listOf(personalRecordsTile),
            "symmetry" to listOf(symmetryTile),
            "velocity" to listOf(velocityTile),
            "reps" to listOf(completedRepsTile),
            "set_actions" to listOf(setActionsTile),
            "up_next" to listOf(upNextCard),
            "mode_hint" to listOf(modeDescriptionTile),
            "modes" to listOf(resistanceModesTile),
            "coach" to listOf(inlineCoachRow),
            "audio" to listOf(musicDock)
        )
    }
    private data class Home(val parent: ViewGroup, val index: Int, val params: ViewGroup.LayoutParams)

    private var homes = emptyMap<View, Home>()
    private val rows = mutableMapOf<String, LinearLayout>()
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = WorkoutTilesScrollView(context).apply { addView(column) }
    private var currentOrder: List<String> = emptyList()
    val isCustom: Boolean get() = homes.isNotEmpty()

    fun apply(order: List<String>, defaultOrder: List<String>, visible: Set<String>) {
        if (order == defaultOrder) {
            if (isCustom) restoreNativeLayout()
            return
        }
        if (!isCustom) enterCustomLayout()
        if (currentOrder != order) {
            // Include newly introduced tiles when opening an older saved order.
            val keys = (order + defaultOrder + tiles.keys).distinct().filter { it in rows }
            for ((index, key) in keys.withIndex()) {
                val row = rows.getValue(key)
                if (column.indexOfChild(row) == index) continue
                column.removeView(row)
                column.addView(row, index)
            }
            currentOrder = order.toList()
        }
        for ((key, row) in rows) row.visibility = if (key in visible) View.VISIBLE else View.GONE
    }

    private fun enterCustomLayout() {
        // Keep warnings in the fixed main column and the restore tabs in their side rail.
        val nativeContainers = with(binding) { listOf(stepperDemoRow, centerLoadStage, telemetryStrip, setControlDeck) }
        val moving = tiles.values.flatten() + nativeContainers
        homes = moving.associateWith { view ->
            val parent = view.parent as ViewGroup
            Home(parent, parent.indexOfChild(view), view.layoutParams)
        }
        for ((view, home) in homes) home.parent.removeView(view)
        for ((key, views) in tiles) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
            }
            for (view in views) row.addView(view, customParams(key, homes.getValue(view).params))
            rows[key] = row
            column.addView(row)
        }
        binding.mainColumn.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        scroll.scrollTo(0, 0)
    }

    private fun customParams(key: String, original: ViewGroup.LayoutParams): LinearLayout.LayoutParams {
        return when (key) {
            "demo" -> LinearLayout.LayoutParams(MATCH_PARENT, binding.stepperDemoRow.layoutParams.height)
            "navigation" -> LinearLayout.LayoutParams(0, original.height, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            "cables" -> LinearLayout.LayoutParams(original.width, dp(220)).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
            }
            "load", "steppers" -> LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            else -> LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
    }

    private fun restoreNativeLayout() {
        binding.mainColumn.removeView(scroll)
        rows.values.forEach { it.removeAllViews() }
        column.removeAllViews()
        for ((parent, children) in homes.entries.groupBy { it.value.parent }) {
            for ((view, home) in children.sortedBy { it.value.index }) {
                parent.addView(view, home.index, home.params)
            }
        }
        homes = emptyMap()
        currentOrder = emptyList()
        rows.clear()
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
}

/** Wait for a clearly vertical gesture before the scroll container takes it from a tile. */
class WorkoutTilesScrollView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ScrollView(context, attrs) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var vertical = false

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                vertical = false
            }
            MotionEvent.ACTION_MOVE -> if (!vertical) {
                val dy = abs(event.y - startY)
                if (dy < 2f * slop || dy < 1.4f * abs(event.x - startX)) return false
                vertical = true
            }
        }
        return super.onInterceptTouchEvent(event)
    }
}
