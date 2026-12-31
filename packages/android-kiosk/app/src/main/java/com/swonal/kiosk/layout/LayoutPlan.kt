package com.swonal.kiosk.layout

/**
 * One spot in an area, and the row it shows at each moment. The spot is as tall as the tallest of its
 * [rows], so the dial and every other spot stay where they are when the moment changes.
 */
data class LayoutSlot(val rows: Map<LayoutMoment, LayoutRow>)

/**
 * Turns the rows an area has at each moment into spots that don't move. A row that is there at several
 * moments keeps one spot, and rows that take each other's place share one: today's rest timer and the
 * balance and speed row, for example.
 *
 * Only a layout that itself puts the same rows in another order at another moment makes a row change spots.
 */
object LayoutPlan {
    /**
     * The `setup` row of a spot that differs there only by the arm setup, where the other moments have the demo; else
     * null. The two share one space, of the arm setup's size.
     */
    fun armThenDemo(slot: LayoutSlot): LayoutRow? {
        val setup = slot.rows[LayoutMoment.SETUP] ?: return null
        val after = LayoutMoment.values().filter { it != LayoutMoment.SETUP }.map { slot.rows[it] }.distinct().singleOrNull() ?: return null
        val swapped = LayoutRow(setup.columns.map { column ->
            column.map { if (it == LayoutItem.Widget(LayoutWidget.ARM_SETUP)) LayoutItem.Widget(LayoutWidget.DEMO) else it }
        })
        return setup.takeIf { it != after && swapped == after }
    }

    /** A row, and the rows right above it at the moments it is there. */
    private class Node(val row: LayoutRow) {
        val moments = mutableSetOf<LayoutMoment>()
        val above = mutableSetOf<Node>()

        /** Looks at each row once, so a tangled file can't make this slow. */
        fun isBelow(other: Node): Boolean {
            val seen = mutableSetOf<Node>()
            val next = ArrayList(above)
            while (next.isNotEmpty()) {
                val node = next.removeAt(next.size - 1)
                if (node === other) return true
                if (seen.add(node)) next += node.above
            }
            return false
        }

        /** As high as the rows above it allow, at every moment together. */
        val spot: Int by lazy { above.maxOfOrNull { it.spot + 1 } ?: 0 }
    }

    /** The spots of [area], top to bottom. At every moment they hold that moment's rows, in order. */
    fun slots(screens: LayoutScreens, area: LayoutArea): List<LayoutSlot> {
        val nodes = mutableListOf<Node>()
        for (moment in LayoutMoment.values()) {
            var previous: Node? = null
            for (row in screens.at(moment).rowsIn(area)) {
                val above = previous
                val node = nodes.firstOrNull { n ->
                    n.row == row && moment !in n.moments && (above == null || (n !== above && !above.isBelow(n)))
                } ?: Node(row).also { nodes += it }
                node.moments += moment
                if (above != null) node.above += above
                previous = node
            }
        }
        val count = nodes.maxOfOrNull { it.spot + 1 } ?: 0
        return List(count) { spot ->
            LayoutSlot(LayoutMoment.values().mapNotNull { m -> nodes.firstOrNull { it.spot == spot && m in it.moments }?.let { m to it.row } }.toMap())
        }
    }
}
