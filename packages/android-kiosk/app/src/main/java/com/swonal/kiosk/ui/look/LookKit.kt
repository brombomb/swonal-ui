package com.swonal.kiosk.ui.look

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.PathParser
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.ui.PressFeedback
import kotlin.math.roundToInt

/** The new look's colors, from the lifter's palette: their accent, their light or dark theme, their theme pack. */
internal class LookColors(val p: SwonalPalette) {
    val dark = p.isDark
    val text = p.textPrimary
    val muted = p.textMuted
    val soft = ColorUtils.blendARGB(p.textMuted, p.textPrimary, 0.45f)
    val accent = p.accentPrimary
    val accentInk = p.accentInk
    val onAccent = p.accentTextColor
    /** Fills laid over the background: a little lighter than it in the dark theme, a little darker in the light one. */
    fun over(alpha: Float): Int = ColorMath.withAlpha(if (dark) Color.WHITE else 0xFF0B1428.toInt(), alpha)
    val top = ColorUtils.blendARGB(p.bgCanvas, if (dark) 0xFF1B2E5A.toInt() else Color.WHITE, if (dark) 0.5f else 0.4f)
    val bottom = p.bgCanvas
    val menu = if (dark) ColorUtils.blendARGB(p.bgDialog, 0xFF2A3D6B.toInt(), 0.5f) else p.bgDialog
    val amber = if (dark) 0xFFFFCB6B.toInt() else 0xFFE8A62B.toInt()
    val onAmber = 0xFF2A1B00.toInt()
    val left = if (dark) 0xFF39DFF2.toInt() else 0xFF0B7F93.toInt()
    val right = if (dark) 0xFFFF8A5C.toInt() else 0xFFC2501F.toInt()
    val good = if (dark) 0xFF4ADE9C.toInt() else 0xFF12805A.toInt()

    /** The background's color [y] of the way down, for fades that end in it. */
    fun at(y: Float): Int = ColorUtils.blendARGB(top, bottom, (y / FADE_END).coerceIn(0f, 1f))

    fun background(): Drawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(top, at(0.25f), bottom, bottom)
    )

    private companion object {
        const val FADE_END = 0.62f
    }
}

/** Builds views in the design's own units ([s] pixels each), so everything keeps its place on any screen. */
internal class LookKit(val ctx: Context, val s: Float, val c: LookColors) {
    fun u(v: Float): Int = (v * s).roundToInt()

    fun text(size: Float, weight: Int = 400, color: Int = c.text, value: CharSequence = ""): TextView = TextView(ctx).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size * s)
        includeFontPadding = false
        typeface = when {
            weight >= 800 -> SwonalFonts.sansExtraBold(ctx)
            weight >= 700 -> SwonalFonts.sansBold(ctx)
            weight >= 600 -> SwonalFonts.sansSemiBold(ctx)
            else -> SwonalFonts.sansRegular(ctx)
        }
        setTextColor(color)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        text = value
    }

    fun box(fill: Int, radius: Float, stroke: Int = 0, strokeW: Float = 0f): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radius * s
        if (strokeW > 0f) setStroke((strokeW * s).roundToInt().coerceAtLeast(1), stroke)
    }

    fun row(gap: Float = 0f): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (gap > 0f) gapped(this, u(gap), 0)
    }

    fun column(gap: Float = 0f): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        if (gap > 0f) gapped(this, 0, u(gap))
    }

    private fun gapped(l: LinearLayout, w: Int, h: Int) {
        l.showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        l.dividerDrawable = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setSize(w, h)
        }
    }

    /** A rounded button with one line of text. */
    fun pill(value: String, size: Float = 13.5f, padX: Float = 16f, h: Float = 36f, lit: Boolean = false, onTap: () -> Unit): TextView =
        text(size, if (lit) 700 else 600, if (lit) c.onAccent else c.text, value).apply {
            gravity = Gravity.CENTER
            background = box(if (lit) c.accent else c.over(0.08f), h / 2f)
            setPadding(u(padX), 0, u(padX), 0)
            minimumHeight = u(h)
            tap(this, onTap)
        }

    fun roundIcon(icon: String, size: Float, label: String, onTap: () -> Unit): LookIcon = LookIcon(ctx, icon, c.text).apply {
        background = box(c.over(0.09f), size / 2f)
        val pad = u(size * 0.27f)
        setPadding(pad, pad, pad, pad)
        contentDescription = label
        tap(this, onTap)
    }

    fun <V : View> tap(v: V, onTap: () -> Unit): V {
        v.isClickable = true
        v.isFocusable = true
        PressFeedback.attachSingle(v)
        v.setOnClickListener { onTap() }
        return v
    }

    fun avatar(name: String, color: Int, size: Float): TextView =
        text(size * 0.42f, 800, ColorMath.getContrastTextColor(color), name.trim().take(1).uppercase()).apply {
            gravity = Gravity.CENTER
            background = box(color, size / 2f)
        }

    fun lp(w: Float, h: Float, weight: Float = 0f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(size(w), size(h), weight)

    private fun size(v: Float): Int = if (v < 0f) v.toInt() else u(v)

    /** Puts [v] at ([x], [y]) in the design's 440 x 796 frame. A negative size is WRAP or MATCH, as in Android. */
    fun <V : View> place(parent: FrameLayout, v: V, x: Float, y: Float, w: Float, h: Float): V {
        parent.addView(v, FrameLayout.LayoutParams(size(w), size(h)).apply {
            leftMargin = u(x)
            topMargin = u(y)
        })
        return v
    }

    companion object {
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT.toFloat()
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT.toFloat()
        const val W = 440f
        const val H = 796f
    }
}

/** A small line icon: path data on an 18 x 18 grid. A leading "#" fills it instead. */
internal class LookIcon(ctx: Context, icon: String, private var color: Int) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var path = Path()
    private var icon = ""

    init {
        set(icon)
    }

    fun set(next: String, nextColor: Int = color) {
        if (next == icon && nextColor == color) return
        icon = next
        color = nextColor
        path = PathParser.createPathFromPathData(next.removePrefix("#")) ?: Path()
        paint.style = if (next.startsWith("#")) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        val k = minOf(w, h) / 18f
        if (k <= 0f) return
        paint.color = color
        canvas.save()
        canvas.translate(paddingLeft + (w - 18f * k) / 2f, paddingTop + (h - 18f * k) / 2f)
        canvas.scale(k, k)
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    companion object {
        const val BACK = "M11 3L5 9l6 6"
        const val NEXT = "M7 3l6 6-6 6"
        const val DOWN = "M4 7l5 5 5-5"
        const val DATA = "M2 16h14M3.500 12l4-5 3 3 5-7"
        const val SLIDERS = "M2 5h7M13 5h3M2 13h3M9 13h7M11 3a2 2 0 1 0 0.010 0M7 11a2 2 0 1 0 0.010 0"
        const val CALENDAR = "M4 3.500h10a2 2 0 0 1 2 2V14a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5.500a2 2 0 0 1 2-2ZM2 7.500h14M6 1.500v3M12 1.500v3"
        const val CUP = "M5 2h8v5a4 4 0 0 1-8 0ZM5 3.500H2.500c0 3 1 4 3 4.200M13 3.500h2.500c0 3-1 4-3 4.200M9 11v3M6 16h6"
        const val PEOPLE = "M6.500 3.300a2.700 2.700 0 1 0 0.010 0M1.500 15a5 5 0 0 1 10 0M12 3.500a2.700 2.700 0 0 1 0 5M13.500 11a5 5 0 0 1 3 4"
        const val PHONE = "M6.500 1.500h5a1.500 1.500 0 0 1 1.500 1.500v12a1.500 1.500 0 0 1-1.500 1.500h-5A1.500 1.500 0 0 1 5 15V3a1.500 1.500 0 0 1 1.500-1.500ZM8 14h2"
        const val MOON = "M15 11A6.500 6.500 0 1 1 7 3a5.200 5.200 0 0 0 8 8Z"
        const val ADD_PERSON = "M7 3.300a2.700 2.700 0 1 0 0.010 0M2 15a5 5 0 0 1 10 0M14 5v5M11.500 7.500h5"
        const val HEART = "#M9 15L3 9A3.600 3.600 0 0 1 9 4.500 3.600 3.600 0 0 1 15 9Z"
        const val PAUSE = "M6 4v10M12 4v10"
        const val PLAY = "#M6 4l8 5-8 5Z"
        const val SKIP = "#M4 4l7 5-7 5ZM14 4v10"
        const val VOLUME = "#M2 7h3l4-4v12l-4-4H2ZM12 6.500a4 4 0 0 1 0 5"
        const val MUTE = "#M2 7h3l4-4v12l-4-4H2ZM12 7l4 4M16 7l-4 4"
        const val MIC = "M9 2a2.500 2.500 0 0 1 2.500 2.500v4a2.500 2.500 0 0 1-5 0v-4A2.500 2.500 0 0 1 9 2ZM4 8.500a5 5 0 0 0 10 0M9 13.500V16"
        const val CALL = "M3 4h12v8H9l-3.500 3v-3H3Z"
        const val CLOSE = "M4 4l10 10M14 4L4 14"
    }
}
