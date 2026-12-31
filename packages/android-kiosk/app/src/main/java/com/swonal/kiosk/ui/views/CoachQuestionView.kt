package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens

/**
 * One question for the coach with its answers as buttons, and a button to skip it. It keeps its room while there is
 * nothing to ask, so nothing on the screen moves. Only shown by a layout that has the `question` widget ([placed]).
 */
class CoachQuestionView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    /** Whether the layout in use has it. */
    var placed = false
        set(value) {
            field = value
            visibility = if (!value) GONE else if (key != null) VISIBLE else INVISIBLE
        }

    private var palette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    /** The question shown; its views are only built again when it changes. */
    private var key: String? = null
    private var font: Typeface = Typeface.DEFAULT_BOLD
    private val title = label(15f)
    private val skip = label(14f).apply {
        text = "Skip"
        gravity = Gravity.CENTER
        contentDescription = "Skip this question"
        isClickable = true
        isFocusable = true
    }
    private val answers = LinearLayout(context)
    private val buttons = ArrayList<TextView>()

    init {
        orientation = VERTICAL
        val head = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        head.addView(skip, LayoutParams(dp(64), dp(48)))
        addView(head, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(answers, LayoutParams(LayoutParams.MATCH_PARENT, dp(52)))
    }

    /** [choices]: each button's text, and what tapping it does. */
    fun show(key: String, question: String, choices: List<Pair<String, () -> Unit>>, onSkip: () -> Unit) {
        if (key == this.key) return
        this.key = key
        title.text = question
        skip.setOnClickListener { onSkip() }
        answers.removeAllViews()
        buttons.clear()
        choices.forEachIndexed { i, (word, onTap) ->
            val button = label(14f).apply {
                text = word
                gravity = Gravity.CENTER
                maxLines = 2
                isFocusable = true
                contentDescription = word.replace("\n", ", ")
                setOnClickListener { onTap() }
            }
            buttons += button
            answers.addView(button, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginStart = if (i > 0) dp(6) else 0 })
        }
        color()
        if (placed) visibility = VISIBLE
    }

    fun clear() {
        if (key == null) return
        key = null
        answers.removeAllViews()
        buttons.clear()
        if (placed) visibility = INVISIBLE
    }

    fun setTypeface(typeface: Typeface) {
        font = typeface
        title.typeface = typeface
        skip.typeface = typeface
        buttons.forEach { it.typeface = typeface }
    }

    fun applyPalette(p: SwonalPalette) {
        palette = p
        color()
    }

    private fun color() {
        title.setTextColor(palette.textPrimary)
        skip.setTextColor(palette.textMuted)
        buttons.forEach { button ->
            button.setTextColor(palette.textPrimary)
            button.background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(palette.bgElevated)
                setStroke(dp(1), palette.borderSubtle)
            }
        }
    }

    private fun label(sp: Float) = TextView(context).apply {
        textSize = sp
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        typeface = font
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
}
