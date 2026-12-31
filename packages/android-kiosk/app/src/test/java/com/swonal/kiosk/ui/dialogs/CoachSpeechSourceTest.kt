package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run text-to-speech, so this guards the source: coach text is spoken only through
 * LocalAiCoachEngine.spokenCoachText, so coach playback doesn't say a listed weight-off phrase the kiosk's Voice
 * would act on.
 */
class CoachSpeechSourceTest {

    private val sourceRoot = File("src/main/java")

    private fun source(file: File) = file.readText().replace("\r\n", "\n")

    /** A TTS call in any form: `tts.speak(`, `speak (` inside `with(tts)`, `tts::speak`, or `synthesizeToFile(`. */
    private val ttsCall = Regex("\\bspeak\\s*\\(|::speak\\b|\\bsynthesizeToFile\\s*\\(")

    @Test
    fun `the coach dialog speaks only spoken coach text`() {
        val dialog = source(File(sourceRoot, "com/swonal/kiosk/ui/dialogs/CoachPromptDialog.kt"))
        assertTrue("tts?.speak(LocalAiCoachEngine.spokenCoachText(text)," in dialog, "the dialog's TTS skips spokenCoachText")
        assertEquals(1, ttsCall.findAll(dialog).count(), "another TTS call in the dialog")
    }

    @Test
    fun `a withdrawn answer is cleared from the dialog and never spoken`() {
        val dialog = source(File(sourceRoot, "com/swonal/kiosk/ui/dialogs/CoachPromptDialog.kt"))
        // The reply observer: a cleared answer (another lifter now) drops what waits for text-to-speech and stops
        // what is being read, whether or not a newer question is still loading (that branch shows "Thinking..."
        // and returns nothing else), so the next lifter never hears it. Then the prompt shows again.
        val observer = dialog.indexOf("repo.uiStateFlow.collect { st ->")
        assertTrue(observer >= 0, "the dialog's reply observer changed")
        val loading = dialog.indexOf("if (st.coachLoading) {", observer)
        val withdrawn = dialog.indexOf("if (reply.isNullOrBlank()) {", observer)
        assertTrue(withdrawn in (observer + 1) until loading, "a withdrawn answer is cleaned up only once nothing loads")
        val clearedBody = dialog.substring(withdrawn, loading)
        for (line in listOf("pendingSpeech = null", "lastSpokenReply = null")) {
            assertTrue(line in clearedBody, "a cleared answer doesn't do: $line")
        }
        assertTrue("speakOnTonalSpeaker" !in clearedBody, "a cleared answer is spoken")
        // One already being read is stopped, and the music it ducked comes back up (stop() reports no onDone).
        val stopping = clearedBody.substringAfter("if (lastSpokenReply != null) {", "")
        assertTrue("tts?.stop()" in stopping, "a withdrawn answer being read keeps playing")
        assertTrue("setCoachTtsDucked(false)" in stopping.substringBefore("}"), "stopping a withdrawn answer leaves music ducked")
        // With nothing loading, the box shows the prompt again.
        val actionStart = dialog.indexOf("val act = st.coachAction", loading)
        val shown = dialog.substring(loading, actionStart)
        assertTrue("replyBox.text = EMPTY_PROMPT" in shown.substringAfterLast("} else {"), "a cleared answer stays on screen")
        // Speech queued before text-to-speech was ready goes out only if it is still the answer shown, and not
        // once Sound Mute is on.
        assertTrue(
            "if (!queued.isNullOrBlank() && shown != null && shown.coachReply == queued && !shown.soundMuted) {" in dialog,
            "queued speech is spoken without checking it is still the answer shown, unmuted"
        )
    }

    @Test
    fun `cues are spoken only as spoken coach text`() {
        val speaker = source(File(sourceRoot, "com/swonal/kiosk/audio/CueSpeaker.kt"))
        assertTrue("tts?.speak(LocalAiCoachEngine.spokenCoachText(text)," in speaker, "a cue's TTS skips spokenCoachText")
        assertEquals(1, ttsCall.findAll(speaker).count(), "another TTS call for cues")
    }

    @Test
    fun `no other kiosk source speaks text aloud`() {
        val speakers = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && ttsCall.containsMatchIn(source(it)) }
            .map { it.relativeTo(sourceRoot).invariantSeparatorsPath }
            .toSet()
        assertEquals(
            setOf(
                "com/swonal/kiosk/ui/dialogs/CoachPromptDialog.kt",
                // Speaks what AgentCallManager hands it, every sentence through spokenCoachText
                // (AgentCallManagerTest); the call also stops inline Voice for the whole call.
                "com/swonal/kiosk/ui/dialogs/AgentCallDialog.kt",
                // "Spoken Cues", checked below
                "com/swonal/kiosk/audio/CueSpeaker.kt"
            ),
            speakers,
            "a new TTS call must speak LocalAiCoachEngine.spokenCoachText"
        )
    }
}
