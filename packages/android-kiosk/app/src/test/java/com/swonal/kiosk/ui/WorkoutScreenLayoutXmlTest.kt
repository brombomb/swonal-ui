package com.swonal.kiosk.ui

import com.swonal.kiosk.model.WorkoutCard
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
        assertEquals("LinearLayout", main.tagName)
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
