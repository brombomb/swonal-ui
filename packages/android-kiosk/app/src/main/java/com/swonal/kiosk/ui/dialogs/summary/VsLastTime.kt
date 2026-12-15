package com.swonal.kiosk.ui.dialogs.summary

import com.swonal.kiosk.db.history.SummaryRules
import kotlin.math.abs

/** Which way a workout's volume moved since the last time its routine was done. */
internal enum class VolumeTrend { UP, DOWN, SAME }

/**
 * The post-workout summary's "vs last time" chip: [text] as shown (`▲ 6% vs last time`), and
 * [spokenText] for TalkBack, which says the direction in words instead of reading the arrow.
 * [percent] is the change rounded to a whole percent, always 0 or more ([trend] gives the sign);
 * the text shows at most [MAX_SHOWN_PERCENT] (`▲ 999%+ vs last time`), so a tiny last time doesn't
 * fill the chip.
 */
internal data class VsLastTime(val trend: VolumeTrend, val percent: Int, val text: String, val spokenText: String) {
    companion object {
        private const val UP_ARROW = "▲"
        private const val DOWN_ARROW = "▼"
        private const val SAME_TEXT = "Same as last time"

        /** The largest rise the chip spells out; above it reads `▲ 999%+`. A drop can't pass 100%. */
        const val MAX_SHOWN_PERCENT = 999

        /**
         * This workout's volume [currentVolumeLb] against [previousVolumeLb], the lifter's volume
         * the last time they did the routine. The change is History's own [SummaryRules.percentChange]
         * (rounded half away from zero, so +2.5% and -2.5% both read as 3%), so the two never round a
         * change differently; one that rounds to 0% reads "Same as last time". Null when there is
         * nothing to compare with (the chip is hidden): this workout's or the previous volume is 0
         * or less, or either is not a finite number.
         */
        fun of(currentVolumeLb: Double, previousVolumeLb: Double): VsLastTime? {
            if (!currentVolumeLb.isFinite() || !previousVolumeLb.isFinite()) return null
            if (currentVolumeLb <= 0.0 || previousVolumeLb <= 0.0) return null
            val change = SummaryRules.percentChange(currentVolumeLb, previousVolumeLb) ?: return null
            val percent = abs(change)
            return when {
                percent == 0 -> VsLastTime(VolumeTrend.SAME, 0, SAME_TEXT, SAME_TEXT)
                change > 0 && percent > MAX_SHOWN_PERCENT -> VsLastTime(
                    VolumeTrend.UP, percent,
                    "$UP_ARROW $MAX_SHOWN_PERCENT%+ vs last time",
                    "Up more than $MAX_SHOWN_PERCENT percent compared with last time"
                )
                change > 0 -> VsLastTime(
                    VolumeTrend.UP, percent,
                    "$UP_ARROW $percent% vs last time", "Up $percent percent compared with last time"
                )
                else -> VsLastTime(
                    VolumeTrend.DOWN, percent,
                    "$DOWN_ARROW $percent% vs last time", "Down $percent percent compared with last time"
                )
            }
        }
    }
}
