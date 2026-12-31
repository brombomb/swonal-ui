package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The dial's side note asks for a switch, so it goes as soon as either telemetry source reads the weight on. */
class SideNoteWiringTest {
    private val main = listOf("src/main/java", "app/src/main/java").map { File("$it/com/swonal/kiosk/ui/MainActivity.kt") }
        .first { it.exists() }.readText()

    @Test
    fun `the note is held back while either source shows the weight on`() {
        val render = main.substringAfter("private fun renderSideCue()").substringBefore("\n    }\n")
        assertTrue("sideCueEngaged = app.repository.isWeightCurrentlyEngaged()" in render)
        assertTrue(".takeUnless { sideCueEngaged }" in render)
    }

    @Test
    fun `both telemetry collectors look again`() {
        val recheck = "if (repo.isWeightCurrentlyEngaged() != sideCueEngaged) renderSideCue()"
        for (collector in listOf("repo.telemetryFlow.collect { frame ->", "repo.localDaemon.localTelemetry.collect { frame ->")) {
            assertTrue(recheck in main.substringAfter(collector).substringBefore("lastObservedWeightEngaged = engagedNow"), collector)
        }
        assertEquals(3, main.split(recheck).size)
    }
}
