package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Unit tests can't inflate views or drive AudioManager, so this guards the wiring around
 * DeviceVolumeController: the tappable speaker icon in the layout, and that every DEVICE volume change
 * goes through the controller (so mute and the saved level can't be bypassed).
 */
class DeviceVolumeWiringSourceTest {

    private val sourceRoot = File("src/main/java")
    private val layout = File("src/main/res/layout/activity_kiosk.xml")

    /** Any AudioManager call that reads or changes a stream's volume or mute. */
    private val streamVolumeCall =
        Regex("\\b(setStreamVolume|getStreamVolume|adjustStreamVolume|adjustSuggestedStreamVolume|adjustVolume|setStreamMute)\\s*\\(")

    private fun source(path: String) = File(sourceRoot, path).readText().replace("\r\n", "\n")

    /** [text] from [start] through the closing brace of the first block that follows it. */
    private fun block(text: String, start: String): String {
        val from = text.indexOf(start)
        assertTrue(from >= 0, "missing: $start")
        val open = text.indexOf('{', from)
        assertTrue(open >= 0, "no block after: $start")
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return text.substring(from, i + 1)
            }
        }
        throw AssertionError("unclosed block after: $start")
    }

    private fun layoutElementById(id: String): Element? {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(layout)
        val all = doc.getElementsByTagName("*")
        for (i in 0 until all.length) {
            val el = all.item(i) as Element
            if (el.getAttributeNS(ANDROID_NS, "id") == "@+id/$id") return el
        }
        return null
    }

    @Test
    fun `the speaker icon and its label sit in a tappable button inside the DEVICE pill`() {
        val button = layoutElementById("btnDeviceMute")
        assertNotNull(button, "no btnDeviceMute in activity_kiosk.xml")
        button!!
        assertEquals("true", button.getAttributeNS(ANDROID_NS, "clickable"))
        assertEquals("true", button.getAttributeNS(ANDROID_NS, "focusable"))
        assertTrue(button.getAttributeNS(ANDROID_NS, "contentDescription").isNotBlank(), "no contentDescription")
        assertEquals("@+id/deviceVolumePill", (button.parentNode as Element).getAttributeNS(ANDROID_NS, "id"))

        val childIds = (0 until button.childNodes.length)
            .mapNotNull { button.childNodes.item(it) as? Element }
            .map { it.getAttributeNS(ANDROID_NS, "id") }
        assertEquals(listOf("@+id/ivDeviceVolume", "@+id/tvDeviceVolLabel"), childIds)
    }

    @Test
    fun `only the controller writes or reads the stream volume`() {
        val callers = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { streamVolumeCall.containsMatchIn(it.readText()) }
            .map { it.relativeTo(sourceRoot).invariantSeparatorsPath }
            .toSet()
        assertEquals(setOf("com/swonal/kiosk/audio/DeviceVolumeController.kt"), callers)
    }

    @Test
    fun `the coach and the agent ask the controller before speaking`() {
        listOf(
            "com/swonal/kiosk/ui/dialogs/CoachPromptDialog.kt",
            "com/swonal/kiosk/ui/dialogs/AgentCallDialog.kt"
        ).forEach { path ->
            val text = source(path)
            // Asked once, and a muted answer stops the reply from being played.
            assertEquals(1, Regex("deviceVolume\\.ensureAudibleForSpeech\\(\\)").findAll(text).count(), path)
            assertTrue(Regex("if \\(!app\\.deviceVolume\\.ensureAudibleForSpeech\\(\\)\\)").containsMatchIn(text), path)
        }
        // The agent's skip still finishes the turn, so the call doesn't hang waiting for speech.
        val agent = source("com/swonal/kiosk/ui/dialogs/AgentCallDialog.kt")
        assertTrue(
            Regex("if \\(!app\\.deviceVolume\\.ensureAudibleForSpeech\\(\\)\\)\\s*\\{\\s*onDone\\(\\)\\s*return").containsMatchIn(agent),
            "the agent's muted skip doesn't call onDone()"
        )
    }

    @Test
    fun `the agent plays no reply by any route while the Tonal is muted`() {
        val agent = source("com/swonal/kiosk/ui/dialogs/AgentCallDialog.kt")
        val speak = agent.substringAfter("private fun speakSentence(").substringBefore("synthesizeSpeech(")
        assertTrue("app.deviceVolume.speechSilenced" in speak, "the cloud MP3 reply isn't gated on the mute")
    }

    @Test
    fun `the kiosk screen taps, restores and adopts through the controller`() {
        val main = source("com/swonal/kiosk/ui/MainActivity.kt")
        assertFalse("syncDeviceVolumeSlider" in main, "the old stream-reading sync is back")

        val click = Regex(
            "btnDeviceMute\\.setOnClickListener\\s*\\{\\s*if\\s*\\(repo\\.uiStateFlow\\.value\\.authRequired\\)\\s*" +
                // Silent Mode's hold check (which also returns) may sit between the lock check and the toggle.
                "return@setOnClickListener[\\s\\S]*?app\\.deviceVolume\\.toggleMute\\(\\)"
        )
        // Only the listener's own body, so a toggle after its closing brace doesn't count.
        val listener = block(main, "binding.btnDeviceMute.setOnClickListener")
        assertTrue(click.containsMatchIn(listener), "the speaker tap must refuse while locked, then toggle mute")

        val onResume = main.substringAfter("override fun onResume() {").substringBefore("\n    }\n")
        assertTrue("app.deviceVolume.restore()" in onResume, "onResume doesn't restore the saved volume")

        val keys = main.substringAfter("override fun dispatchKeyEvent(").substringBefore("\n    }\n")
        assertTrue(
            "volumeKeys.beforeKey(" in keys && "volumeKeys.afterKey(" in keys,
            "volume keys must be adopted only when they changed the stream"
        )

        val flows = main.substringAfter("private fun observeStateFlows() {")
        assertTrue(
            Regex("repeatOnLifecycle\\(Lifecycle\\.State\\.STARTED\\) \\{[\\s\\S]*?app\\.deviceVolume\\.state\\.collect \\{ renderDeviceVolume\\(it\\) \\}")
                .containsMatchIn(flows.substringBefore("repo.telemetryFlow.collect")),
            "the volume state isn't collected lifecycle-aware in observeStateFlows"
        )
        val pressFeedbackViews = main.substringAfter("PressFeedback.attach(").substringBefore(")\n")
        assertTrue(Regex("\\bbinding\\.btnDeviceMute\\b").containsMatchIn(pressFeedbackViews), "no press feedback")
    }

    @Test
    fun `both volume bars save a change that isn't a drag at once`() {
        val main = source("com/swonal/kiosk/ui/MainActivity.kt")
        assertTrue("persist = !seekingDeviceVolume" in main, "the bottom bar's non-drag change isn't saved")
        val picker = source("com/swonal/kiosk/ui/dialogs/MusicPickerDialog.kt")
        assertTrue("deviceVolume.setLevel(progress, persist = !devVolDragging)" in picker, "the picker's non-drag change isn't saved")
        assertTrue(
            Regex("deviceVolume\\.state\\.collect\\s*\\{[^}]*renderDeviceVolume\\(").containsMatchIn(picker),
            "the picker doesn't follow level changes made elsewhere"
        )
        // A drag cut off by the picker closing (or its row being rebuilt) is still saved.
        val destroy = picker.substringAfter("override fun onDestroyView()").substringBefore("super.onDestroyView()")
        assertTrue("saveInterruptedDeviceVolumeDrag(" in destroy, "a drag cut off by closing the picker isn't saved")
        assertTrue("deviceVolume.setLevel(it.progress, persist = true)" in picker, "the picker doesn't save on release")
    }

    @Test
    fun `volume keys in a dialog keep their level too`() {
        val dialogs = source("com/swonal/kiosk/ui/dialogs/DialogUiHelper.kt")
        val keys = dialogs.substringAfter("override fun dispatchKeyEvent(").substringBefore("\n            }\n")
        assertTrue(
            "KEYCODE_VOLUME_UP" in keys && "beforeKey(" in keys && "afterKey(" in keys,
            "dialog volume keys bypass the controller"
        )
    }

    @Test
    fun `the app restores the saved volume at start`() {
        val app = source("com/swonal/kiosk/SwonalApp.kt")
        assertTrue(Regex("deviceVolume = DeviceVolumeController\\([\\s\\S]*?\\)\\.apply \\{ restore\\(\\) \\}").containsMatchIn(app))
        assertFalse("AudioManager.STREAM_SYSTEM" in app, "the old start-up STREAM_SYSTEM sync is back")
    }

    @Test
    fun `the widened mute touch area works only while the speaker icon is on screen`() {
        val main = source("com/swonal/kiosk/ui/MainActivity.kt")
        val start = main.indexOf("private fun updateDeviceMuteTouchTarget()")
        assertTrue(start >= 0, "no updateDeviceMuteTouchTarget() in MainActivity")
        val end = main.indexOf("\n    }\n", start)
        assertTrue(end > start, "can't find the end of updateDeviceMuteTouchTarget()")
        val body = main.substring(start, end)
        // A hidden row keeps its old bounds, so the delegate itself must check the icon is shown at tap time.
        assertFalse(
            Regex("touchDelegate = (android\\.view\\.)?TouchDelegate\\(").containsMatchIn(body),
            "a plain TouchDelegate forwards taps to a hidden speaker icon"
        )
        assertTrue(
            Regex("override fun onTouchEvent\\([^)]*\\): Boolean \\{\\s*if \\(button\\.isShown\\) return super\\.onTouchEvent\\(event\\)")
                .containsMatchIn(body),
            "the mute TouchDelegate doesn't check that the speaker icon is shown"
        )
        // Hidden mid-gesture: the icon gets a cancel (no click), and the tap isn't consumed.
        val hidden = body.substringAfter("if (button.isShown) return super.onTouchEvent(event)")
        assertTrue(
            Regex("cancel\\.action = MotionEvent\\.ACTION_CANCEL").containsMatchIn(hidden),
            "a hidden icon's gesture isn't cancelled"
        )
        assertTrue(Regex("super\\.onTouchEvent\\(cancel\\)").containsMatchIn(hidden), "the cancel doesn't reach the icon")
        assertTrue(Regex("return false\\s*\\}\\s*\\}").containsMatchIn(hidden), "a hidden icon still consumes the tap")
    }

    @Test
    fun `the widened mute touch area follows the row into the speaker-button popup`() {
        val main = source("com/swonal/kiosk/ui/MainActivity.kt")
        val start = main.indexOf("private fun updateDeviceMuteTouchTarget()")
        assertTrue(start >= 0, "no updateDeviceMuteTouchTarget() in MainActivity")
        val end = main.indexOf("\n    }\n", start)
        assertTrue(end > start, "can't find the end of updateDeviceMuteTouchTarget()")
        val body = main.substring(start, end)
        // The popup holds the row, and its padding gives room for 48dp; a delegate fixed on musicDock
        // leaves the icon at 34dp there.
        assertTrue(
            // Past the gate a layout's `when` puts around the row, which is only as tall as the row.
            "val row = binding.deviceVolumeRow" in body && "val host = ((row.parent as? RuleGate) ?: row).parent as? ViewGroup" in body,
            "the widened area isn't put on whatever view holds the DEVICE row"
        )
        assertTrue(Regex("host\\.touchDelegate = object").containsMatchIn(body), "the delegate isn't installed on the row's holder")
        assertFalse(Regex("(dock|musicDock)\\.touchDelegate = object").containsMatchIn(body), "the delegate is still tied to musicDock")
        // Moving the row clears the old holder's delegate.
        assertTrue(Regex("old\\.touchDelegate = null").containsMatchIn(body), "the previous holder keeps a stale delegate")
        // The row changes window when it moves, so the move itself rebuilds the area.
        assertTrue(
            Regex("deviceVolumeRow\\.addOnAttachStateChangeListener\\(").containsMatchIn(main),
            "moving the row into or out of the popup doesn't rebuild the widened area"
        )
        // The popup must hold the row itself (not a wrapper only as tall as the row) for this to work.
        val popup = source("com/swonal/kiosk/ui/AudioControlsPopup.kt")
        assertTrue(Regex("container\\.addView\\(\\s*row,").containsMatchIn(popup), "the popup no longer holds the row directly")
    }

    @Test
    fun `the safety cue plays on the alarm stream while the Tonal is silent, and nothing else does`() {
        val main = source("com/swonal/kiosk/ui/MainActivity.kt")
        // The repository's cues go through the one helper, which asks the controller.
        assertTrue(
            Regex("is KioskEffect\\.PlayCue -> \\{[^}]*playRepositoryCue\\(effect\\.cue\\)").containsMatchIn(main),
            "repository cues bypass the alarm route"
        )
        val helper = main.substringAfter("private fun playRepositoryCue(").substringBefore("\n    }\n")
        assertTrue("app.deviceVolume.cueNeedsAlarmStream(cue)" in helper, "the route isn't the controller's decision")
        assertTrue(
            Regex("if \\(!engine\\.muted\\) app\\.deviceVolume\\.ensureAlarmAudible\\(\\)").containsMatchIn(helper),
            "the alarm stream isn't made audible, or is raised under Sound Mute"
        )
        assertTrue("engine.playOnAlarm(cue)" in helper && "engine.play(cue)" in helper)

        val engine = source("com/swonal/kiosk/audio/SwonalSoundEngine.kt")
        assertTrue(
            Regex("alarmPool: SoundPool = SoundPool\\.Builder\\(\\)[\\s\\S]*?setUsage\\(AudioAttributes\\.USAGE_ALARM\\)")
                .containsMatchIn(engine),
            "the alarm pool doesn't use the alarm stream"
        )
        assertTrue(
            Regex("val ALARM_CUES: Set<Cue> = setOf\\(Cue\\.SAFETY_CUTOUT\\)").containsMatchIn(engine),
            "a cue other than the safety cutout could play through the mute"
        )
        val playOnAlarm = engine.substringAfter("fun playOnAlarm(cue: Cue) {").substringBefore("\n    }\n")
        assertTrue("if (muted || released) return" in playOnAlarm, "Sound Mute no longer silences the safety cue")
        assertTrue("alarmPool.release()" in engine, "the alarm pool leaks")
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
