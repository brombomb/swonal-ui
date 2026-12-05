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

/**
 * Sub-screen stack of the History screen (pure logic, unit-tested). Each entry keeps the page built
 * for it, so going Back returns to the same page object with its fields (loaded range, scroll
 * position) intact; popping, clearing or restoring drops those pages.
 */
class HistoryBackStack {
    private class Entry(val route: HistoryRoute) { var page: HistoryPage? = null }

    private val routes = ArrayList<Entry>()

    val top: HistoryRoute? get() = routes.lastOrNull()?.route
    val isEmpty: Boolean get() = routes.isEmpty()

    /** The page for the top entry, built by [create] the first time and reused after that. */
    fun topPage(create: (HistoryRoute) -> HistoryPage): HistoryPage? {
        val entry = routes.lastOrNull() ?: return null
        return entry.page ?: create(entry.route).also { entry.page = it }
    }

    /** Pushes [route] unless it is already on top (a double tap). Returns true if pushed. */
    fun push(route: HistoryRoute): Boolean {
        if (top == route) return false
        routes.add(Entry(route))
        return true
    }

    fun pop(): HistoryRoute? = if (routes.isEmpty()) null else routes.removeAt(routes.lastIndex).route

    fun clear() = routes.clear()

    fun encode(): ArrayList<String> = routes.mapTo(ArrayList()) { it.route.encode() }

    fun restore(encoded: List<String>?) {
        routes.clear()
        encoded?.mapNotNullTo(routes) { raw -> HistoryRoute.decode(raw)?.let { Entry(it) } }
    }
}
