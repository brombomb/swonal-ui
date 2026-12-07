package com.swonal.kiosk.ui.history

import android.graphics.PorterDuff
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import androidx.appcompat.content.res.AppCompatResources
import com.swonal.kiosk.R
import com.swonal.kiosk.db.achievements.awardsFor
import com.swonal.kiosk.theme.AwardColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.TimeZone

/**
 * The Calendar tab's award reads, one per lifter, kept on the tab (it lives as long as History) so a
 * calendar shown again, for a tab switch, a lifter switch or a re-render after an edit, reuses its
 * medals without a read while the [CalendarAwardMarks.Key] still holds.
 */
internal class CalendarAwardCache {
    private val byLifter = HashMap<String, Pair<CalendarAwardMarks.Key, Map<Int, Int>>>()

    fun marksFor(key: CalendarAwardMarks.Key): Map<Int, Int>? = byLifter[key.lifterId]?.takeIf { it.first == key }?.second

    fun store(key: CalendarAwardMarks.Key, marks: Map<Int, Int>) {
        byLifter[key.lifterId] = key to marks
    }
}

/**
 * Award medals on one calendar view's day cells: a small gold medal on a chip in the top-end corner
 * of each past or current day where the lifter earned an award ([CalendarAwardMarks]), and the
 * award count after the day's TalkBack description. Volume shading, the today ring, future dimming
 * and taps stay the grid's; the cell's size doesn't change (the medal is a layer of its background).
 *
 * The grid registers its workout days ([attach]) and calls [refresh] once it has rendered. [refresh]
 * reads [awardsFor] only when the key changed and [cache] has no result for it: on Dispatchers.IO in
 * the page's scope, after the grid's own read, so the grid never waits for it. A result lands only
 * while its key is still the wanted one and the view is still shown ([isShown]); a replaced page
 * cancels the read with its scope. A failed read leaves the days without medals and is not retried
 * for the same key, so month steps never read again.
 */
internal class CalendarAwardMedals(
    private val host: HistoryHost,
    private val lifterId: String,
    private val tz: TimeZone,
    private val weekStart: Int,
    private val cache: CalendarAwardCache,
    private val isShown: () -> Boolean
) {
    private class Cell(val view: View, val dayKey: Int, val todayKey: Int, val description: CharSequence?, val background: Drawable) {
        var marked = false
    }

    private val cells = ArrayList<Cell>()

    /** The key of the marks shown or being read; null before the first [refresh]. */
    private var wantedKey: CalendarAwardMarks.Key? = null

    /** Awards per day for [wantedKey]; null while reading or after a failed read (no medals). */
    private var marks: Map<Int, Int>? = null

    /** The grid is about to be rebuilt: its old cells are gone. */
    fun forgetCells() {
        cells.clear()
    }

    /**
     * Registers a day cell the grid just built, with its description and background as the grid made
     * them; [refresh] marks it. Days without a workout never get a medal.
     */
    fun attach(cell: View, dayKey: Int, todayKey: Int, hasWorkout: Boolean) {
        if (!hasWorkout) return
        val background = cell.background ?: return
        cells += Cell(cell, dayKey, todayKey, cell.contentDescription, background)
    }

    /** After the grid rendered for [nowMs]: shows the marks for the current key, reading them if needed. */
    fun refresh(nowMs: Long) {
        val key = CalendarAwardMarks.key(lifterId, weekStart, host.repo.setsLoggedFlow.value, nowMs, tz)
        if (key != wantedKey) {
            wantedKey = key
            marks = cache.marksFor(key)
            if (marks == null) read(key, nowMs)
        }
        cells.forEach(::apply)
    }

    private fun read(key: CalendarAwardMarks.Key, nowMs: Long) {
        val db = host.repo.localDb
        host.scope.launch {
            val read = try {
                withContext(Dispatchers.IO) { db.awardsFor(lifterId, nowMs, tz)?.let { CalendarAwardMarks.byDay(it, tz) } }
            } catch (e: CancellationException) {
                throw e // History closed or the page was replaced: stop
            } catch (e: Exception) {
                null
            }
            // Null (failed or no lifter): no medals. A newer key or a removed view drops a late result.
            if (read == null || key != wantedKey || !isShown()) return@launch
            cache.store(key, read)
            marks = read
            cells.forEach(::apply)
        }
    }

    private fun apply(cell: Cell) {
        val count = CalendarAwardMarks.medalCount(marks, cell.dayKey, cell.todayKey)
        cell.view.contentDescription = cell.description?.let { "$it${CalendarAwardMarks.spokenSuffix(count)}" }
        val marked = count > 0
        if (marked == cell.marked) return
        cell.view.background = if (marked) withMedal(cell.background) else cell.background
        cell.marked = marked
    }

    /**
     * [base] with the medal on top in the top-end corner, on a chip in the card's colour ringed in
     * award gold, so it reads on every shading level and inside the today ring, in light and dark.
     * The medal is drawn in greys and multiplied by [AwardColors.GOLD], as its drawable intends.
     */
    private fun withMedal(base: Drawable): Drawable {
        val medal = AppCompatResources.getDrawable(host.context, R.drawable.ic_award_medal)?.mutate() ?: return base
        medal.setTint(AwardColors.GOLD)
        medal.setTintMode(PorterDuff.Mode.MULTIPLY)
        val p = host.palette
        val chip = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(p.bgElevated)
            setStroke(host.dp(CHIP_STROKE_DP), AwardColors.goldInk(p.isDark))
        }
        return LayerDrawable(arrayOf(base, chip, medal)).apply {
            corner(CHIP_LAYER, CHIP_DP, CORNER_INSET_DP)
            corner(MEDAL_LAYER, MEDAL_DP, CORNER_INSET_DP + (CHIP_DP - MEDAL_DP) / 2)
        }
    }

    /** A [sizeDp] square layer in the top-end corner, [insetDp] in from both edges (API 23 layer gravity). */
    private fun LayerDrawable.corner(index: Int, sizeDp: Int, insetDp: Int) {
        setLayerGravity(index, Gravity.TOP or Gravity.END)
        setLayerSize(index, host.dp(sizeDp), host.dp(sizeDp))
        setLayerInsetRelative(index, 0, host.dp(insetDp), host.dp(insetDp), 0)
    }

    private companion object {
        const val MEDAL_DP = 14
        const val CHIP_DP = 18
        const val CHIP_STROKE_DP = 1

        /** Clear of the cell's 12 dp rounded corner and its 3 dp today ring. */
        const val CORNER_INSET_DP = 5
        const val CHIP_LAYER = 1
        const val MEDAL_LAYER = 2
    }
}
