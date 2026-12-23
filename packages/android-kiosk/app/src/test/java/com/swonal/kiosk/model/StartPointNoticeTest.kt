package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The "start point moved" notice: when it shows, and that it can't get in the way (issue #300). */
class StartPointNoticeTest {

    private val moved = TelemetryFrame(weightEnabled = true, motorState = "ACTIVE_WEIGHT_ON", startPointMoved = true)

    private fun shown(frame: TelemetryFrame, motorUnreachable: Boolean = false) =
        StartPointNotice.isShown(frame, motorUnreachable)

    private fun frameOf(json: String): TelemetryFrame =
        (WsMessageParser.parse(json) as WsInboundMessage.Telemetry).frame

    @Test
    fun `it shows only on a live frame with the weight on`() {
        assertTrue(shown(moved))
        assertFalse(shown(moved.copy(startPointMoved = false)))
        assertFalse(shown(moved.copy(weightEnabled = false)))
        assertFalse(shown(moved.copy(snapshot = true)))
        assertFalse(shown(moved, motorUnreachable = true))
    }

    @Test
    fun `a motor fault or a lost link has the screen to itself`() {
        assertFalse(shown(moved.copy(motorState = "FAULT")))
        assertFalse(shown(moved.copy(linkLost = true)))
    }

    @Test
    fun `it follows the daemon's frame, and an older daemon never shows it`() {
        assertTrue(shown(frameOf("""{"type":"telemetry","weight_enabled":true,"start_point_moved":true}""")))
        assertFalse(shown(frameOf("""{"type":"telemetry","weight_enabled":true,"start_point_moved":false}""")))
        assertFalse(shown(frameOf("""{"type":"telemetry","weight_enabled":true}""")))
    }

    @Test
    fun `the daemon's event is no safety event`() {
        // Parsed as Unknown, which is ignored, also by kiosks from before it: no cutout banner, no beep.
        val event = """{"type":"motor_notice","notice":"START_POINT_MOVED","active":true,"timestamp":1.0}"""
        assertEquals(WsInboundMessage.Unknown("motor_notice"), WsMessageParser.parse(event))
    }

    @Test
    fun `the jump as the daemon sends it is no rep velocity`() {
        val vbt = VbtTracker()
        fun frame(position: Double, velocity: Double): VbtMetrics {
            Thread.sleep(20) // the tracker derives velocity from the time between frames
            return vbt.update(
                moved.copy(
                    leftCable = CableData(position, velocity), rightCable = CableData(position, velocity)
                )
            )
        }
        repeat(3) { frame(209.0, 0.0) }
        assertEquals(0.0, frame(0.4, 0.1).peakSetVelocityCmSec)
        assertEquals(0.0, frame(0.4, 0.1).peakSetVelocityCmSec)
    }

    @Test
    fun `the banner sits above the load stage and has nothing to tap`() {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/layout/activity_kiosk.xml")).documentElement
        val all = root.getElementsByTagName("*").let { n -> (0 until n.length).map { n.item(it) as Element } }
        fun Element.id() = getAttribute("android:id").substringAfter("@+id/")
        val banner = all.single { it.id() == "startPointBanner" }
        val stack = banner.parentNode as Element
        assertEquals("warningStack", stack.id())
        val main = all.single { it.id() == "mainColumn" }
        val column = (0 until main.childNodes.length).mapNotNull { main.childNodes.item(it) as? Element }.map { it.id() }
        val stackHost = stack.parentNode as Element
        assertTrue(column.indexOf(stackHost.id()) < column.indexOf("centerLoadStage"))
        val inside = banner.getElementsByTagName("*").let { n -> (0 until n.length).map { n.item(it) as Element } }
        assertTrue((inside + banner).none { it.getAttribute("android:clickable") == "true" })
        assertEquals("gone", banner.getAttribute("android:visibility"))
    }
}
