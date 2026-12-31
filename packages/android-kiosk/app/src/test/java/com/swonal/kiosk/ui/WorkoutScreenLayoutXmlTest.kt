package com.swonal.kiosk.ui

import com.swonal.kiosk.R
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.ui.views.WorkoutColumnLayout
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
    fun `trainer camera stays a floating panel below the media stage and privacy scrim`() {
        val include = byId("trainerCameraPanel") ?: error("no trainer camera panel")
        assertEquals("include", include.tagName)
        assertEquals("@layout/trainer_camera_panel", include.getAttribute("layout"))
        val layers = root.children().map { it.id() }
        assertEquals(listOf("backdropView", "mainColumn", "trainerCameraPanel", "mediaStageOverlay", "authLockScrim"), layers)
        val panel = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/layout/trainer_camera_panel.xml")).documentElement
        assertEquals("LinearLayout", panel.tagName)
        assertEquals("trainerCameraPanel", panel.id())
        assertEquals("vertical", panel.getAttribute("android:orientation"))
        assertEquals("280dp", panel.getAttribute("android:layout_width"))
        assertEquals("wrap_content", panel.getAttribute("android:layout_height"))
        assertEquals("gone", panel.getAttribute("android:visibility"))
        listOf("android:layout_width", "android:layout_height", "android:visibility").forEach { attr ->
            assertEquals(panel.getAttribute(attr), include.getAttribute(attr))
        }
        assertEquals(listOf("", "trainerCameraVideo", "trainerCameraMetrics"), panel.children().map { it.id() })
        val ids = panel.descendantIds()
        listOf("trainerCameraDragHandle", "trainerCameraLive", "trainerCameraImage", "trainerCameraReps",
            "trainerCameraTiming", "trainerCameraJoint", "trainerCameraCue").forEach { assertTrue(it in ids) }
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
    fun `the attachments read bar, handles, rope, straps`() {
        val row = byId("btnAccBar")!!.parentNode as Element
        assertEquals(listOf("btnAccBar", "btnAccHandles", "btnAccRope", "btnAccStraps"), row.children().map { it.id() })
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
                "queuedWorkoutBanner", "programStrip", "exerciseSetupStage", "routineProgressStrip", "setControlDeck",
                "telemetrySlot",
                "centerLoadStage", "footerRow", "musicDock"
            ),
            order.dropWhile { it != "queuedWorkoutBanner" }
        )
        val cards = byId("exerciseSetupStage")!!.children().first()
        assertEquals(listOf("exerciseHeaderCard", "setupCard"), cards.children().map { it.id() })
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
    fun `the rest timer takes the telemetry strip's place, never the dial's`() {
        val slot = byId("telemetrySlot")!!
        assertEquals("FrameLayout", slot.tagName)
        assertEquals(listOf("telemetryStrip", "restTimerOverlay"), slot.children().map { it.id() })
        assertTrue("restTimerOverlay" !in byId("centerLoadStage")!!.descendantIds(), "the timer is over the load stage")
        // The slot always keeps the timer's height, so a rest never moves the dial, strip or no strip
        assertEquals("@dimen/kiosk_rest_timer_height", slot.getAttribute("android:minHeight"))
        val timer = byId("restTimerOverlay")!!
        assertEquals("horizontal", timer.getAttribute("android:orientation"))
        fun Element.dp(attr: String): Float = getAttribute("android:$attr").removeSuffix("dp").toFloatOrNull() ?: 0f
        listOf("tvRestCountdown", "btnRestAdd15", "btnRestSkip").forEach {
            assertEquals(48f, byId(it)!!.dp("layout_height"), "$it is a 48dp target")
        }
        val dimens = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/dimens.xml"))
            .getElementsByTagName("dimen").let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
        val height = dimens.first { it.getAttribute("name") == "kiosk_rest_timer_height" }.textContent.removeSuffix("dp").toFloat()
        assertTrue(48f + 2 * timer.dp("paddingVertical") <= height, "the timer's row does not fit in $height dp")
    }

    @Test
    fun `warnings float over the exercise and setup cards, never the reps or the dial`() {
        val stage = byId("exerciseSetupStage")!!
        assertEquals("FrameLayout", stage.tagName)
        // Last, so it is drawn on top. The stage wraps both, so the warnings can't stick out over the rows below.
        val stack = stage.children().last()
        assertEquals("warningStack", stack.id())
        listOf(stage, stack).forEach { assertEquals("wrap_content", it.getAttribute("android:layout_height")) }
        assertEquals("true", stack.getAttribute("android:clickable"), "a tap on a warning would reach a button under it")
        assertEquals(
            listOf("safetyCutoutBanner", "motorUnreachableBanner", "bootMotorNoticeBanner", "startPointBanner"),
            stack.children().map { it.id() }
        )
        // Their fills are see-through, so each one needs the opaque surface behind it
        val activity = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
        stack.children().forEach {
            assertTrue("binding.${it.id()}.background = overCards(" in activity, "the cards show through ${it.id()}")
        }
        // Every other banner is a row of its own, and only a queued workout is one
        assertEquals(listOf("queuedWorkoutBanner"), byId("mainColumn")!!.children().map { it.id() }.filter { "Banner" in it })
        val under = stage.descendantIds()
        listOf("setControlDeck", "centerLoadStage", "loadDialView", "restTimerOverlay").forEach {
            assertTrue(it !in under, "a warning could cover $it")
        }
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
            // The telemetry slot keeps a running rest timer's height when it folds (foldedHeight)
            val kept = if (id == "telemetrySlot") setOf("restTimerOverlay") else emptySet()
            val spine = (byId(id)!!.descendantIds() + id - kept).filter { it in WorkoutCard.SAFETY_SPINE_VIEWS }
            assertTrue(spine.isEmpty(), "folding $id would hide $spine")
        }
    }

    @Test
    fun `the routine progress card gives up its height before any other row`() {
        assertEquals(R.id.routineProgressStrip, WorkoutColumnLayout.YIELDING_ROWS.first())
    }

    @Test
    fun `hiding routine progress leaves it gone, and the render follows the lifter's layout`() {
        // Gone in the layout: Free Lift and a hidden card take no height and no margin
        assertEquals("gone", byId("routineProgressStrip")!!.getAttribute("android:visibility"))
        val render = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
            .substringAfter("private fun renderRoutineProgress(").substringBefore("\n    }")
        assertTrue("shownLayout.modeOf(WorkoutCard.PROGRESS)" in render, "the card ignores the weight-off gated layout")
        assertTrue("mode == CardMode.HIDDEN" in render)
    }

    @Test
    fun `the header gets the side whether the progress card shows or not`() {
        val main = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
        val card = main.substringAfter("private fun renderRoutineProgress(").substringBefore("\n    }")
        assertTrue("if (progress == null || mode == CardMode.HIDDEN) {" in card)
        assertTrue("return progress?.side" in card, "a hidden card must still tell the header the side")
        assertTrue("val sideStatus = renderRoutineProgress(ui)" in main)
        assertTrue("binding.tvSidesTag.text = sideStatus?.tag ?: sidesTag" in main)
        assertTrue("PerSide.SIDE_1_DONE_SHORT" in main)
    }

    @Test
    fun `the switch instruction is drawn inside the progress card, whose height stays the same`() {
        val view = File("src/main/java/com/swonal/kiosk/ui/views/RoutineProgressStripView.kt").readText()
        assertEquals(2, Regex("""drawBanner\(canvas,""").findAll(view).count(), "full and compact card")
        val height = view.substringAfter("val preferredHeightPx").substringBefore(".toInt()")
        assertTrue("side" !in height && "progress" !in height, height)
    }

    @Test
    fun `routine progress draws on the card in the accent's ink shade, with text that fits its fixed height`() {
        val view = File("src/main/java/com/swonal/kiosk/ui/views/RoutineProgressStripView.kt").readText()
        // The raw accent only fills the current move's tint, and the switch banner and the logged disc,
        // which have their own text and tick color
        assertEquals(
            listOf(
                "fillPaint.color = p.accentPrimary",
                "fillPaint.color = ColorMath.withAlpha(p.accentPrimary, if (p.isDark) 0.16f else 0.12f)",
                "fillPaint.color = p.accentPrimary"
            ),
            view.lines().map { it.trim() }.filter { "p.accentPrimary" in it }
        )
        assertTrue("strokePaint.color = p.accentTextColor" in view)
        assertTrue("COMPLEX_UNIT_SP" !in view, "sp text grows past the card's dp rows")
    }

    @Test
    fun `the dial is measured again before the first pass, never read from a cached size`() {
        // Android may answer the load stage's height from its measure cache and leave the dial's size from an
        // earlier pass: the program strip then flickered in and out, over a squeezed dial, as the cables moved.
        val source = File("src/main/java/com/swonal/kiosk/ui/views/WorkoutColumnLayout.kt").readText()
        val onMeasure = source.substringAfter("override fun onMeasure(").substringBefore("\n    }")
        val forced = onMeasure.indexOf("forceDialMeasure()")
        assertTrue(forced in 0 until onMeasure.indexOf("super.onMeasure("), "the dial isn't forced to measure again")
        val force = source.substringAfter("private fun forceDialMeasure()").substringBefore("\n    }")
        assertTrue("var view = dial" in force && "view !== this" in force && "view.forceLayout()" in force,
            "every view from the dial up to the column must be measured again")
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
    fun `the heart rate button is off by default, follows the lifter's name and has a fixed size`() {
        val btn = byId("btnHeartRateTop") ?: error("no btnHeartRateTop")
        val group = btn.parentNode as Element
        assertEquals("topStatusBar", (group.parentNode as Element).id())
        val inGroup = (0 until group.childNodes.length).mapNotNull { (group.childNodes.item(it) as? Element)?.id() }
        assertEquals(listOf("profilePillsScroll", "btnHeartRateTop"), inGroup)
        // The chips give way, never the button
        assertEquals("true", byId("profilePillsScroll")!!.getAttribute("app:layout_constrainedWidth"))
        assertEquals("gone", btn.getAttribute("android:visibility"))
        fun dp(attr: String): Int = btn.getAttribute("android:$attr").ifEmpty { "0dp" }.removeSuffix("dp").toInt()
        // 14 monospace characters at 17dp and smaller, and the bar keeps its height
        assertTrue(dp("layout_width") >= 148)
        assertEquals(40, dp("layout_height"))
        // dp, not sp: the box is fixed, so a larger system font must not grow the text
        assertTrue(btn.getAttribute("android:textSize").endsWith("dp"))
        assertEquals("200dp", byId("tvPartnerLabel")!!.getAttribute("android:maxWidth"))
    }

    @Test
    fun `the heart rate button opens what the row opens and follows the layout`() {
        val activity = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
        assertTrue("binding.btnHeartRatePill.setOnClickListener(openHeartRate)" in activity)
        assertTrue("binding.btnHeartRateTop.setOnClickListener(openHeartRate)" in activity)
        val click = activity.substringAfter("val openHeartRate").substringBefore("binding.btnHeartRatePill.setOnClickListener")
        // With the weight on it stops there: the dialog must not open over the workout.
        val engaged = click.substringAfter("isWeightCurrentlyEngaged()", "").substringBefore("HeartRateDialog")
        assertTrue("return@OnClickListener" in engaged)
        val apply = activity.substringAfter("private fun applyWorkoutLayout(").substringBefore("\n    }")
        assertTrue("btnHeartRatePill.visibility = if (heartRate == CardMode.SHOWN) View.VISIBLE else View.GONE" in apply)
        assertTrue("btnHeartRateTop.visibility = if (heartRate == CardMode.BUTTON) View.VISIBLE else View.GONE" in apply)
        // Room for it: Phone goes icon-only (and keeps a spoken name)
        assertTrue("tvCompanionQr.visibility = if (heartButton) View.GONE else View.VISIBLE" in apply)
        assertEquals("Phone", byId("btnCompanionQr")!!.getAttribute("android:contentDescription"))
    }

    @Test
    fun `the Free Lift side tag's padding is one API 23 reads`() {
        val tag = File("src/main/res/layout/activity_kiosk.xml").readText()
            .substringAfter("android:id=\"@+id/btnFreeLiftSide\"").substringBefore("/>")
        // paddingHorizontal is API 26; Android 6 ignores it
        assertTrue("android:paddingStart=" in tag && "android:paddingEnd=" in tag, tag)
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
