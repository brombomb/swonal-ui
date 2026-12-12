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
    fun `an Apply tap applies the suggestion its button shows, not a newer one`() {
        val main = source("java/com/swonal/kiosk/ui/MainActivity.kt")
        val click = main.indexOf("binding.btnCoachSuggestedAction.setOnClickListener {")
        assertTrue(click >= 0)
        val handler = main.substring(click, main.indexOf("\n        }", click))
        assertTrue("binding.btnCoachSuggestedAction.tag as? CoachSuggestedAction" in handler, handler)
        assertTrue("binding.btnCoachSuggestedAction.tag = act" in main)

        val dialog = source("java/com/swonal/kiosk/ui/dialogs/CoachPromptDialog.kt")
        assertTrue("val act = shownAction ?: return@makeAccentButton" in dialog)
        assertTrue("shownAction = act" in dialog)
        for (src in listOf(main, dialog)) {
            assertFalse("uiStateFlow.value.coachAction" in src, "a tap reads the latest suggestion instead of the shown one")
        }
    }

    @Test
    fun `the Sound Mute button has a name for screen readers`() {
        val layout = source("res/layout/activity_kiosk.xml")
        val start = layout.indexOf("android:id=\"@+id/btnMuteChimes\"")
        assertTrue(start >= 0)
        val tag = layout.substring(start, layout.indexOf('>', start))
        assertTrue("android:contentDescription=\"@string/sound_mute\"" in tag, tag)
        val strings = source("res/values/strings.xml")
        assertTrue("<string name=\"sound_mute\">Sound Mute</string>" in strings, strings)
    }
}
