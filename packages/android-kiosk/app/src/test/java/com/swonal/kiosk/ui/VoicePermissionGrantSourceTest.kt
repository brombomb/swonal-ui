package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't construct an Activity (no Robolectric; android.jar's stubs throw), so this guards
 * the source instead. Tapping Voice without the microphone permission asks for it and starts Voice
 * from the permission callback. A profile handover can apply a layout that hides the audio bar while
 * the prompt is up, and a layout change only stops Voice that is already running, so the callback
 * must check the layout shown now still offers the Voice toggle before it starts Voice.
 */
class VoicePermissionGrantSourceTest {

    private val file = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt")

    /** The microphone permission callback, from its registration to the end of its `granted` branch. */
    private fun grantCallback(): String {
        val text = file.readText()
        val start = text.indexOf("inlineMicPermissionLauncher = registerForActivityResult(")
        assertTrue(start >= 0, "the microphone permission launcher must be in MainActivity.kt")
        val end = text.indexOf("} else {", start)
        assertTrue(end > start, "the permission callback's granted branch must be found")
        return text.substring(start, end)
    }

    @Test
    fun `a microphone grant starts Voice only while the layout offers its toggle`() {
        val callback = grantCallback()
        assertTrue(
            callback.contains("if (shownLayout.offersVoiceToggle) startInlineVoiceControl()"),
            "the grant must check shownLayout.offersVoiceToggle before starting Voice:\n$callback"
        )
    }
}
