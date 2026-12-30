package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class WorkoutScreenStyleTest {

    private val quiet = RebuildConditions(
        weightConfirmedOff = true, setOpen = false, autoCompleteRunning = false,
        screenCovered = false, motorWorkRunning = false, voiceListening = false
    )

    private fun asset(path: String) = File("src/main/assets/$path").readText()

    @Test
    fun `unset and unknown ids are the standard screen`() {
        listOf(null, "", "FLOW", "classic", "../flow").forEach {
            assertEquals(WorkoutScreenStyle.STANDARD, WorkoutScreenStyle.of(it), "for $it")
        }
        WorkoutScreenStyle.ALL.forEach { assertEquals(it, WorkoutScreenStyle.of(it.id)) }
    }

    @Test
    fun `the setting goes through the built-in layouts, standard first`() {
        assertEquals(listOf("standard", "flow"), WorkoutScreenStyle.ALL.map { it.id })
        assertEquals("flow", WorkoutScreenStyle.after("standard").id)
        assertEquals("standard", WorkoutScreenStyle.after("flow").id)
        assertEquals("flow", WorkoutScreenStyle.after("unknown").id)
    }

    @Test
    fun `the list is every layout file, each under its own id and name`() {
        assertEquals(
            File("src/main/assets/layouts").listFiles()!!.map { "layouts/${it.name}" }.sorted(),
            WorkoutScreenStyle.ALL.map { it.asset }.sorted()
        )
        WorkoutScreenStyle.ALL.forEach { assertTrue("\"id\": \"${it.id}\"" in asset(it.asset), it.id) }
        assertEquals(listOf("Standard", "Flow"), WorkoutScreenStyle.ALL.map { it.name(::asset) })
    }

    @Test
    fun `a file that can't be read is called by its id`() {
        val flow = WorkoutScreenStyle.of("flow")
        assertEquals("flow", flow.name { throw java.io.IOException("gone") })
        assertEquals("flow", flow.name { "not json" })
    }

    @Test
    fun `the screen is rebuilt only when nothing would be interrupted`() {
        assertTrue(quiet.allowsRebuild)
        listOf(
            quiet.copy(weightConfirmedOff = false), quiet.copy(setOpen = true), quiet.copy(autoCompleteRunning = true),
            quiet.copy(screenCovered = true), quiet.copy(motorWorkRunning = true), quiet.copy(voiceListening = true)
        ).forEach { assertFalse(it.allowsRebuild, "$it") }
    }

    private val quietMs = RebuildQuietTime.QUIET_MS

    @Test
    fun `a rebuild waits until it has been allowed for the whole quiet time`() {
        val wait = RebuildQuietTime()
        fun poll(nowMs: Long, allowed: Boolean = true) = wait.isOver(allowed, touching = false, lastTouchMs = 0, nowMs = nowMs)
        assertFalse(poll(100_000))
        assertFalse(poll(100_000 + quietMs - 1))
        assertFalse(poll(100_000 + quietMs, allowed = false), "the weight came on")
        assertFalse(poll(100_001 + quietMs), "allowed again: from the start")
        assertFalse(poll(100_000 + 2 * quietMs))
        assertTrue(poll(100_001 + 2 * quietMs))
    }

    @Test
    fun `a touch starts the quiet time again, and a finger held still blocks it`() {
        val wait = RebuildQuietTime()
        assertFalse(wait.isOver(true, touching = false, lastTouchMs = 0, nowMs = 100_000))
        assertFalse(wait.isOver(true, touching = false, lastTouchMs = 102_000, nowMs = 100_000 + quietMs), "touched since")
        assertTrue(wait.isOver(true, touching = false, lastTouchMs = 102_000, nowMs = 102_000 + quietMs))
        assertFalse(wait.isOver(true, touching = true, lastTouchMs = 102_000, nowMs = 200_000), "still dragging")
        assertFalse(wait.isOver(true, touching = false, lastTouchMs = 200_100, nowMs = 200_100), "just let go")
        assertTrue(wait.isOver(true, touching = false, lastTouchMs = 200_100, nowMs = 200_100 + quietMs))
    }

    @Test
    fun `a reset starts the quiet wait over`() {
        val wait = RebuildQuietTime()
        assertFalse(wait.isOver(allowed = true, touching = false, lastTouchMs = 0L, nowMs = 1_000L))
        wait.reset()
        assertFalse(wait.isOver(allowed = true, touching = false, lastTouchMs = 0L, nowMs = 1_000L + RebuildQuietTime.QUIET_MS))
    }
}
