package com.swonal.kiosk.ui.history

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.swonal.kiosk.theme.AwardColors
import com.swonal.kiosk.theme.SwonalPalette

/** The ring of an earned award's badge: a metal for a ladder, the accent ink for a badge. */
private const val EARNED_RING_DP = 2.5f

/** The thin border of a badge not earned yet. */
private const val LOCKED_RING_DP = 1f

/** The icon's size as a share of the badge's diameter, so it sits inside the ring at any font scale. */
private const val ICON_SHARE = 0.5f

/**
 * [badge] as a round badge [sizePx] across: an accent-tinted circle with the icon at full opacity once
 * earned, ringed in its ladder's metal ([AwardColors.metalInk]) or, for a badge, the accent ink; a
 * neutral circle with the icon at [AwardBadges.LOCKED_ICON_ALPHA] until then. Decorative: hidden from
 * TalkBack with everything in it, never focusable or clickable, so the card it sits in stays one stop
 * that reads exactly what it read before. The caller sizes it ([sizePx] square).
 */
internal fun awardIconBadge(ctx: Context, p: SwonalPalette, density: Float, badge: AwardBadge, sizePx: Int): View =
    FrameLayout(ctx).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (badge.earned) {
                setColor(p.accentMuted)
                setStroke((EARNED_RING_DP * density).toInt().coerceAtLeast(1), ringColor(p, badge.metal))
            } else {
                setColor(p.bgElevated)
                setStroke((LOCKED_RING_DP * density).toInt().coerceAtLeast(1), p.borderSubtle)
            }
        }
        isFocusable = false
        isClickable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(TextView(ctx).apply {
            text = badge.icon
            // In px, from the badge's own size: a larger font scale must not push the icon past the ring.
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx * ICON_SHARE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
            alpha = if (badge.earned) 1f else AwardBadges.LOCKED_ICON_ALPHA
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

/** An earned badge's ring: its ladder's metal, or the accent ink for a badge ([metal] null). */
private fun ringColor(p: SwonalPalette, metal: AwardMetal?): Int = when (metal) {
    AwardMetal.BRONZE -> AwardColors.metalInk(AwardColors.BRONZE, p.isDark)
    AwardMetal.SILVER -> AwardColors.metalInk(AwardColors.SILVER, p.isDark)
    AwardMetal.GOLD -> AwardColors.goldInk(p.isDark)
    null -> p.accentInk
}
