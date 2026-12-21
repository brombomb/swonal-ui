package com.swonal.kiosk.ui.dialogs

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.swonal.kiosk.R
import com.swonal.kiosk.db.LibraryProgram
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette

internal fun programsByGoal(plans: List<LibraryProgram>): Map<String, List<LibraryProgram>> {
    val grouped = linkedMapOf<String, MutableList<LibraryProgram>>()
    for (plan in plans) {
        val goals = plan.goals.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        for (goal in goals.ifEmpty { listOf("Other programs") }) {
            grouped.getOrPut(goal) { mutableListOf() }.add(plan)
        }
    }
    val order = listOf("Build Muscle", "Improve Fitness", "Get Lean")
    return (order + grouped.keys.sorted()).distinct().filter { it in grouped }.associateWith { grouped.getValue(it) }
}

/** Horizontal lists recycle cards independently. Keep offsets only for this library visit. */
internal class GoalPositions {
    var top = 0
    val offsets = mutableMapOf<String, Pair<Int, Int>>()
}

internal class ProgramGoalRows(
    context: Context,
    private val colors: SwonalPalette,
    private val positions: GoalPositions,
    private val onOpen: (LibraryProgram) -> Unit,
    private val onViewAll: (String) -> Unit
) : ScrollView(context) {
    private val scale = resources.displayMetrics.density
    private fun dp(value: Int) = (scale * value).toInt()
    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val layouts = mutableMapOf<String, LinearLayoutManager>()

    init {
        addView(body, -1, -2)
        isVerticalScrollBarEnabled = false
    }

    private fun remember() {
        positions.top = scrollY
        for ((goal, manager) in layouts) {
            val first = manager.findFirstVisibleItemPosition()
            if (first >= 0) positions.offsets[goal] = first to (manager.findViewByPosition(first)?.left ?: 0)
        }
    }

    private fun label(size: Float, font: Typeface, color: Int) = TextView(context).apply {
        textSize = size
        typeface = font
        setTextColor(color)
        includeFontPadding = false
    }

    fun show(groups: Map<String, List<LibraryProgram>>, restore: Boolean) {
        body.removeAllViews()
        layouts.clear()
        if (!restore) {
            positions.offsets.clear()
            positions.top = 0
        }
        for ((goal, plans) in groups) {
            if (body.childCount > 0) {
                body.addView(View(context).apply { setBackgroundColor(colors.borderTopHighlight) },
                    LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(36); bottomMargin = dp(22); marginEnd = dp(22) })
            }
            val header = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, dp(18), 0)
            }
            header.addView(label(34f, SwonalFonts.interBlack(context), colors.textPrimary).apply {
                text = goal
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            header.addView(label(24f, SwonalFonts.interExtraBold(context), colors.accentInk).apply {
                text = "View all"
                contentDescription = "View all ${plans.size} $goal programs"
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, 0, 0)
                setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    context.getDrawable(R.drawable.ic_chevron_right)?.mutate()?.apply { setTint(colors.accentInk) }, null)
                isFocusable = true
                setOnClickListener { remember(); onViewAll(goal) }
            }, LinearLayout.LayoutParams(-2, dp(58)))
            body.addView(header, -1, -2)
            val manager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            layouts[goal] = manager
            val rail = RecyclerView(context).apply {
                layoutManager = manager
                itemAnimator = null
                adapter = object : RecyclerView.Adapter<Card>() {
                    override fun getItemCount() = plans.size
                    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Card()
                    override fun onBindViewHolder(holder: Card, position: Int) = holder.bind(plans[position])
                }
            }
            positions.offsets[goal]?.let { manager.scrollToPositionWithOffset(it.first, it.second) }
            body.addView(rail, LinearLayout.LayoutParams(-1, dp(166)).apply { topMargin = dp(14) })
        }
        post { if (isAttachedToWindow) scrollTo(0, positions.top) }
    }

    private inner class Card : RecyclerView.ViewHolder(LinearLayout(context)) {
        private val title = label(25f, SwonalFonts.interExtraBold(context), colors.textPrimary)
        private val schedule = label(17f, SwonalFonts.interRegular(context), colors.textMuted)
        private val details = label(17f, SwonalFonts.interRegular(context), colors.textMuted)

        init {
            (itemView as LinearLayout).apply {
                layoutParams = RecyclerView.LayoutParams(dp(266), -1).apply { marginEnd = dp(14) }
                orientation = LinearLayout.VERTICAL
                background = colors.elevatedPillDrawable(scale, 14f)
                setPadding(dp(20), dp(16), dp(14), dp(15))
                val heading = LinearLayout(context)
                title.maxLines = 3
                title.ellipsize = TextUtils.TruncateAt.END
                heading.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
                heading.addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_chevron_right)
                    setColorFilter(colors.textPrimary)
                }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(6); topMargin = dp(6) })
                addView(heading, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(schedule)
                addView(details, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
                isFocusable = true
            }
        }

        fun bind(plan: LibraryProgram) {
            title.text = plan.name
            val weeks = if (plan.weeks == 1) "1 week" else "${plan.weeks} weeks"
            schedule.text = "$weeks   ·   ${plan.workoutsPerWeek}/wk"
            val time = plan.maxSeconds?.takeIf { it > 0 }?.let { "Up to ${(it + 59) / 60} min" }
            details.text = listOfNotNull(plan.level, time).joinToString("  ·  ")
            itemView.setOnClickListener { remember(); onOpen(plan) }
        }
    }
}
