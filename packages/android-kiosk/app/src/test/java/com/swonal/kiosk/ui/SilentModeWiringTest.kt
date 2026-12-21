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
    private val settings = source("ui/dialogs/AppSettingsDialog.kt")

    @Test
    fun `Silent Mode adds no gate of its own to the safety cue's route`() {
        // The hold's 0 on STREAM_MUSIC is what moves the cue to the alarm stream (#291's controller decides);
        // nothing here may stop the cue or the alarm pool on Silent Mode's own say.
        val helper = member(main, "private fun playRepositoryCue(")
        val engine = source("audio/SwonalSoundEngine.kt")
        for ((name, text) in listOf("playRepositoryCue" to helper, "SwonalSoundEngine" to engine)) {
            for (gate in listOf("silentHold", "silentModeActive", "SilentMode", "speechSilenced")) {
                assertFalse(gate in text, "$name gates on $gate")
            }
        }
    }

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

    /** [text] from [start] up to the next member at the same indent (or the end of the file). */
    private fun member(text: String, start: String): String {
        val from = text.indexOf(start)
        assertTrue(from >= 0, "missing: $start")
        val next = Regex("\n    (private |internal |override |public )?(fun|val|var) ").find(text, from + start.length)
        return text.substring(from, next?.range?.first ?: text.length)
    }

    @Test
    fun `the hold follows the kiosk state app-wide, not under an activity's lifecycle`() {
        val scope = app.substringAfter("private val appScope by lazy").substringBefore("\n")
        assertTrue("SupervisorJob()" in scope, "a lazy app scope")
        // Immediate, like the kiosk screen's cue collector, so a main-thread state change reaches the hold before
        // a cue emitted after it plays.
        assertTrue("Dispatchers.Main.immediate" in scope, "on Dispatchers.Main.immediate")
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
    fun `the volume-changed receiver listens for Android's broadcast and passes the right extras`() {
        val hold = source("audio/SilentModeHold.kt")
        assertTrue("VOLUME_CHANGED_ACTION = \"android.media.VOLUME_CHANGED_ACTION\"" in hold)
        assertTrue("EXTRA_VOLUME_STREAM_TYPE = \"android.media.EXTRA_VOLUME_STREAM_TYPE\"" in hold)
        assertTrue("EXTRA_VOLUME_STREAM_VALUE = \"android.media.EXTRA_VOLUME_STREAM_VALUE\"" in hold)
        assertTrue("streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, NO_EXTRA)" in hold)
        assertTrue("index = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, NO_EXTRA)" in hold)
        assertTrue(
            Regex("registerReceiver\\([\\s\\S]*?IntentFilter\\(VOLUME_CHANGED_ACTION\\)[\\s\\S]*?RECEIVER_EXPORTED")
                .containsMatchIn(hold),
            "registered for the action, with an explicit export flag"
        )
    }

    @Test
    fun `the agent (with its mutes) and the coach check Silent Mode again right before a reply plays, and a refusal puts the hold's 0 back`() {
        val agent = source("ui/dialogs/AgentCallDialog.kt")
        val play = member(agent, "private suspend fun playMp3Bytes(")
        val onMain = play.indexOf("withContext(Dispatchers.Main)")
        val check = play.indexOf("if (st.soundMuted || st.silentModeActive || app.deviceVolume.speechSilenced)", onMain)
        val start = play.indexOf("start()", onMain)
        assertTrue(onMain in 0 until check && check < start, "rechecked on Main before MediaPlayer.start()")
        val playback = play.indexOf("runCatching", check)
        assertTrue(playback > check, "the playback follows the check")
        val refused = play.substring(check, playback)
        assertTrue(
            Regex("app\\.deviceVolume\\.reapplySilentHold\\(\\)\\s*(//[^\\n]*\\s*)?withContext\\(NonCancellable \\+ Dispatchers\\.IO\\) \\{ tmpFile\\.delete\\(\\) \\}\\s*onDone\\(\\)\\s*return@withContext true")
                .containsMatchIn(refused),
            "a refused reply puts the hold's 0 back, is deleted on IO, the sentence finished, and no Android TTS fallback"
        )
        // Android TTS: Sound Mute and Silent Mode per the kiosk state count before the controller's speech check.
        val tts = member(agent, "private fun speakViaAndroidTts(")
        val policy = Regex(
            "if \\(st\\.soundMuted \\|\\| st\\.silentModeActive\\)\\s*\\{\\s*app\\.deviceVolume\\.reapplySilentHold\\(\\)\\s*onDone\\(\\)\\s*return"
        ).find(tts)
        assertTrue(policy != null, "TTS refuses (puts the hold's 0 back and finishes) under Sound Mute or Silent Mode")
        val at = policy!!.range.first
        assertTrue(at < tts.indexOf("app.deviceVolume.ensureAudibleForSpeech()"), "before the controller's speech check")
        assertTrue(at < tts.indexOf("engine.speak("), "before speaking")
        // The coach dialog too: Silent Mode per the kiosk state before the controller's speech check.
        val coach = member(source("ui/dialogs/CoachPromptDialog.kt"), "private fun speakOnTonalSpeaker(")
        val coachPolicy = Regex(
            "if \\(repo\\.uiStateFlow\\.value\\.silentModeActive\\)\\s*\\{\\s*app\\.deviceVolume\\.reapplySilentHold\\(\\)\\s*return"
        ).find(coach)?.range?.first ?: -1
        assertTrue(coachPolicy >= 0, "the coach refuses under Silent Mode and puts the hold's 0 back")
        assertTrue(coachPolicy < coach.indexOf("app.deviceVolume.ensureAudibleForSpeech()"), "before the controller's speech check")
        assertTrue(coachPolicy < coach.indexOf("tts?.speak("), "before speaking")
        // The agent's first check (before any synthesis) puts the hold's 0 back when it refuses, too.
        val entry = member(agent, "private fun speakSentence(").substringBefore("synthesizeSpeech(")
        assertTrue(
            Regex("val ui = repo\\.uiStateFlow\\.value\\s*if \\(ui\\.soundMuted \\|\\| ui\\.silentModeActive \\|\\| app\\.deviceVolume\\.speechSilenced\\)\\s*\\{\\s*app\\.deviceVolume\\.reapplySilentHold\\(\\)\\s*onFinished\\(\\)\\s*return")
                .containsMatchIn(entry),
            "the agent's first check (before any synthesis) doesn't read Silent Mode from the kiosk state, or doesn't put the hold's 0 back"
        )
    }

    @Test
    fun `a refused Silent Mode tap in Settings always says why, the lock included`() {
        val click = block(settings, "silentRow.setOnClickListener")
        val refused = click.substringAfter("} else {", missingDelimiterValue = "")
        assertTrue(refused.isNotEmpty(), "a refusal has its own branch")
        assertTrue("now.authRequired -> \"Unlock Swonal before changing Silent Mode\"" in refused, "locked: says to unlock")
        assertTrue("Toast.makeText(" in refused, "every refusal shows its reason")
        assertFalse("!repo.uiStateFlow.value.authRequired" in click, "a locked tap isn't silent")
        // The help text under the row uses the shared row-note style.
        assertTrue("prefsCard.addView(makeRowNote(\n            \"On: while this lifter is active" in settings)
    }

    @Test
    fun `the kiosk screen labels and locks the volume bar while held`() {
        val render = member(main, "private fun renderDeviceVolume(")
        assertTrue(render.contains("if (state.silentHold) \"SILENT\" else \"DEVICE\""))
        assertTrue(render.contains("binding.deviceVolumeSeek.isEnabled = !state.silentHold"))
    }

    @Test
    fun `tapping the speaker icon while held says where to turn it off and doesn't toggle`() {
        // Only the listener's own body (its Silent Mode branch included), so a toggle after its closing brace doesn't count.
        val click = block(main, "binding.btnDeviceMute.setOnClickListener")
        val held = click.indexOf("if (app.deviceVolume.state.value.silentHold)")
        val notice = click.indexOf("SilentModeNotice.show(this)")
        val toggle = click.indexOf("app.deviceVolume.toggleMute()")
        assertTrue(held in 0 until notice && notice < toggle, "the held check and its notice come before the toggle")
        // And the held branch returns there, so a held tap never reaches the toggle.
        val returns = click.indexOf("return@setOnClickListener", notice)
        assertTrue(returns in notice until toggle, "the notice returns before the toggle")
    }

    @Test
    fun `volume keys never reach the system while held, on the kiosk screen or in a dialog`() {
        for ((name, text) in listOf("MainActivity" to main, "BaseSwonalDialog" to dialogs)) {
            val keys = member(text, "override fun dispatchKeyEvent(event: KeyEvent)")
            val held = keys.indexOf("silentHold")
            val consumed = keys.indexOf("return true", held)
            val sup = keys.indexOf("super.dispatchKeyEvent(event)")
            assertTrue(held in 0 until consumed && consumed < sup, "$name consumes the key before super")
            assertTrue(keys.indexOf("beforeKey(") > consumed, "$name: a held key never reaches the level adoption")
            assertTrue(keys.indexOf("cancelPress()", held) in held until consumed, "$name: a held key forgets the press's starting level")
        }
        // A consumed key still counts as activity on the kiosk screen (the dialog notes it before the check).
        val keys = member(main, "override fun dispatchKeyEvent(event: KeyEvent)")
        val held = keys.indexOf("silentHold")
        assertTrue(keys.indexOf("onUserInteraction()", held) in held until keys.indexOf("return true", held))
    }

    @Test
    fun `the music dialog's device volume bar locks while held, collected only while started`() {
        val create = member(picker, "override fun onCreateView(")
        // The controller's state is collected inside the STARTED block, and its render applies the lock.
        val started = create.indexOf("repeatOnLifecycle(Lifecycle.State.STARTED)")
        val collector = create.indexOf("app.deviceVolume.state.collect { renderDeviceVolume(it) }")
        assertTrue(started in 0 until collector, "inside a STARTED block")
        val render = member(picker, "private fun renderDeviceVolume(state: DeviceVolumeState)")
        val held = render.indexOf("val held = state.silentHold")
        assertTrue(held >= 0)
        assertTrue(render.indexOf("it.isEnabled = !held") > held, "the bar is locked while held")
        assertTrue(render.indexOf("devVolSilentNote?.visibility = if (held) View.VISIBLE else View.GONE") > held)
        // A drag the lock cuts off ends here: the disabled bar never reports the finger lifting.
        assertTrue(render.indexOf("if (held && devVolDragging)") in held until render.indexOf("if (!devVolDragging)"))
    }
}
