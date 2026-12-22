package com.swonal.kiosk.ui

import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.ui.views.WorkoutColumnLayout
import com.swonal.kiosk.ui.views.dialRoomBelowPill
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The workout screen's structure keeps WEIGHT OFF on screen whatever a lifter's layout hides:
 * the main column never scrolls, the load stage is the only part that takes up spare height (so
 * hiding a card can only give it more room), and the layout ids the cards and the safety spine
 * name are real.
 */
class WorkoutScreenLayoutXmlTest {

    private val root: Element = DocumentBuilderFactory.newInstance()
        .newDocumentBuilder()
        .parse(File("src/main/res/layout/activity_kiosk.xml"))
        .documentElement

    private fun Element.id(): String = getAttribute("android:id").substringAfter("@+id/")

    private fun allElements(): List<Element> {
        val nodes = root.getElementsByTagName("*")
        return (0 until nodes.length).map { nodes.item(it) as Element } + root
    }

    private fun byId(id: String): Element? = allElements().firstOrNull { it.id() == id }

    private fun Element.children(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    @Test
    fun `every view a card or the safety spine names exists`() {
        val ids = allElements().map { it.id() }.filter { it.isNotEmpty() }.toSet()
        WorkoutCard.values().forEach { card ->
            card.views.forEach { assertTrue(it in ids, "${card.wire} names missing view $it") }
        }
        WorkoutCard.SAFETY_SPINE_VIEWS.forEach { assertTrue(it in ids, "spine view $it is missing") }
    }

    @Test
    fun `the main column is a plain non-scrolling column`() {
        val main = byId("mainColumn") ?: error("no mainColumn")
        // A LinearLayout that also folds optional rows when the dial would get too small
        assertEquals(WorkoutColumnLayout::class.java.name, main.tagName)
        assertEquals("vertical", main.getAttribute("android:orientation"))
        // Nothing between the root and the dial scrolls
        var node: org.w3c.dom.Node? = byId("loadDialView")!!.parentNode
        while (node is Element) {
            assertTrue(!node.tagName.contains("Scroll") && !node.tagName.contains("RecyclerView") && !node.tagName.contains("ListView"),
                "the dial sits inside a scrolling ${node.tagName}")
            node = node.parentNode
        }
    }

    @Test
    fun `only the load stage takes up spare height`() {
        val main = byId("mainColumn")!!
        val weighted = main.children().filter { it.getAttribute("android:layout_weight").isNotEmpty() }
        assertEquals(listOf("centerLoadStage"), weighted.map { it.id() })
        val stage = weighted.single()
        assertEquals("0dp", stage.getAttribute("android:layout_height"))
        assertEquals("1", stage.getAttribute("android:layout_weight"))
    }

    private fun Element.descendantIds(): Set<String> = getElementsByTagName("*").let { nodes ->
        (0 until nodes.length).map { (nodes.item(it) as Element).id() }.filter { it.isNotEmpty() }.toSet()
    }

    @Test
    fun `the screen reads exercise, setup, reps, telemetry, weight, then the footer`() {
        val order = byId("mainColumn")!!.children().map { it.id() }
        assertEquals(
            listOf(
                "exerciseHeaderCard", "setupCard", "setControlDeck", "telemetryStrip", "centerLoadStage",
                "footerRow", "musicDock"
            ),
            order.dropWhile { it != "exerciseHeaderCard" }
        )
        fun assertHolds(card: String, vararg ids: String) {
            val inside = byId(card)!!.descendantIds()
            ids.forEach { assertTrue(it in inside, "$card does not hold $it") }
        }
        assertHolds("exerciseHeaderCard", "tvExerciseTitle", "upNextCard", "btnPrevExercise", "btnWorkoutLibrary", "btnNextExercise", "formDemoCard", "btnRestoreFormDemo")
        assertHolds("setupCard", "armSetupDiagram", "btnAccHandles", "btnAccBar", "btnAccRope", "btnAccStraps",
            "btnModeStandard", "btnModeEccentric", "btnModeChains", "btnModeSmartFlex", "btnModeSpotter", "btnModeBurnout", "modifierControlRow")
        assertHolds("setControlDeck", "btnRepMinus", "tvCompletedReps", "btnRepPlus", "btnCompleteSet", "btnCancelAutoComplete", "btnFinishWorkout")
    }

    @Test
    fun `the modifier row and the form demo open inside fixed heights`() {
        // Showing either must not move the load dial below them.
        listOf("modifierControlRow" to "@dimen/kiosk_setup_height", "formDemoCard" to "@dimen/kiosk_form_demo_height").forEach { (id, height) ->
            val fixed = generateSequence(byId(id)!!.parentNode as? Element) { it.parentNode as? Element }
                .any { it.getAttribute("android:layout_height") == height }
            assertTrue(fixed, "$id is not inside a $height tall view")
        }
    }

    @Test
    fun `a short load stage shrinks the dial, not the weight buttons`() {
        val rows = byId("centerLoadStage")!!.children()
        val weighted = rows.filter { it.getAttribute("android:layout_weight").isNotEmpty() }
        assertTrue("loadDialView" in weighted.single().descendantIds())
        assertTrue("btnStepMinusLarge" !in weighted.single().descendantIds())
    }

    @Test
    fun `the rest timer never reaches the dial's WEIGHT pill, even on the smallest dial`() {
        fun Element.dp(attr: String): Float = getAttribute("android:$attr").removeSuffix("dp").toFloatOrNull() ?: 0f
        val timer = byId("restTimerOverlay")!!
        // One row of single views, so it is as tall as the tallest of them.
        assertEquals("horizontal", timer.getAttribute("android:orientation"))
        assertTrue(timer.children().all { it.id().isNotEmpty() }, "the timer's row holds an unnamed stack")
        val row = timer.children().maxOf { it.dp("layout_height") }
        assertEquals(48f, byId("tvRestCountdown")!!.dp("layout_height"), "the countdown (tap to pause) is a 48dp target")
        val needed = row + 2 * timer.dp("paddingVertical") + timer.dp("layout_marginBottom")
        val dimens = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/dimens.xml"))
            .getElementsByTagName("dimen").let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
        val minDial = dimens.first { it.getAttribute("name") == "kiosk_dial_min_size" }.textContent.removeSuffix("dp").toFloat()
        val room = dialRoomBelowPill(minDial)
        assertTrue(needed <= room, "the timer needs $needed dp but a $minDial dp dial leaves $room dp under the pill")
    }

    @Test
    fun `only optional rows fold to make room for the dial`() {
        val source = File("src/main/java/com/swonal/kiosk/ui/views/WorkoutColumnLayout.kt").readText()
        val folding = Regex("""YIELDING_ROWS = intArrayOf\(([^)]*)\)""").find(source)!!.groupValues[1]
            .split(",").map { it.trim().removePrefix("R.id.") }
        val rows = byId("mainColumn")!!.children().map { it.id() }
        folding.forEach { id ->
            assertTrue(id in rows, "$id is not a row of the main column, so it can't fold")
            assertTrue("Banner" !in id, "$id is a warning")
            val spine = (byId(id)!!.descendantIds() + id).filter { it in WorkoutCard.SAFETY_SPINE_VIEWS }
            assertTrue(spine.isEmpty(), "folding $id would hide $spine")
        }
    }

    @Test
    fun `the speaker button is a 48dp touch target that keeps the top bar's height`() {
        val btn = byId("btnAudioControls") ?: error("no btnAudioControls")
        fun dp(attr: String): Int = btn.getAttribute(attr).ifEmpty { "0dp" }.removeSuffix("dp").toInt()
        assertTrue(dp("android:layout_width") >= 48, "speaker button narrower than 48dp")
        assertTrue(dp("android:layout_height") >= 48, "speaker button shorter than 48dp")
        // The other top-bar buttons are 40dp tall: the extra height must not grow the bar.
        val footprint = dp("android:layout_height") + dp("android:layout_marginTop") + dp("android:layout_marginBottom")
        assertTrue(footprint <= 40, "speaker button makes the top bar taller ($footprint dp)")
    }

    @Test
    fun `optional cards sit outside the safety spine`() {
        // A card's views must not contain a spine view, or hiding the card would hide it too.
        WorkoutCard.values().forEach { card ->
            card.views.forEach { viewId ->
                val el = byId(viewId)!!
                val inside = el.getElementsByTagName("*").let { nodes ->
                    (0 until nodes.length).map { (nodes.item(it) as Element).id() }
                }.filter { it in WorkoutCard.SAFETY_SPINE_VIEWS }
                assertTrue(inside.isEmpty(), "${card.wire} ($viewId) contains $inside")
            }
        }
    }
}
