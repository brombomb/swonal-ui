package com.swonal.kiosk.ui.dialogs

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.util.TypedValue
import android.widget.TextView
import com.swonal.kiosk.R
import com.swonal.kiosk.model.ColorMath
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

/** The catalog uses one recycled tile per program, including in the single-column view. */
internal class CatalogTile(context: Context, private val colors: SwonalPalette, wide: Boolean) : FrameLayout(context) {
    private val scale = resources.displayMetrics.widthPixels / 941f
    private val widthUnits = if (wide) 885 else 433
    private val middle = widthUnits / 2
    private fun px(n: Int) = (n * scale).toInt()
    private fun place(view: View, x: Int, y: Int, w: Int, h: Int) {
        addView(view, LayoutParams(px(w), px(h)).apply { leftMargin = px(x); topMargin = px(y) })
    }
    private fun label(x: Int, y: Int, w: Int, h: Int, size: Int, muted: Boolean = false) =
        androidx.appcompat.widget.AppCompatTextView(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            typeface = SwonalFonts.interExtraBold(context)
            setTextColor(if (muted) colors.textMuted else colors.textPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale)
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, px(size*7/10).coerceAtLeast(1), px(size), 1, TypedValue.COMPLEX_UNIT_PX)
            place(this,x,y,w,h)
        }
    private fun rule(x: Int,y: Int,w: Int,h: Int) {
        place(View(context).apply { setBackgroundColor(ColorMath.withAlpha(colors.textMuted,0.55f)) },x,y,w,h)
    }
    private val topic = label(24,10,widthUnits-100,45,20,true)
    private val name = label(24,56,widthUnits-48,96,39)
    private val weeks = label(27,171,middle-34,36,28)
    private val days = label(27,208,middle-34,29,23,true)
    private val workouts = label(middle+22,177,middle-34,57,25)
    private val duration = label(23,252,middle-38,42,21)
    private val level = label(middle+16,252,middle-55,42,21)
    private val heart = label(widthUnits-72,0,70,68,42)
    init {
        layoutParams = android.widget.AbsListView.LayoutParams(-1,px(313))
        background = colors.elevatedPillDrawable(scale,16f)
        name.maxLines = 2
        name.typeface = SwonalFonts.interBlack(context)
        days.typeface = SwonalFonts.sansRegular(context)
        level.typeface = SwonalFonts.sansBold(context)
        heart.gravity = Gravity.CENTER
        heart.isFocusable = true
        topic.compoundDrawablePadding = px(14)
        duration.compoundDrawablePadding = px(10)
        duration.setCompoundDrawablesWithIntrinsicBounds(CatalogIcon("clock",colors.textPrimary,px(25)),null,null,null)
        level.compoundDrawablePadding = px(10)
        level.setCompoundDrawablesWithIntrinsicBounds(CatalogIcon("level",colors.textPrimary,px(24)),null,null,null)
        label(widthUnits-37,248,32,48,38).text = "›"
        rule(20,164,widthUnits-40,1)
        rule(20,242,widthUnits-40,1)
        rule(middle,176,1,54)
        rule(middle-3,255,1,36)
    }

    fun bind(plan: LibraryProgram, favorite: Boolean, open: () -> Unit, toggle: () -> Unit) {
        topic.text = (plan.goals?.substringBefore(',')?.takeIf { it.isNotBlank() } ?: plan.trainingType ?: "Training").uppercase()
        topic.setCompoundDrawablesWithIntrinsicBounds(catalogGoalIcon(context,topic.text.toString(),colors.textPrimary,px(30)),null,null,null)
        name.text = plan.name
        weeks.text = if (plan.weeks == 1) "1 week" else "${plan.weeks} weeks"
        days.text = "${plan.workoutsPerWeek} days/wk"
        workouts.text = if (plan.workouts == 1) "1 workout" else "${plan.workouts} workouts"
        duration.text = plan.maxSeconds?.takeIf { it>0 }?.let { "Up to ${(it+59)/60} min" } ?: "Time varies"
        level.text = plan.level.ifBlank { "All levels" }
        heart.text = if (favorite) "♥" else "♡"
        heart.setTextColor(if (favorite) colors.accentInk else colors.textPrimary)
        heart.contentDescription = if (favorite) "Remove ${plan.name} from favorites" else "Favorite ${plan.name}"
        heart.setOnClickListener { toggle() }
        setOnClickListener { open() }
    }
}

internal fun catalogGoalIcon(context: Context, goal: String, color: Int, size: Int) = when (goal.uppercase()) {
    "GET LEAN", "STRENGTH" -> CatalogIcon(goal.uppercase(),color,size)
    else -> context.getDrawable(R.drawable.ic_program_dumbbell)?.mutate()?.apply { setTint(color) }
}

internal class CatalogIcon(private val kind: String, color: Int, private val size: Int) : android.graphics.drawable.Drawable() {
    private val ink = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        strokeWidth = size * .1f
        style = android.graphics.Paint.Style.STROKE
        strokeCap = android.graphics.Paint.Cap.ROUND
    }
    override fun draw(canvas: android.graphics.Canvas) {
        canvas.save()
        canvas.scale(size/30f,size/30f)
        ink.strokeWidth = 2.4f
        when (kind) {
            "clock" -> {
                canvas.drawCircle(15f,15f,13f,ink)
                canvas.drawLine(15f,7f,15f,15f,ink)
                canvas.drawLine(15f,15f,21f,19f,ink)
            }
            "level" -> {
                ink.strokeWidth = 5f
                ink.strokeCap = android.graphics.Paint.Cap.BUTT
                for (i in 0..2) canvas.drawLine(5f+10*i,28f,5f+10*i,19f-8*i,ink)
            }
            "GET LEAN" -> {
                for (side in 0..1) {
                    canvas.drawPath(android.graphics.Path().apply {
                        moveTo(5f,2f); quadTo(10f,9f,5f,17f); quadTo(2f,22f,4f,28f)
                        moveTo(5f,17f); lineTo(15f,21f); lineTo(15f,26f)
                    },ink)
                    canvas.scale(-1f,1f,15f,15f)
                }
                canvas.drawPoint(15f,12f,ink)
            }
            "STRENGTH" -> {
                canvas.drawLine(3f,15f,27f,15f,ink)
                for (x in listOf(2f,6f,24f,28f)) canvas.drawLine(x,6f,x,24f,ink)
            }
            else -> {
                canvas.drawCircle(12f,12f,10f,ink)
                canvas.drawLine(19f,19f,28f,28f,ink)
            }
        }
        canvas.restore()
    }
    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size
    override fun setAlpha(alpha: Int) { ink.alpha = alpha }
    override fun setColorFilter(filter: android.graphics.ColorFilter?) { ink.colorFilter = filter }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
