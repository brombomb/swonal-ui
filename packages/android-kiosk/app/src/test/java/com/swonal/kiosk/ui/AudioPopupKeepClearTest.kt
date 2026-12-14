package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The Workout Screen's audio popup (speaker button) must never cover a safety banner or the load stage:
 * every `…Banner` in the main layout is in its keep-clear list, so a banner added later is noticed here.
 */
class AudioPopupKeepClearTest {

    @Test
    fun `the audio popup keeps clear of every banner and the load stage`() {
        val layout = File("src/main/res/layout/activity_kiosk.xml").readText()
        val banners = Regex("""android:id="@\+id/(\w+Banner)"""").findAll(layout).map { it.groupValues[1] }.toList()
        assertTrue(banners.containsAll(listOf("queuedWorkoutBanner", "safetyCutoutBanner", "motorUnreachableBanner", "bootMotorNoticeBanner")), "$banners")

        val main = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
        val at = main.indexOf("AudioControlsPopup(")
        assertTrue(at >= 0, "MainActivity builds the AudioControlsPopup")
        val keepClear = Regex("""keepClear = listOf\((.*?)\)""", RegexOption.DOT_MATCHES_ALL).find(main, at)?.groupValues?.get(1).orEmpty()
        assertTrue(keepClear.isNotBlank(), "the AudioControlsPopup's keepClear list")
        for (id in banners + "centerLoadStage") {
            assertTrue(Regex("""binding\.$id\b""").containsMatchIn(keepClear), "the audio popup may cover $id")
        }
    }
}
