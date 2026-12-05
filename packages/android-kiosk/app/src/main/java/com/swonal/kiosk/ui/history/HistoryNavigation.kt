package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.HistoryCalendar.PeriodKind

/** A sub-screen shown inside the History screen, above the tabs. */
sealed class HistoryRoute {
    data class Workout(val sessionId: String) : HistoryRoute()
    data class Exercise(val exerciseId: String) : HistoryRoute()
    /** A week/month/year summary; [anchorMs] is any instant inside the period. */
    data class Period(val kind: PeriodKind, val anchorMs: Long) : HistoryRoute()

    /** Compact form for saved instance state; see [decode]. */
    fun encode(): String = when (this) {
        is Workout -> "w:$sessionId"
        is Exercise -> "e:$exerciseId"
        is Period -> "p:${kind.name}:$anchorMs"
    }

    companion object {
        fun decode(raw: String): HistoryRoute? {
            val value = raw.substringAfter(':', "")
            return when (raw.substringBefore(':')) {
                "w" -> value.takeIf { it.isNotEmpty() }?.let { Workout(it) }
                "e" -> value.takeIf { it.isNotEmpty() }?.let { Exercise(it) }
                "p" -> {
                    val kind = PeriodKind.values().firstOrNull { it.name == value.substringBefore(':') }
                    val anchor = value.substringAfter(':', "").toLongOrNull()
                    if (kind != null && anchor != null) Period(kind, anchor) else null
                }
                else -> null
            }
        }
    }
}

/** How pages move around the History screen. Sub-screens open on top of the current tab. */
interface HistoryNavigator {
    fun openWorkout(sessionId: String)
    fun openExercise(exerciseId: String)
    fun openPeriod(kind: PeriodKind, anchorMs: Long)

    /** Closes the top sub-screen. Returns false when already on a tab. */
    fun back(): Boolean
}

/** Sub-screen stack of the History screen (pure logic, unit-tested). */
class HistoryBackStack {
    private val routes = ArrayList<HistoryRoute>()

    val top: HistoryRoute? get() = routes.lastOrNull()
    val isEmpty: Boolean get() = routes.isEmpty()

    /** Pushes [route] unless it is already on top (a double tap). Returns true if pushed. */
    fun push(route: HistoryRoute): Boolean {
        if (routes.lastOrNull() == route) return false
        routes.add(route)
        return true
    }

    fun pop(): HistoryRoute? = if (routes.isEmpty()) null else routes.removeAt(routes.lastIndex)

    fun clear() = routes.clear()

    fun encode(): ArrayList<String> = routes.mapTo(ArrayList()) { it.encode() }

    fun restore(encoded: List<String>?) {
        routes.clear()
        encoded?.mapNotNullTo(routes) { HistoryRoute.decode(it) }
    }
}
