package com.swonal.kiosk.ui.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.R
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import kotlin.math.roundToInt

/**
 * Non-blocking Pelotonal-style PR celebration banner pinned to the top/upper stage of the kiosk
 * screen so it never obstructs the weight dial or WEIGHT OFF control.
 *
 * Respects [SwonalPalette] in both light and dark themes, queues overlapping PRs FIFO with ID
 * deduplication via [PrNotificationQueue], animates smoothly in and out with an auto-dismiss
 * progress bar, and supports instant tap-to-dismiss.
 */
class PrNotificationBannerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    /** Optional callback invoked on tap-to-dismiss (e.g. to notify [IdleActivityTracker]). */
    var onUserInteraction: (() -> Unit)? = null

    private val queue = PrNotificationQueue()
    private var palette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    private var progressAnimator: ValueAnimator? = null
    private var dismissing = false
    private var suppressed = false

    private val cardContainer: LinearLayout
    private val topAccentBar: View
    private val trophyBadge: FrameLayout
    private val trophyIcon: ImageView
    private val badgesRow: LinearLayout
    private val primaryBadgeView: TextView
    private val secondaryBadgesView: TextView
    private val lifterNameView: TextView
    private val exerciseNameView: TextView
    private val previousBestView: TextView
    private val valueTextView: TextView
    private val deltaPillView: TextView
    private val progressTrack: FrameLayout
    private val progressFill: View

    private val autoDismissRunnable = Runnable { dismissCurrent() }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()
    private fun dpf(value: Float): Float = value * resources.displayMetrics.density

    init {
        visibility = View.GONE
        clipChildren = false
        clipToPadding = false

        cardContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(76f)
            elevation = dpf(14f)
            setOnClickListener {
                onUserInteraction?.invoke()
                dismissCurrent()
            }
        }

        topAccentBar = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(4f))
        }
        cardContainer.addView(topAccentBar)

        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18f), dp(14f), dp(18f), dp(14f))
        }

        trophyBadge = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(50f), dp(50f)).apply {
                marginEnd = dp(14f)
            }
        }
        trophyIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_trophy)
            layoutParams = LayoutParams(dp(26f), dp(26f), Gravity.CENTER)
        }
        trophyBadge.addView(trophyIcon)
        contentRow.addView(trophyBadge)

        val centerCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(14f)
            }
        }

        badgesRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        primaryBadgeView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            isSingleLine = true
            includeFontPadding = false
        }
        badgesRow.addView(primaryBadgeView)

        secondaryBadgesView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(dp(7f), dp(2.5f), dp(7f), dp(2.5f))
            isSingleLine = true
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6f)
            }
            visibility = View.GONE
        }
        badgesRow.addView(secondaryBadgesView)

        lifterNameView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6f)
            }
            visibility = View.GONE
        }
        badgesRow.addView(lifterNameView)
        centerCol.addView(badgesRow)

        exerciseNameView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
            }
        }
        centerCol.addView(exerciseNameView)

        previousBestView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2f)
            }
            visibility = View.GONE
        }
        centerCol.addView(previousBestView)
        contentRow.addView(centerCol)

        val rightCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        }

        valueTextView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            isSingleLine = true
            includeFontPadding = false
        }
        rightCol.addView(valueTextView)

        deltaPillView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10f), dp(3.5f), dp(10f), dp(3.5f))
            isSingleLine = true
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(5f)
            }
        }
        rightCol.addView(deltaPillView)
        contentRow.addView(rightCol)

        cardContainer.addView(contentRow)

        progressTrack = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(3f))
        }
        progressFill = View(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            pivotX = 0f
        }
        progressTrack.addView(progressFill)
        cardContainer.addView(progressTrack)

        addView(
            cardContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        )

        applyTypography()
        applyTheme(palette)
    }

    fun applyTypography() {
        primaryBadgeView.typeface = SwonalFonts.sansBlack(context)
        secondaryBadgesView.typeface = SwonalFonts.sansExtraBold(context)
        lifterNameView.typeface = SwonalFonts.sansBold(context)
        exerciseNameView.typeface = SwonalFonts.sansBlack(context)
        previousBestView.typeface = SwonalFonts.sansSemiBold(context)
        valueTextView.typeface = SwonalFonts.monoExtraBold(context)
        deltaPillView.typeface = SwonalFonts.monoBold(context)
    }

    fun applyTheme(newPalette: SwonalPalette) {
        palette = newPalette
        val active = queue.active
        if (active != null) {
            bindColors(active)
        } else {
            bindColorsForAccent(palette.accentPrimary, palette.accentTextColor)
        }
    }

    /**
     * Suppresses or restores banner display without losing queued celebrations (e.g. while a motor
     * safety warning in `warningStack` is visible so `Recover Motor` / `Acknowledge` is never covered).
     * Zero-allocation no-op when state has not changed (safe to call on the 30 Hz telemetry path).
     */
    fun setSuppressed(shouldSuppress: Boolean) {
        if (suppressed == shouldSuppress) return
        suppressed = shouldSuppress
        if (shouldSuppress) {
            val wasDismissing = dismissing
            dismissing = false
            cancelTimersAndAnimations()
            if (wasDismissing) {
                queue.dismissCurrent()
            }
            visibility = View.GONE
        } else {
            val active = queue.active
            if (active != null && visibility != View.VISIBLE) {
                showItem(active)
            }
        }
    }

    /** Enqueues a PR notification; displays immediately if idle and unsuppressed, or queues FIFO. */
    fun enqueue(item: PrNotificationItem) {
        val becameActive = queue.enqueue(item)
        if (becameActive && !suppressed) {
            showItem(item)
        }
    }

    /** Immediately clears the active and all queued PR notifications (e.g. on auth lock). */
    fun clearAll() {
        queue.clearAll()
        cancelTimersAndAnimations()
        dismissing = false
        visibility = View.GONE
    }

    private fun showItem(item: PrNotificationItem) {
        cancelTimersAndAnimations()
        dismissing = false

        primaryBadgeView.text = item.badgeText
        if (item.secondaryBadges.isNotEmpty()) {
            secondaryBadgesView.text = item.secondaryBadges.joinToString(" \u00B7 ") { "+$it" }
            secondaryBadgesView.visibility = View.VISIBLE
        } else {
            secondaryBadgesView.visibility = View.GONE
        }

        if (!item.lifterName.isNullOrBlank()) {
            lifterNameView.text = "\u00B7 ${item.lifterName.uppercase(java.util.Locale.US)}"
            lifterNameView.visibility = View.VISIBLE
        } else {
            lifterNameView.visibility = View.GONE
        }

        exerciseNameView.text = item.exerciseName
        if (!item.previousBestText.isNullOrBlank()) {
            previousBestView.text = item.previousBestText
            previousBestView.visibility = View.VISIBLE
        } else {
            previousBestView.visibility = View.GONE
        }

        valueTextView.text = item.valueText
        deltaPillView.text = item.deltaText

        cardContainer.contentDescription = buildString {
            append(item.badgeText)
            append(": ")
            append(item.exerciseName)
            append(", ")
            append(item.valueText)
            append(", ")
            append(item.deltaText)
            append(". Tap to dismiss.")
        }

        bindColors(item)

        visibility = View.VISIBLE
        cardContainer.alpha = 0f
        cardContainer.translationY = -dpf(28f)
        cardContainer.scaleX = 0.96f
        cardContainer.scaleY = 0.96f
        cardContainer.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        progressFill.scaleX = 1f
        progressAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = item.durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                progressFill.scaleX = anim.animatedValue as Float
            }
            start()
        }

        postDelayed(autoDismissRunnable, item.durationMs)
    }

    private fun dismissCurrent() {
        if (dismissing) return
        dismissing = true
        cancelTimersAndAnimations()

        cardContainer.animate()
            .alpha(0f)
            .translationY(-dpf(20f))
            .scaleX(0.97f)
            .scaleY(0.97f)
            .setDuration(180L)
            .withEndAction {
                if (!dismissing) return@withEndAction
                dismissing = false
                val next = queue.dismissCurrent()
                if (next != null && !suppressed) {
                    showItem(next)
                } else {
                    visibility = View.GONE
                }
            }
            .start()
    }

    private fun bindColors(item: PrNotificationItem) {
        val accent = item.accentHex?.let { ColorMath.parseHexColor(it, palette.accentPrimary) }
            ?: palette.accentPrimary
        val onAccent = ColorMath.getContrastTextColor(accent)
        bindColorsForAccent(accent, onAccent)
    }

    private fun bindColorsForAccent(accent: Int, onAccent: Int) {
        val d = resources.displayMetrics.density
        cardContainer.background = palette.surfaceCardDrawable(
            dp = d,
            radiusDp = 18f,
            strokeColor = accent,
            strokeWidthDp = 1.6f
        )
        topAccentBar.setBackgroundColor(accent)

        trophyBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = palette.cornerRadiusPx(12f, d)
            setColor(accent)
        }
        trophyIcon.setColorFilter(onAccent, PorterDuff.Mode.SRC_IN)

        primaryBadgeView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = palette.cornerRadiusPx(6f, d)
            setColor(accent)
        }
        primaryBadgeView.setTextColor(onAccent)

        secondaryBadgesView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = palette.cornerRadiusPx(6f, d)
            setColor(Color.TRANSPARENT)
            setStroke(dp(1f).coerceAtLeast(1), palette.borderSubtle)
        }
        secondaryBadgesView.setTextColor(palette.accentInk)

        lifterNameView.setTextColor(palette.textMuted)
        exerciseNameView.setTextColor(palette.textPrimary)
        previousBestView.setTextColor(palette.textMuted)
        valueTextView.setTextColor(palette.accentInk)

        deltaPillView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = palette.cornerRadiusPx(99f, d)
            setColor(accent)
        }
        deltaPillView.setTextColor(onAccent)

        progressTrack.setBackgroundColor(palette.borderSubtle)
        progressFill.setBackgroundColor(accent)
    }

    private fun cancelTimersAndAnimations() {
        removeCallbacks(autoDismissRunnable)
        progressAnimator?.cancel()
        progressAnimator = null
        cardContainer.animate().cancel()
    }

    override fun onDetachedFromWindow() {
        val wasDismissing = dismissing
        dismissing = false
        cancelTimersAndAnimations()
        if (wasDismissing) {
            queue.dismissCurrent()
        }
        super.onDetachedFromWindow()
    }
}
