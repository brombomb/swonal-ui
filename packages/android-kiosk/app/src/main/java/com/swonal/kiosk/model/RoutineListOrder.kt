package com.swonal.kiosk.model

import com.swonal.kiosk.util.IsoTime

/**
 * Routine list sort choices, the same as the server app (services/routineList.ts) and the web UI
 * (utils/routineList.ts). The wire values are the `?sort=` values of `GET /api/templates`.
 */
enum class RoutineSort(val wireValue: String, val label: String) {
    /** Created, newest first (the order before sort choices existed). */
    NEWEST("newest", "Newest"),

    /** Last completed session first; routines never done after, newest created first. */
    RECENT("recent", "Recently done"),

    /** Name A-Z, ignoring case. */
    NAME("name", "Name A-Z");

    companion object {
        /** Unknown or missing = null (the embedded API answers 400 for an unknown `?sort=`). */
        fun fromWireOrNull(value: String?): RoutineSort? {
            val v = value?.trim()?.lowercase().orEmpty()
            return values().firstOrNull { it.wireValue == v }
        }

        fun fromWire(value: String?): RoutineSort = fromWireOrNull(value) ?: NEWEST
    }
}

/** Which routines a list returns: the `?archived=` values of `GET /api/templates`. */
enum class ArchivedFilter(val wireValue: String) {
    EXCLUDE("exclude"),
    ONLY("only"),
    INCLUDE("include");

    companion object {
        /** Also takes false (exclude), true (only) and all (include). Unknown = null. */
        fun fromWireOrNull(value: String?): ArchivedFilter? = when (value?.trim()?.lowercase()) {
            "false", "0" -> EXCLUDE
            "true", "1" -> ONLY
            "all" -> INCLUDE
            else -> values().firstOrNull { it.wireValue == value?.trim()?.lowercase() }
        }
    }
}

object RoutineListOrder {

    private fun ms(iso: String?): Long? = iso?.takeIf { it.isNotBlank() }?.let { IsoTime.parseUtcMs(it, Long.MIN_VALUE) }
        ?.takeIf { it != Long.MIN_VALUE }

    private val byNewest: Comparator<WorkoutTemplate> =
        compareByDescending<WorkoutTemplate> { ms(it.createdAt) ?: 0L }

    private val byName: Comparator<WorkoutTemplate> = Comparator { a, b -> compareNames(a.name, b.name) }

    /**
     * A-Z ignoring case, with runs of digits compared as numbers ("Day 9" before "Day 10"), like the
     * web's localeCompare(..., { numeric: true, sensitivity: 'base' }) for plain names.
     */
    internal fun compareNames(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val si = i
                val sj = j
                while (i < a.length && a[i].isDigit()) i++
                while (j < b.length && b[j].isDigit()) j++
                val na = a.substring(si, i).trimStart('0')
                val nb = b.substring(sj, j).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val cmp = na.compareTo(nb)
                if (cmp != 0) return cmp
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    /** A sorted copy. Ties fall back to newest, then name, so every device shows the same order. */
    fun sort(list: List<WorkoutTemplate>, sort: RoutineSort): List<WorkoutTemplate> = when (sort) {
        RoutineSort.NEWEST -> list.sortedWith(byNewest.then(byName))
        RoutineSort.NAME -> list.sortedWith(byName.then(byNewest))
        RoutineSort.RECENT -> list.sortedWith(
            compareBy<WorkoutTemplate> { ms(it.lastCompletedAt) == null }
                .thenByDescending { ms(it.lastCompletedAt) ?: 0L }
                .then(byNewest)
                .then(byName)
        )
    }

    fun filter(list: List<WorkoutTemplate>, archived: ArchivedFilter): List<WorkoutTemplate> = when (archived) {
        ArchivedFilter.INCLUDE -> list
        ArchivedFilter.EXCLUDE -> list.filter { it.archivedAt == null }
        ArchivedFilter.ONLY -> list.filter { it.archivedAt != null }
    }

    /** What one list shows: the main list (not archived) or the Archived view, sorted. */
    fun visible(list: List<WorkoutTemplate>, archivedView: Boolean, sort: RoutineSort): List<WorkoutTemplate> =
        sort(filter(list, if (archivedView) ArchivedFilter.ONLY else ArchivedFilter.EXCLUDE), sort)
}
