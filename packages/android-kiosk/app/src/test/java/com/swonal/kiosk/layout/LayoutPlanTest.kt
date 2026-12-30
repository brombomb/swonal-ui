package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random

class LayoutPlanTest {

    private fun row(widget: LayoutWidget) = LayoutRow(listOf(listOf(LayoutItem.Widget(widget))))

    private fun screens(vararg moments: Pair<LayoutMoment, List<LayoutWidget>>) = LayoutScreens(
        AreaSet(), moments.associate { (m, list) -> m to AreaSet(mapOf(LayoutArea.UPPER to list.map(::row))) }
    )

    private fun spots(screens: LayoutScreens): List<List<LayoutWidget?>> = LayoutPlan.slots(screens, LayoutArea.UPPER).map { slot ->
        LayoutMoment.values().map { m -> slot.rows[m]?.let { (it.items.single() as LayoutItem.Widget).widget } }
    }

    private val e = LayoutWidget.EXERCISE
    private val r = LayoutWidget.REPS
    private val l = LayoutWidget.LOG_SET
    private val t = LayoutWidget.REST
    private val c = LayoutWidget.COACH

    @Test
    fun `rows that take each other's place share a spot, the others keep theirs`() {
        assertEquals(
            listOf(listOf(e, e, e, e), listOf(null, r, r, t), listOf(c, c, c, c)),
            spots(
                screens(
                    LayoutMoment.READY to listOf(e, c), LayoutMoment.LIFTING to listOf(e, r, c),
                    LayoutMoment.SET to listOf(e, r, c), LayoutMoment.REST to listOf(e, t, c)
                )
            )
        )
    }

    @Test
    fun `a moment with nothing in common uses the spots from the top`() {
        assertEquals(
            listOf(listOf(e, e, e, t), listOf(null, r, l, null)),
            spots(
                screens(
                    LayoutMoment.READY to listOf(e), LayoutMoment.LIFTING to listOf(e, r),
                    LayoutMoment.SET to listOf(e, l), LayoutMoment.REST to listOf(t)
                )
            )
        )
        assertEquals(emptyList<List<LayoutWidget?>>(), spots(screens()))
    }

    @Test
    fun `whatever the moments hold, each one gets all its rows in order`() {
        val random = Random(7)
        val widgets = LayoutWidget.values().toList()
        repeat(2000) {
            val moments = LayoutMoment.values().map { m -> m to widgets.shuffled(random).take(random.nextInt(6)) }
            val spots = spots(screens(*moments.toTypedArray()))
            moments.forEachIndexed { i, (_, list) -> assertEquals(list, spots.mapNotNull { it[i] }, "$moments") }
            assertTrue(spots.none { spot -> spot.all { it == null } }, "an empty spot: ${moments.toList()}")
        }
    }

    @Test
    fun `a row keeps its spot whichever moments it is there`() {
        // Placed one moment at a time, the last row would take the second spot first, and lose it later.
        assertEquals(
            listOf(listOf(e, e, e, t), listOf(null, r, r, null), listOf(c, null, c, c)),
            spots(
                screens(
                    LayoutMoment.READY to listOf(e, c), LayoutMoment.LIFTING to listOf(e, r),
                    LayoutMoment.SET to listOf(e, r, c), LayoutMoment.REST to listOf(t, c)
                )
            )
        )
        val random = Random(11)
        repeat(2000) {
            // Any moments that agree on the order
            val order = LayoutWidget.values().toList().shuffled(random).take(8)
            val moments = LayoutMoment.values().map { m -> m to order.filter { random.nextBoolean() } }
            val spots = spots(screens(*moments.toTypedArray()))
            order.forEach { widget -> assertTrue(spots.count { widget in it } <= 1, "${widget.id} moves: $moments") }
            assertTrue(spots.size <= order.size)
        }
    }

    @Test
    fun `a layout that swaps two rows at a moment gets both orders`() {
        val spots = spots(
            screens(
                LayoutMoment.READY to listOf(e, c), LayoutMoment.LIFTING to listOf(e, c),
                LayoutMoment.SET to listOf(e, c), LayoutMoment.REST to listOf(c, e)
            )
        )
        assertEquals(listOf(e, c), spots.mapNotNull { it[0] })
        assertEquals(listOf(c, e), spots.mapNotNull { it[3] })
        assertEquals(3, spots.size)
    }

    @Test
    fun `a tangled layout is planned quickly`() {
        // Every moment crosses between two chains at each step, so there are 2^20 ways down.
        val a = LayoutWidget.values().toList()
        val rows = (0 until 40).map { i -> LayoutRow(listOf(listOf(LayoutItem.Panel("p$i", listOf(LayoutItem.Widget(a[i % a.size])))))) }
        fun pick(i: Int) = (0 until 20).map { rows[2 * it + ((it * i / 2) % 2)] }
        val screens = LayoutScreens(AreaSet(), LayoutMoment.values().mapIndexed { i, m -> m to AreaSet(mapOf(LayoutArea.UPPER to pick(i))) }.toMap())
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2)) {
            repeat(50) { assertEquals(20, LayoutPlan.slots(screens, LayoutArea.UPPER).size) }
        }
    }
}
