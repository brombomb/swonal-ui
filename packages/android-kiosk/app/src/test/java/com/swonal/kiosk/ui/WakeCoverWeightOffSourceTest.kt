package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't construct a View (no Robolectric), so this guards the source of the "Waking the motor…" cover:
 * it swallows touches, so it carries its own WEIGHT OFF, shown with the message and not on the dark sleep screen.
 */
class WakeCoverWeightOffSourceTest {

    private val source = File("src/main/java/com/swonal/kiosk/ui/ScreenSleepController.kt").readText()
    private val cover = source.substring(source.indexOf("private class ScreenBlankOverlay("))

    @Test
    fun `the waking cover has a large labelled WEIGHT OFF`() {
        assertTrue(cover.contains("text = \"WEIGHT OFF\""), cover)
        assertTrue(cover.contains("contentDescription = \"Weight off\""), cover)
        assertTrue(cover.contains("setOnClickListener { onWeightOff() }"), cover)
        assertTrue(cover.contains("dp(96)"), cover)
    }

    @Test
    fun `it sends WEIGHT OFF with no check of state, apart from the cover's own tap`() {
        assertTrue(source.contains("onWeightOff = { app.repository.disableWeight(reportIfUnanswered = true) }"), source)
        val tap = cover.substring(cover.indexOf("setOnTouchListener { _, ev ->"), cover.indexOf("setContentView(root)"))
        assertFalse(tap.contains("onWeightOff"), tap)
    }

    @Test
    fun `it is hidden until the cover shows a message, and stays with it`() {
        val message = cover.substring(cover.indexOf("fun showMessage("), cover.indexOf("init {"))
        assertTrue(message.contains("weightOffBase.visibility = View.VISIBLE"), message)
        assertFalse(cover.contains("weightOffBase.visibility = View.GONE"), cover)
        val button = cover.substring(cover.indexOf("private val weightOffBase"), cover.indexOf("fun showMessage("))
        assertTrue(button.contains("visibility = View.GONE"), button)
    }
}
