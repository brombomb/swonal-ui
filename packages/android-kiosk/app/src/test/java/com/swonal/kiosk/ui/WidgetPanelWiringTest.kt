package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Unit tests can't construct an Activity, so this guards the source for how panels are wired into it. */
class WidgetPanelWiringTest {

    private fun source(path: String) = File("src/main/java/com/swonal/kiosk/$path").readText()
    private val activity = source("ui/MainActivity.kt")
    private val host = source("ui/WidgetPanel.kt")

    private fun function(text: String, signature: String) = text.substringAfter(signature, "").substringBefore("\n    }")

    @Test
    fun `SAFETY panels keep clear of the weight control and every warning, and of what takes the whole screen`() {
        val keepClear = activity.substringAfter("panelHost = PanelHost(").substringAfter("keepClear = listOf(").substringBefore("),")
        listOf(
            "queuedWorkoutBanner", "safetyCutoutBanner", "motorUnreachableBanner", "bootMotorNoticeBanner", "startPointBanner",
            "centerLoadStage", "loadDialView", "mediaStageOverlay", "authLockScrim"
        ).forEach { assertTrue("binding.$it" in keepClear, "a panel may cover $it") }
        // Looked at before every frame, so a warning that appears moves or closes an open panel.
        assertTrue("root.viewTreeObserver.addOnPreDrawListener(watcher)" in host)
        assertTrue("keepClear = keepClear.filter { it.isShown && it.height > 0 }" in host)
    }

    @Test
    fun `SAFETY a panel that changes size takes no touches until it has its new size and place`() {
        val resize = function(host, "private fun place()").substringAfter("if (card.layoutParams.height != spot.height").substringBefore("\n        }")
        assertTrue("card.visibility = View.INVISIBLE" in resize)
        assertTrue("return false" in resize)
        // Moved only once the size is right, and shown only after that.
        val after = function(host, "private fun place()").substringAfter("if (card.layoutParams.height != spot.height")
        assertTrue(after.indexOf("card.requestLayout()") in 0 until after.indexOf("card.translationY = spot.top.toFloat()"))
        assertTrue(after.indexOf("card.translationY = spot.top.toFloat()") < after.indexOf("card.visibility = View.VISIBLE"))
    }

    @Test
    fun `SAFETY a touch outside an open panel reaches the screen unchanged`() {
        val touch = function(activity, "override fun dispatchTouchEvent(")
        assertTrue("if (ev.actionMasked == MotionEvent.ACTION_DOWN) panelHost?.onTouchDown(ev.rawX, ev.rawY)" in touch)
        assertTrue(touch.trimEnd().endsWith("return super.dispatchTouchEvent(ev)"))
        assertFalse("return true" in touch)
        // In the activity's own window, so that every touch goes through the function above.
        assertFalse("PopupWindow(" in host)
    }

    @Test
    fun `Back, a dialog, the lock and leaving the kiosk close a panel, and only one of it and the volume popup is open`() {
        assertTrue("if (panelHost?.close() == true) return" in activity)
        assertTrue("else panelHost?.close()" in function(activity, "override fun onWindowFocusChanged("))
        assertTrue("panelHost?.close()" in function(activity, "private fun showDialogOnce("))
        assertTrue("panelHost?.close()" in function(activity, "override fun onStop()"))
        assertTrue("panelHost?.close()" in activity.substringAfter("if (ui.authRequired) {\n            profileMenu?.dismiss()").substringBefore("} else {"))
        assertTrue("beforeOpen = { audioPopup?.dismiss() }" in activity)
        assertTrue("panelHost?.isOpen == true" in function(activity, "private fun rebuildForScreenLayout()"))
    }

    @Test
    fun `a panel the lifter hid everything of has no button, and its room stays`() {
        val dock = function(activity, "private fun renderMusicDock(")
        assertTrue("panelHost?.hide(WorkoutCard.values().filter { if (it == WorkoutCard.AUDIO) !showRow else shownLayout.isHidden(it) }.toSet())" in dock)
        assertTrue("if (shown) View.VISIBLE else View.INVISIBLE" in function(host, "fun hide("))
    }

    @Test
    fun `the buttons follow the mode and attachment the screen shows, and the theme`() {
        assertTrue("panelHost?.showMode(norm)" in function(activity, "private fun renderDynamicModeButtonsIfChanged("))
        assertTrue("panelHost?.showAccessory(norm)" in function(activity, "private fun renderAccessoryButtonsIfChanged("))
        assertTrue("panelHost?.applyPalette(p)" in function(activity, "private fun applyPaletteToAllViews("))
    }

    @Test
    fun `a panel moves the views the rows would, and sends nothing to the motor`() {
        val builder = function(source("ui/WorkoutScreenBuilder.kt"), "private fun panel(")
        assertTrue("unit(item.widget, fullWidth = true, version = item.version.id, inPanel = true)" in builder)
        listOf("repo", "setOnClickListener").forEach {
            assertFalse(it in builder)
        }
        assertFalse("repo" in host.lowercase().replace("report", ""))
    }

    @Test
    fun `graphs a layout leaves out stay hidden, so they aren't drawn on every frame`() {
        val graphs = source("ui/WorkoutScreenBuilder.kt").substringAfter("LayoutWidget.ARM_GRAPHS -> {").substringBefore("LayoutWidget.HEART_RATE ->")
        assertTrue("binding.armGraphs.visibility = if (widget in plan.omitted) View.GONE else View.VISIBLE" in graphs)
        assertTrue("if (binding.armGraphs.visibility != View.VISIBLE) return" in function(source("ui/MainActivity.kt"), "private fun updateArmGraphs("))
    }

    @Test
    fun `a card is placed from the left, as its place is counted, in every language`() {
        assertTrue("FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT)" in host)
        assertTrue("card.translationX = spot.left.toFloat()" in host)
    }

    @Test
    fun `the Today and Free Lift side buttons go together wherever the navigate row is, in a panel too`() {
        val navigate = source("ui/WorkoutScreenBuilder.kt").substringAfter("LayoutWidget.NAVIGATE -> {").substringBefore("LayoutWidget.DEMO -> {")
        assertTrue("addView(today," in navigate && "addView(side," in navigate)
        val placed = Regex("""slot\.addView\((\w+),""").findAll(navigate).map { it.groupValues[1] }.toList()
        assertEquals(listOf("buttons", "buttons", "buttons"), placed)
    }
}
