package com.swonal.kiosk.ui

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.R
import com.swonal.kiosk.db.DAY_MS
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.state
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

// Constructed programmatically with a snapshot of the enrolled program.
@Suppress("ViewConstructor")
internal class ProgramWeekView(
    context: Context,
    private val p: SwonalPalette,
    private val plan: TrainingProgram,
    dates: List<Long>,
    private val today: Long,
    private val templates: Map<String, WorkoutTemplate>,
    private val muscles: Map<String, String?>,
    initialDay: Long? = null,
    private val minutes: Int? = null,
    private val openProgram: (() -> Unit)? = null,
    private val startWorkout: (() -> Unit)? = null,
    private val onSelection: (Long) -> Unit = {},
    private val viewWorkout: (Long) -> Unit
) : LinearLayout(context) {
    private val scale = resources.displayMetrics.density
    private fun dp(n: Int) = (n * scale).toInt()
    private val calendar = ProgramWeek(plan, dates, today)
    private val ids = plan.weeks.flatten()
    private val format = SimpleDateFormat("EEE, MMM d", Locale.getDefault()).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private val weekdayDateFormat = SimpleDateFormat("EEE d", Locale.getDefault()).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private val title = label(plan.name, 26, p.textPrimary)
    private val counter = label("", 18, p.textMuted)
    private var selected = initialDay ?: calendar.initial
    private val page get() = calendar.page(selected)
    private val large = openProgram != null

    private fun label(value: String, size: Int, color: Int) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        typeface = SwonalFonts.sansExtraBold(context)
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    private fun icon(resource: Int, color: Int) = ImageView(context).apply {
        setImageResource(resource)
        setColorFilter(color)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
    }

    private fun row(height: Int, gap: Int = 0) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        this@ProgramWeekView.addView(this, LayoutParams(-1, dp(height)).apply { topMargin = dp(gap) })
    }

    init {
        orientation = VERTICAL
        val header = row(40)
        header.addView(title, LayoutParams(0, -1, 1f).apply { marginEnd = dp(8) })
        header.addView(counter, LayoutParams(-2, -1))
        openProgram?.let { open ->
            title.contentDescription = "${plan.name}, View program"
            title.setOnClickListener { open() }
        }
        counter.setOnClickListener {
            val first = calendar.start
            show(today.coerceIn(first, first + calendar.count * 7 - 1))
        }
        show(selected)
    }

    fun rename(value: String) { title.text = value }

    private fun move(index: Int) {
        if (index in 0 until calendar.count) show(calendar.select(index))
    }

    private var down = 0f
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) down = event.x
        return event.actionMasked == MotionEvent.ACTION_MOVE && abs(event.x - down) > dp(16)
    }

    // Swipes only. Each tap target is a child with a click listener.
    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP && abs(event.x - down) > dp(42))
            move(page + if (event.x < down) 1 else -1)
        return true
    }

    private fun show(date: Long) {
        selected = date
        onSelection(date)
        removeViews(1, childCount - 1)
        counter.text = context.getString(R.string.program_week_counter, page + 1, calendar.count)
        counter.contentDescription = "${counter.text}, go to today"
        addNavigation()
        addDays()
    }

    private fun addNavigation() {
        val nav = row(48, 4)
        fun arrow(direction: Int) {
            val left = direction < 0
            nav.addView(icon(if (left) R.drawable.ic_chevron_left else R.drawable.ic_chevron_right, p.textPrimary).apply {
                background = p.elevatedPillDrawable(scale)
                contentDescription = if (left) "Previous week" else "Next week"
                setOnClickListener { move(page + direction) }
                isEnabled = page + direction in 0 until calendar.count
                alpha = if (isEnabled) 1f else 0.35f
            }, LayoutParams(dp(54), -1))
        }
        arrow(-1)
        val tabs = calendar.tabs(page)
        for (index in tabs) {
            val active = index == page
            nav.addView(label("Week ${index + 1}", if (large) 20 else 17, if (active) p.accentTextColor else p.textPrimary).apply {
                gravity = Gravity.CENTER
                background = if (active) p.accentPillDrawable(scale) else p.elevatedPillDrawable(scale)
                isSelected = active
                setOnClickListener { move(index) }
            }, LayoutParams(0, -1, 1f).apply {
                marginStart = dp(8)
                if (index == tabs.last) marginEnd = dp(8)
            })
        }
        arrow(1)
    }

    private fun addDays() {
        val days = row(if (large) 114 else 118, 8)
        for ((i, day) in calendar.days(page).withIndex()) {
            val slots = calendar.slots[day].orEmpty()
            val extras = calendar.extras[day].orEmpty()
            val slot = slots.firstOrNull { it == plan.completed } ?: slots.firstOrNull()
            val routine = if (slot != null) templates[ids[slot]] else templates[plan.state.extraTemplates[extras.firstOrNull()]]
            val rest = slot == null && extras.isEmpty()
            val done = slot?.let { plan.history.getOrNull(it) }
            val name = when {
                rest -> "Rest"
                routine == null -> "Unavailable"
                routine.description == plan.name && routine.name.contains(" · SL") ->
                    routine.blocks.flatMap { it.items }.mapNotNull { muscles[it.exerciseId]?.substringBefore(" /") }
                        .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
                        .take(2).joinToString(" & ") { it.key }.ifBlank { routine.name }
                else -> routine.name
            }
            val active = day == selected
            val isToday = calendar.isToday(day)
            val color = when {
                active -> p.accentTextColor
                rest -> p.textMuted
                else -> p.textPrimary
            }
            val headerColor = when {
                active -> p.accentTextColor
                isToday -> p.accentPrimary
                else -> color
            }
            val status = when {
                rest -> null
                slot == null -> "Extra"
                done?.skipped == true -> "Skipped"
                done != null -> "✓ Done"
                slot == plan.completed -> "Up next"
                else -> "Planned"
            }
            val stamp = format.format(Date(day * DAY_MS))
            val tileHeader = weekdayDateFormat.format(Date(day * DAY_MS))
            val card = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                isSelected = active
                background = when {
                    active -> p.accentPillDrawable(scale)
                    isToday -> p.elevatedPillDrawable(scale, 12f, p.accentPrimary)
                    done?.skipped == false -> p.elevatedPillDrawable(scale, 12f, p.successText)
                    else -> p.elevatedPillDrawable(scale)
                }
                contentDescription = listOfNotNull(
                    if (isToday) "Today" else null,
                    stamp,
                    name,
                    status
                ).joinToString(", ")
                addView(label(tileHeader, if (large) 19 else 16, headerColor).apply { gravity = Gravity.CENTER })
                if (isToday) {
                    addView(label("TODAY", if (large) 11 else 10, headerColor).apply {
                        gravity = Gravity.CENTER
                    }, LayoutParams(-2, -2).apply { topMargin = dp(2) })
                }
                val symbol = if (rest) label("—", 24, color).apply { gravity = Gravity.CENTER } else
                    icon(R.drawable.ic_program_dumbbell, if (active) color else p.accentPrimary)
                addView(symbol, LayoutParams(dp(32), dp(24)).apply {
                    topMargin = dp(if (isToday) 4 else 6)
                    bottomMargin = dp(if (isToday) 4 else 6)
                })
                val short = programDayLabel(name)
                val size = if (short.length > 8) 13 else 16
                addView(label(short, if (large) size + 3 else size, color).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(4), 0, dp(4), 0)
                })
                setOnClickListener { show(day) }
            }
            days.addView(card, LayoutParams(0, -1, 1f).apply { if (i > 0) marginStart = dp(7) })
            if (active) addSummary(day, stamp, name, status, routine, slot == plan.completed, slots.size + extras.size)
        }
    }

    private fun addSummary(
        day: Long, stamp: String, name: String, status: String?,
        routine: WorkoutTemplate?, next: Boolean, count: Int
    ) {
        val rest = count == 0
        val whenDue = when {
            day == today && plan.state.remind && next -> "Due today · $stamp"
            day == today -> "Today · $stamp"
            day == today + 1 -> "Tomorrow · $stamp"
            else -> stamp
        }
        val detail = row(72, 8)
        detail.setPadding(dp(16), 0, dp(12), 0)
        detail.background = p.elevatedPillDrawable(scale, 12f, p.borderTopHighlight)
        val text = LinearLayout(context).apply { orientation = VERTICAL }
        detail.addView(text, LayoutParams(0, -2, 1f))
        val info = listOfNotNull("Week ${page + 1}", whenDue, status)
        text.addView(label(info.joinToString(" · "), 14, p.textMuted))
        text.addView(label(if (count > 1) "$name +${count - 1}" else name, if (large) 24 else 21, p.textPrimary))
        if (large && routine != null) {
            val items = routine.blocks.flatMap { it.items }
            val duration = minutes?.takeIf { next }?.let { " · $it min" }.orEmpty()
            text.addView(label("${items.distinctBy { it.exerciseId }.size} exercises · ${items.sumOf { it.sets }} sets$duration", 13, p.textMuted))
        }
        if (!rest || openProgram != null) {
            detail.addView(label(if (rest) "View program" else "View workout", if (large) 18 else 16, p.textPrimary))
            detail.addView(icon(R.drawable.ic_chevron_right, p.textPrimary))
            detail.setOnClickListener { if (rest) openProgram?.invoke() else viewWorkout(day) }
        }
        if (startWorkout != null && next && routine != null) {
            detail.addView(label("Start workout", 16, p.accentTextColor).apply {
                gravity = Gravity.CENTER
                background = p.accentPillDrawable(scale)
                setOnClickListener { startWorkout.invoke() }
            }, LayoutParams(dp(144), dp(48)).apply { marginStart = dp(8) })
        }
    }
}
