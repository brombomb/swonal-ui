package com.swonal.kiosk.ui

import android.view.View
import android.widget.TextView
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.history.LastTime
import com.swonal.kiosk.db.history.LastTimeQueries
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest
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
 * run on the database's IO dispatcher and a newer key cancels an older one ([mapLatest]), so a
 * stale result never reaches the screen and nothing runs on the telemetry path.
 */
object LastTimeLine {

    /** What the line depends on. */
    data class Key(
        val userId: String,
        val exerciseId: String,
        val sessionId: String?,
        val unit: String,
        val setsLogged: Long
    )

    fun keyOf(ui: KioskUiState, setsLogged: Long): Key? {
        val userId = ui.activeUser?.id ?: return null
        val exerciseId = ui.activeExercise?.id ?: return null
        return Key(userId, exerciseId, ui.sessionState.activeSessionId, ui.activeUnit, setsLogged)
    }

    /** The line's text for each change of [uiState]'s lifter/exercise/workout or of [setsLogged]; null hides it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun texts(db: SwonalDatabase, uiState: StateFlow<KioskUiState>, setsLogged: StateFlow<Long>): Flow<String?> =
        combine(uiState, setsLogged) { ui, n -> keyOf(ui, n) }
            .distinctUntilChanged()
            .mapLatest { key ->
                if (key == null) return@mapLatest null
                val lastTime = try {
                    LastTimeQueries.lastTime(db, key.userId, key.exerciseId, key.sessionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null // A failed lookup only hides the line; it never interrupts lifting.
                } ?: return@mapLatest null
                LastTimeFormat.format(lastTime, key.unit)
            }
            .distinctUntilChanged()

    fun render(view: TextView, text: String?) {
        if (text == null) {
            if (view.visibility != View.GONE) view.visibility = View.GONE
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
        locale: Locale = Locale.getDefault()
    ): String {
        val bodyweight = lastTime.bodyweight
        val shown = lastTime.sets.take(MAX_SETS_SHOWN)
        val sets = if (bodyweight) {
            shown.joinToString(", ") { it.reps.toString() } + " reps"
        } else {
            shown.joinToString(", ") { s ->
                val w = if (s.weightLb <= 0.0) "BW" else Units.formatCompactWeight(s.weightLb, unit)
                "$w×${s.reps}"
            }
        }
        val more = lastTime.sets.size - shown.size
        val setsText = if (more > 0) "$sets +$more" else sets
        val unitLabel = if (Units.isKg(unit)) "kg" else "lb"
        val pr = when {
            bodyweight && lastTime.prReps != null -> " · PR ${lastTime.prReps} reps"
            !bodyweight && lastTime.prWeightLb != null ->
                " · PR ${Units.formatCompactWeight(lastTime.prWeightLb, unit)} $unitLabel"
            else -> ""
        }
        return "Last time (${formatDay(lastTime.startedAt, nowMs, timeZone, locale)}): $setsText$pr"
    }

    /** "Nov 28" in the kiosk's time zone; "Nov 28, 2025" when it isn't this year. */
    fun formatDay(startedAtIso: String, nowMs: Long, timeZone: TimeZone, locale: Locale): String {
        val ms = IsoTime.parseUtcMs(startedAtIso, fallbackMs = nowMs)
        val then = Calendar.getInstance(timeZone, locale).apply { timeInMillis = ms }
        val now = Calendar.getInstance(timeZone, locale).apply { timeInMillis = nowMs }
        val pattern = if (then.get(Calendar.YEAR) == now.get(Calendar.YEAR)) "MMM d" else "MMM d, yyyy"
        return SimpleDateFormat(pattern, locale).apply { this.timeZone = timeZone }.format(Date(ms))
    }
}
