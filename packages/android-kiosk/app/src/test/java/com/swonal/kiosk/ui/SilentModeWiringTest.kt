package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Silent Mode's wiring in the kiosk screen and the music dialog, read from source (no Robolectric here): the
 * hold follows [com.swonal.kiosk.net.KioskUiState.silentModeActive] through a lifecycle-aware collector, and
 * both volume bars lock while it is on.
 */
class SilentModeWiringTest {

    private fun source(path: String): String =
        File("src/main/java/com/swonal/kiosk/$path").readText().replace("\r\n", "\n")

    private val main = source("ui/MainActivity.kt")
    private val picker = source("ui/dialogs/MusicPickerDialog.kt")

    @Test
    fun `the kiosk screen holds the volume while Silent Mode is active, collected only while started`() {
        val observe = main.substring(main.indexOf("private fun observeStateFlows()"))
        val started = observe.indexOf("repeatOnLifecycle(Lifecycle.State.STARTED)")
        val collector = observe.indexOf(".map { it.silentModeActive }")
        assertTrue(started in 0 until collector, "inside the STARTED block")
        val hold = observe.indexOf(".collect { app.deviceVolume.setSilentHold(it) }")
        assertTrue(observe.indexOf(".distinctUntilChanged()", collector) in collector until hold, "only on a change")
    }

    @Test
    fun `the kiosk screen labels and locks the volume bar while held`() {
        val render = main.substring(main.indexOf("private fun renderDeviceVolume("))
        assertTrue(render.contains("if (state.silentHold) \"SILENT\" else \"DEVICE\""))
        assertTrue(render.contains("binding.deviceVolumeSeek.isEnabled = !state.silentHold"))
    }

    @Test
    fun `tapping the speaker icon while held says where to turn it off and doesn't toggle`() {
        val click = main.substring(main.indexOf("binding.btnDeviceMute.setOnClickListener"))
        val held = click.indexOf("if (app.deviceVolume.state.value.silentHold)")
        val toast = click.indexOf("SilentMode.LOCKED_MESSAGE")
        val toggle = click.indexOf("app.deviceVolume.toggleMute()")
        assertTrue(held in 0 until toast && toast < toggle, "the toast returns before the toggle")
    }

    @Test
    fun `the music dialog's device volume bar locks while held`() {
        assertTrue(picker.contains(".map { it.silentHold }"))
        val lock = picker.substring(picker.indexOf("private fun applyDeviceVolumeLock()"))
        assertTrue(lock.contains("seek.isEnabled = !held"))
    }
}
