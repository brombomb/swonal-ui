package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Every layout the app ships is accepted and drawable, and Flow is what it says. */
class LayoutFilesTest {

    private val files = File("src/main/assets/layouts").listFiles()!!.sortedBy { it.name }

    private fun layout(file: File): ScreenLayout = when (val r = ScreenLayoutCodec.parse(file.readText())) {
        is LayoutParseResult.Ok -> r.layout
        is LayoutParseResult.Rejected -> error("${file.name} is refused: ${r.problems.joinToString("\n")}")
    }

    private val flow = layout(File("src/main/assets/layouts/flow.json"))

    private fun plan(): ScreenPlan = (ScreenArrangement.of(flow) as ScreenArrangement.Result.Built).plan

    private fun ids(rows: List<PlanRow>) = rows.map { row -> row.widgets.joinToString(" ") { it.id } }

    @Test
    fun `every layout file in the app is accepted and drawn`() {
        assertTrue(files.size >= 2, files.toList().toString())
        files.forEach { file ->
            val layout = layout(file)
            assertEquals("${layout.id}.json", file.name)
            val drawn = ScreenArrangement.of(layout)
            assertTrue(drawn !is ScreenArrangement.Result.NotYet, "${file.name}: $drawn")
        }
    }

    @Test
    fun `flow has every widget, the demo where setup has the arm guide`() {
        assertEquals("Flow", flow.name)
        val placed = LayoutMoment.values().flatMap { flow.guided.at(it).onScreen }.toSet()
        assertEquals(LayoutWidget.values().toSet() - LayoutWidget.ARM_GRAPHS, placed)
        val setup = flow.guided.at(LayoutMoment.SETUP).onScreen
        val ready = flow.guided.at(LayoutMoment.READY).onScreen
        assertEquals(setOf(LayoutWidget.ARM_SETUP), setup.toSet() - ready.toSet())
        assertEquals(setOf(LayoutWidget.DEMO), ready.toSet() - setup.toSet())
        assertNull(flow.freeLiftChanges)
        assertEquals(setOf(LayoutMoment.SETUP, LayoutMoment.REST), flow.guided.moments.keys)
    }

    @Test
    fun `flow is built with its rows in the order it gives`() {
        val plan = plan()
        assertEquals(listOf("program", "progress", "exercise last-time navigate arm-setup attachment", "modes"), ids(plan.upper))
        assertEquals(listOf(LayoutWidget.WEIGHT_STEPS, LayoutWidget.RECORDS), plan.underDial)
        assertEquals(listOf("symmetry speed", "reps log-set finish", "up-next", "heart-rate", "coach", "music audio"), ids(plan.below))
        // The rest timer takes balance and speed's place, as on today's screen.
        assertEquals("symmetry speed", ids(plan.below.filter { it.timer }).single())
        assertEquals(RestRule.AS_TODAY, plan.restRule)
        assertEquals(setOf(LayoutWidget.ARM_GRAPHS), plan.omitted)
        assertEquals(listOf("exercise last-time navigate arm-setup attachment"), ids(plan.upper.filter { it.demoAfter }))
    }

    @Test
    fun `with every row showing flow still leaves the dial its room`() {
        val plan = plan()
        assertTrue(ScreenArrangement.neededHeightDp(plan) <= ScreenLayoutChecker.HEIGHT_DP, "${ScreenArrangement.neededHeightDp(plan)}")
        // Balance and speed, up next, the bottom rows, the program and the progress card can all fold.
        assertEquals(listOf("coach", "heart-rate", "symmetry speed", "music audio", "program", "up-next", "progress"), ids(plan.foldOrder))
    }
}
