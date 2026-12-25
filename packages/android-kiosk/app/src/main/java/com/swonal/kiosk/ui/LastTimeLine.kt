package com.swonal.kiosk.ui

import android.view.View
import android.widget.TextView
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.history.LastTime
import com.swonal.kiosk.db.history.LastTimeQueries
import com.swonal.kiosk.db.history.LastTimeSet
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The in-workout "Last time" line (design §10):
 * "Last time (Nov 28): 60×10, 65×8, 65×8 · PR 70 lb".
 *
 * It shows the lifter whose turn it is (the active lifter, which partner mode rotates), and is
 * looked up again when the lifter, exercise, workout, unit or logged-set count changes. Lookups
 * run on the database's IO dispatcher and a newer key cancels an older one, so a stale
 * result never reaches the screen (see [keyTexts]) and nothing runs on the telemetry path.
 */
object LastTimeLine {

    /** What the line depends on. */
    data class Key(
        val userId: String,
        val exerciseId: String,
        val sessionId: String?,
        val unit: String,
        val setsLogged: Long,
        /** A Smart Bar move: weights show as bar totals ([BarWeight]). */
        val barTotal: Boolean = false
    )

    fun keyOf(ui: KioskUiState, setsLogged: Long): Key? {
        val userId = ui.activeUser?.id ?: return null
        val exerciseId = ui.activeExercise?.id ?: return null
        return Key(userId, exerciseId, ui.sessionState.activeSessionId, ui.activeUnit, setsLogged, ui.activeBarMove)
    }

    /**
     * The line's text for each change of [uiState]'s lifter/exercise/workout/unit or of
     * [setsLogged]; null hides it. When anything but the set count changes, the old text is
     * cleared at once (it may be another lifter's), before the new lookup returns. A refresh after
     * a set keeps the current text until the new one arrives.
     */
    fun texts(db: SwonalDatabase, uiState: StateFlow<KioskUiState>, setsLogged: StateFlow<Long>): Flow<String?> =
        keyTexts(
            combine(uiState, setsLogged) { ui, n -> keyOf(ui, n) }.distinctUntilChanged()
        ) { key -> LastTimeQueries.lastTime(db, key.userId, key.exerciseId, key.sessionId) }

    /**
     * [texts] over any key stream and lookup (tested with a fake lookup). A new key cancels the
     * running lookup without waiting for it: a SQLite read inside `withDb` doesn't stop until it
     * finishes, and the clear for another lifter must not wait behind it. Collect on one thread
     * (the main thread, as MainActivity does): a cancelled lookup then resumes after the clear and
     * never emits, so its result never shows under the new key.
     */
    internal fun keyTexts(keys: Flow<Key?>, lookup: suspend (Key) -> LastTime?): Flow<String?> = channelFlow {
        // The context of the text on screen (null: nothing shown).
        var shownFor: Key? = null
        var running: Job? = null
        keys.collect { key ->
            running?.cancel()
            if (key == null || shownFor?.copy(setsLogged = key.setsLogged) != key) {
                // Another lifter, exercise, workout or unit: never leave the old line up meanwhile.
                shownFor = null
                send(null)
            }
            if (key == null) return@collect
            running = launch {
                val lastTime = try {
                    lookup(key)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null // A failed lookup only hides the line; it never interrupts lifting.
                }
                ensureActive()
                shownFor = key
                send(lastTime?.let { LastTimeFormat.format(it, key.unit, barTotal = key.barTotal) })
            }
        }
    }.distinctUntilChanged()

    /**
     * Shows [text], or blanks the line. The line keeps its height either way (INVISIBLE, never
     * GONE): it sits above the load dial, so showing or hiding it must never move WEIGHT OFF.
     */
    fun render(view: TextView, text: String?) {
        if (text == null) {
            if (view.visibility != View.INVISIBLE) view.visibility = View.INVISIBLE
        } else {
            if (view.text?.toString() != text) view.text = text
            if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
        }
    }
}

/** The "Last time" line's text, with no Android dependencies (JVM-tested). */
object LastTimeFormat {

    private const val MAX_SETS_SHOWN = 6

    fun format(
        lastTime: LastTime,
        unit: String,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.getDefault(),
        barTotal: Boolean = false
    ): String {
        val bodyweight = lastTime.bodyweight
        val shown = lastTime.sets.take(MAX_SETS_SHOWN)
        val sets = if (bodyweight) {
            shown.joinToString(", ") { repsOf(it) } + " reps"
        } else {
            shown.joinToString(", ") { s ->
                val w = if (s.weightLb <= 0.0) "BW" else BarWeight.compact(s.weightLb, unit, barTotal)
                "$w×${repsOf(s)}"
            }
        }
        val more = lastTime.sets.size - shown.size
        val setsText = if (more > 0) "$sets +$more" else sets
        val unitLabel = BarWeight.unitWord(unit, barTotal)
        val pr = when {
            bodyweight && lastTime.prReps != null -> " · PR ${lastTime.prReps} reps"
            !bodyweight && lastTime.prWeightLb != null ->
                " · PR ${BarWeight.compact(lastTime.prWeightLb, unit, barTotal)} $unitLabel"
            else -> ""
        }
        val day = formatDay(lastTime.startedAt, nowMs, timeZone, locale)
        val label = if (day != null) "Last time ($day)" else "Last time"
        return "$label: $setsText$pr"
    }

    /** "10", or "10/9" for a set done as Side 1 and Side 2. */
    private fun repsOf(set: LastTimeSet): String = if (set.side2Reps == null) "${set.reps}" else "${set.reps}/${set.side2Reps}"

    /**
     * "Nov 28" in the kiosk's time zone; "Nov 28, 2025" when it isn't this year. Null when
     * [startedAtIso] can't be read, so a bad timestamp never shows as today.
     */
    fun formatDay(startedAtIso: String, nowMs: Long, timeZone: TimeZone, locale: Locale): String? {
        val ms = IsoTime.parseUtcMs(startedAtIso, fallbackMs = Long.MIN_VALUE)
        if (ms == Long.MIN_VALUE) return null
        val then = Calendar.getInstance(timeZone, locale).apply { timeInMillis = ms }
        val now = Calendar.getInstance(timeZone, locale).apply { timeInMillis = nowMs }
        val pattern = if (then.get(Calendar.YEAR) == now.get(Calendar.YEAR)) "MMM d" else "MMM d, yyyy"
        return SimpleDateFormat(pattern, locale).apply { this.timeZone = timeZone }.format(Date(ms))
    }
}
