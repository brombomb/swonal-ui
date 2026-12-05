package com.swonal.kiosk.ui.dialogs

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The "No reps counted" dialog's own safety close ([closeRepPromptForSafety]) tells the lifter that
 * nothing was logged: the Activity's close of the same prompt then finds no dialog and says nothing.
 */
class RepPromptSafetyCloseTest {

    @Test
    fun `a shown dialog closes its prompt, tells the lifter, then dismisses`() {
        val calls = mutableListOf<String>()
        closeRepPromptForSafety(
            closePrompt = { calls += "close" },
            stillShown = true,
            notify = { calls += "notify" },
            dismiss = { calls += "dismiss" }
        )
        assertEquals(listOf("close", "notify", "dismiss"), calls)
    }

    @Test
    fun `a dialog no longer shown closes its prompt without telling the lifter again`() {
        val calls = mutableListOf<String>()
        closeRepPromptForSafety(
            closePrompt = { calls += "close" },
            stillShown = false,
            notify = { calls += "notify" },
            dismiss = { calls += "dismiss" }
        )
        assertEquals(listOf("close", "dismiss"), calls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the guard's close on the first failing frame tells the lifter once`() = runTest {
        var mayStayOpen = true
        val frames = MutableSharedFlow<Any?>()
        val notices = mutableListOf<String>()
        var dismissed = 0
        val guard = launch {
            guardRepPrompt(
                mayStayOpen = { mayStayOpen },
                frames = listOf(frames),
                close = {
                    closeRepPromptForSafety(
                        closePrompt = {},
                        stillShown = dismissed == 0,
                        notify = { notices += REP_PROMPT_CLOSED_NOTICE },
                        dismiss = { dismissed++ }
                    )
                }
            )
        }
        runCurrent()
        assertTrue(notices.isEmpty(), "told while the prompt may stay open")
        mayStayOpen = false
        frames.emit(Unit)
        frames.emit(Unit)
        runCurrent()
        assertEquals(listOf(REP_PROMPT_CLOSED_NOTICE), notices)
        assertEquals(1, dismissed)
        assertTrue(guard.isCompleted, "the guard kept running after its close")
    }
}
