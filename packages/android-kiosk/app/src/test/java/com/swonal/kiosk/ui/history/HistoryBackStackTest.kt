package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.HistoryCalendar.PeriodKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HistoryBackStackTest {

    @Test
    fun `push and pop follow stack order`() {
        val stack = HistoryBackStack()
        assertTrue(stack.isEmpty)
        stack.push(HistoryRoute.Workout("s1"))
        stack.push(HistoryRoute.Exercise("e1"))
        assertEquals(HistoryRoute.Exercise("e1"), stack.pop())
        assertEquals(HistoryRoute.Workout("s1"), stack.top)
        assertEquals(HistoryRoute.Workout("s1"), stack.pop())
        assertNull(stack.pop())
        assertTrue(stack.isEmpty)
    }

    @Test
    fun `double tap does not push the same route twice`() {
        val stack = HistoryBackStack()
        assertTrue(stack.push(HistoryRoute.Workout("s1")))
        assertFalse(stack.push(HistoryRoute.Workout("s1")))
        stack.push(HistoryRoute.Exercise("e1"))
        assertTrue(stack.push(HistoryRoute.Workout("s1")))
        assertEquals(3, stack.encode().size)
    }

    @Test
    fun `routes survive encode and restore`() {
        val stack = HistoryBackStack()
        stack.push(HistoryRoute.Workout("abc:1"))
        stack.push(HistoryRoute.Exercise("bench"))
        stack.push(HistoryRoute.Period(PeriodKind.MONTH, 1_700_000_000_000L))
        val restored = HistoryBackStack()
        restored.restore(stack.encode())
        assertEquals(HistoryRoute.Period(PeriodKind.MONTH, 1_700_000_000_000L), restored.pop())
        assertEquals(HistoryRoute.Exercise("bench"), restored.pop())
        assertEquals(HistoryRoute.Workout("abc:1"), restored.pop())
    }

    @Test
    fun `restore skips unreadable entries`() {
        val stack = HistoryBackStack()
        stack.restore(listOf("x:1", "w:", "p:DECADE:5", "p:WEEK:nope", "e:squat"))
        assertEquals(HistoryRoute.Exercise("squat"), stack.pop())
        assertTrue(stack.isEmpty)
        stack.restore(null)
        assertTrue(stack.isEmpty)
    }

    @Test
    fun `back returns to the same page object and a cleared stack builds fresh ones`() {
        val stack = HistoryBackStack()
        val built = mutableListOf<HistoryRoute>()
        val make: (HistoryRoute) -> HistoryPage = { route -> built += route; FakePage(route) }
        assertNull(stack.topPage(make))

        stack.push(HistoryRoute.Exercise("bench"))
        val exercise = stack.topPage(make)
        stack.push(HistoryRoute.Workout("s21"))
        stack.topPage(make)
        stack.pop()
        assertSame(exercise, stack.topPage(make))
        assertEquals(listOf<HistoryRoute>(HistoryRoute.Exercise("bench"), HistoryRoute.Workout("s21")), built)

        stack.clear() // lifter change
        stack.push(HistoryRoute.Exercise("bench"))
        assertNotSame(exercise, stack.topPage(make))
    }

    private class FakePage(route: HistoryRoute) : HistoryPage {
        override val title = route.encode()
        override fun createView(host: HistoryHost, lifterId: String): android.view.View = error("not used")
    }
}

class HistoryEntryTest {

    @Test
    fun `new screen is not opened while weight is engaged`() {
        assertTrue(HistoryEntry.blockedByWeight(tryNewHistory = true) { true })
        assertFalse(HistoryEntry.blockedByWeight(tryNewHistory = true) { false })
    }

    @Test
    fun `legacy screen is unchanged and does not read telemetry`() {
        assertFalse(HistoryEntry.blockedByWeight(tryNewHistory = false) { error("not read") })
    }
}
