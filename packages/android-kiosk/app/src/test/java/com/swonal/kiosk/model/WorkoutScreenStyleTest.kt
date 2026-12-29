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
}
