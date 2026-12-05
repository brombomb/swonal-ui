package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Same cases as server-app tests/routineArchive.test.ts, so the kiosk and web order lists alike. */
class RoutineListOrderTest {

    private fun tpl(name: String, created: String, lastDone: String? = null, archived: String? = null) =
        WorkoutTemplate(id = name, userId = "u", name = name, createdAt = created, lastCompletedAt = lastDone, archivedAt = archived)

    private val rows = listOf(
        tpl("bravo", "2026-12-01T00:00:00.000Z"),
        tpl("Alpha", "2026-12-03T00:00:00.000Z", lastDone = "2026-12-02T10:00:00.000Z"),
        tpl("charlie 10", "2026-12-02T00:00:00.000Z", lastDone = "2026-12-04T10:00:00.000Z"),
        tpl("charlie 9", "2026-12-04T00:00:00.000Z")
    )

    private fun names(list: List<WorkoutTemplate>) = list.map { it.name }

    @Test
    fun `newest, recently done (never-done last, newest first) and name A-Z`() {
        assertEquals(listOf("charlie 9", "Alpha", "charlie 10", "bravo"), names(RoutineListOrder.sort(rows, RoutineSort.NEWEST)))
        assertEquals(listOf("charlie 10", "Alpha", "charlie 9", "bravo"), names(RoutineListOrder.sort(rows, RoutineSort.RECENT)))
        assertEquals(listOf("Alpha", "bravo", "charlie 9", "charlie 10"), names(RoutineListOrder.sort(rows, RoutineSort.NAME)))
    }

    @Test
    fun `names compare ignoring case, with numbers in natural order`() {
        assertTrue(RoutineListOrder.compareNames("Day 9", "day 10") < 0)
        assertTrue(RoutineListOrder.compareNames("Day 010", "Day 9") > 0)
        assertTrue(RoutineListOrder.compareNames("abc", "ABD") < 0)
        assertEquals(0, RoutineListOrder.compareNames("Push A", "push a"))
        assertTrue(RoutineListOrder.compareNames("Push", "Push A") < 0)
    }

    @Test
    fun `the main list and the Archived view split on archivedAt`() {
        val list = rows.mapIndexed { i, t -> if (i == 0) t.copy(archivedAt = "2026-12-05T00:00:00.000Z") else t }
        assertEquals(listOf("Alpha", "charlie 9", "charlie 10"), names(RoutineListOrder.visible(list, archivedView = false, sort = RoutineSort.NAME)))
        assertEquals(listOf("bravo"), names(RoutineListOrder.visible(list, archivedView = true, sort = RoutineSort.NAME)))
        assertEquals(4, RoutineListOrder.filter(list, ArchivedFilter.INCLUDE).size)
    }

    @Test
    fun `wire values, as the embedded API and the saved preference read them`() {
        assertEquals(RoutineSort.RECENT, RoutineSort.fromWireOrNull(" Recent "))
        assertNull(RoutineSort.fromWireOrNull("oldest"))
        assertEquals(RoutineSort.NEWEST, RoutineSort.fromWire(null))
        assertEquals(RoutineSort.NEWEST, RoutineSort.fromWire("junk"))
        assertEquals(ArchivedFilter.EXCLUDE, ArchivedFilter.fromWireOrNull("false"))
        assertEquals(ArchivedFilter.ONLY, ArchivedFilter.fromWireOrNull("true"))
        assertEquals(ArchivedFilter.INCLUDE, ArchivedFilter.fromWireOrNull("all"))
        assertEquals(ArchivedFilter.ONLY, ArchivedFilter.fromWireOrNull("only"))
        assertNull(ArchivedFilter.fromWireOrNull("maybe"))
    }
}
