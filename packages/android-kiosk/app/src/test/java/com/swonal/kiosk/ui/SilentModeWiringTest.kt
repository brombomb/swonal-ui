package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Silent Mode's wiring in the app, the kiosk screen and the dialogs, read from source (no Robolectric here): the
 * hold follows [com.swonal.kiosk.net.KioskUiState.silentModeActive] app-wide, both volume bars lock while it is on,
 * and volume keys are kept from the system while held.
 */
class SilentModeWiringTest {

    private fun source(path: String): String =
        File("src/main/java/com/swonal/kiosk/$path").readText().replace("\r\n", "\n")

    private val app = source("SwonalApp.kt")
    private val main = source("ui/MainActivity.kt")
    private val picker = source("ui/dialogs/MusicPickerDialog.kt")
    private val dialogs = source("ui/dialogs/DialogUiHelper.kt")

    /** [text] from [start] up to the next member at the same indent (or the end of the file). */
    private fun member(text: String, start: String): String {
        val from = text.indexOf(start)
        assertTrue(from >= 0, "missing: $start")
        val next = Regex("\n    (private |internal |override |public )?(fun|val|var) ").find(text, from + start.length)
        return text.substring(from, next?.range?.first ?: text.length)
    }

    @Test
    fun `the hold follows the kiosk state app-wide, not under an activity's lifecycle`() {
        assertTrue(app.contains("private val appScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }"))
        val create = member(app, "override fun onCreate()")
        val restore = create.indexOf(".apply { restore() }")
        val repository = create.indexOf("repository = SwonalRepository(")
        val follow = create.indexOf("appScope.followSilentMode(repository.uiStateFlow) { deviceVolume.setSilentHold(it) }")
        assertTrue(restore in 0 until repository && repository < follow, "after restore() and the repository")
        assertTrue(create.indexOf("if (!isMainProcess())") in 0 until follow, "main process only")
        // And a raise from anywhere the kiosk can't intercept is undone while held.
        val undo = create.indexOf("undoVolumeRaisesWhileHeld(deviceVolume)")
        assertTrue(follow in 0 until undo, "after the hold starts following, main process only")
        // Nothing lifecycle-bound drives it: a STARTED collector would stop while another screen is in front.
        assertFalse(main.contains("setSilentHold"), "MainActivity doesn't drive the hold")
        assertFalse(main.contains("silentModeActive"))
    }

    @Test
    fun `the kiosk screen labels and locks the volume bar while held`() {
        val render = member(main, "private fun renderDeviceVolume(")
        assertTrue(render.contains("if (state.silentHold) \"SILENT\" else \"DEVICE\""))
        assertTrue(render.contains("binding.deviceVolumeSeek.isEnabled = !state.silentHold"))
    }

    @Test
    fun `tapping the speaker icon while held says where to turn it off and doesn't toggle`() {
        val click = main.substring(main.indexOf("binding.btnDeviceMute.setOnClickListener"))
        val held = click.indexOf("if (app.deviceVolume.state.value.silentHold)")
        val notice = click.indexOf("SilentModeNotice.show(this)")
        val toggle = click.indexOf("app.deviceVolume.toggleMute()")
        assertTrue(held in 0 until notice && notice < toggle, "the notice returns before the toggle")
    }

    @Test
    fun `volume keys never reach the system while held, on the kiosk screen or in a dialog`() {
        for ((name, text) in listOf("MainActivity" to main, "BaseSwonalDialog" to dialogs)) {
            val keys = member(text, "override fun dispatchKeyEvent(event: KeyEvent)")
            val held = keys.indexOf("silentHold")
            val consumed = keys.indexOf("return true", held)
            val sup = keys.indexOf("super.dispatchKeyEvent(event)")
            assertTrue(held in 0 until consumed && consumed < sup, "$name consumes the key before super")
        }
        // A consumed key still counts as activity on the kiosk screen (the dialog notes it before the check).
        val keys = member(main, "override fun dispatchKeyEvent(event: KeyEvent)")
        val held = keys.indexOf("silentHold")
        assertTrue(keys.indexOf("onUserInteraction()", held) in held until keys.indexOf("return true", held))
    }

    @Test
    fun `the music dialog's device volume bar locks while held, collected only while started`() {
        val create = member(picker, "override fun onCreateView(")
        // Its own STARTED block, after the one that renders the body.
        val bodyCollector = create.indexOf(".map { st ->")
        val started = create.indexOf("repeatOnLifecycle(Lifecycle.State.STARTED)", bodyCollector)
        val lockCollector = create.indexOf(".map { it.silentHold }")
        assertTrue(bodyCollector in 0 until started && started < lockCollector, "inside a STARTED block")
        val lock = member(picker, "private fun applyDeviceVolumeLock()")
        assertTrue(lock.contains("seek.isEnabled = !held"))
    }
}
