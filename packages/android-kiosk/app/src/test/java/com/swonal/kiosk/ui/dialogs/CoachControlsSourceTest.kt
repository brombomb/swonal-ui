package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Unit tests can't inflate the kiosk's views, so these guard the source. */
class CoachControlsSourceTest {

    private fun source(path: String) = File("src/main", path).readText().replace("\r\n", "\n")

    @Test
    fun `settings save the coach through the repository, so the coach row follows without a restart`() {
        val dialog = source("java/com/swonal/kiosk/ui/dialogs/AppSettingsDialog.kt")
        assertTrue("repo.saveCoachConfig(" in dialog, "Settings don't save the coach through the repository")
        assertFalse("localAiCoach.setConfig(" in dialog, "Settings save the coach around the repository")
    }

    @Test
    fun `the Sound Mute button has a name for screen readers`() {
        val layout = source("res/layout/activity_kiosk.xml")
        val start = layout.indexOf("android:id=\"@+id/btnMuteChimes\"")
        assertTrue(start >= 0)
        val tag = layout.substring(start, layout.indexOf('>', start))
        assertTrue("android:contentDescription=\"Sound Mute\"" in tag, tag)
    }
}
